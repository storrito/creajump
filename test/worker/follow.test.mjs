// Following: a browser's push subscription in, a notification of each
// new piece out, encrypted so that only that browser can read it.
import { env } from 'cloudflare:workers';
import { runDurableObjectAlarm, runInDurableObject } from 'cloudflare:test';
import { afterAll, afterEach, describe, expect, it, vi } from 'vitest';
import { admin, json, origin, piece, post, request } from './helpers.mjs';

const subtle = crypto.subtle;
const text = (s) => new TextEncoder().encode(s);
const b64 = (bytes) => btoa(String.fromCharCode(...new Uint8Array(bytes)))
  .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');

function join(...parts) {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let offset = 0;
  for (const part of parts) { out.set(part, offset); offset += part.length; }
  return out;
}

// What a browser has when it subscribes: its key pair and auth secret.
async function browser() {
  const pair = await subtle.generateKey({ name: 'ECDH', namedCurve: 'P-256' }, true, ['deriveBits']);
  const publicRaw = new Uint8Array(await subtle.exportKey('raw', pair.publicKey));
  const auth = crypto.getRandomValues(new Uint8Array(16));
  return { pair, publicRaw, auth, keys: { p256dh: b64(publicRaw), auth: b64(auth) } };
}

async function hkdf(salt, ikm, info, length) {
  const key = await subtle.importKey('raw', ikm, 'HKDF', false, ['deriveBits']);
  return new Uint8Array(await subtle.deriveBits({ name: 'HKDF', hash: 'SHA-256', salt, info }, key, length * 8));
}

// What the browser does with a message (RFC 8291), written apart from
// the site's code so that the two check each other.
async function decrypt(b, body) {
  const bytes = new Uint8Array(body);
  const salt = bytes.slice(0, 16);
  const idlen = bytes[20];
  const senderRaw = bytes.slice(21, 21 + idlen);
  const sender = await subtle.importKey('raw', senderRaw, { name: 'ECDH', namedCurve: 'P-256' }, false, []);
  const shared = new Uint8Array(await subtle.deriveBits({ name: 'ECDH', public: sender }, b.pair.privateKey, 256));
  const ikm = await hkdf(b.auth, shared, join(text('WebPush: info\0'), b.publicRaw, senderRaw), 32);
  const cek = await hkdf(salt, ikm, text('Content-Encoding: aes128gcm\0'), 16);
  const nonce = await hkdf(salt, ikm, text('Content-Encoding: nonce\0'), 12);
  const key = await subtle.importKey('raw', cek, 'AES-GCM', false, ['decrypt']);
  const plain = new Uint8Array(await subtle.decrypt({ name: 'AES-GCM', iv: nonce }, key, bytes.slice(21 + idlen)));
  expect(plain[plain.length - 1]).toBe(2);
  return JSON.parse(new TextDecoder().decode(plain.slice(0, -1)));
}

const site = () => env.SITE.get(env.SITE.idFromName('site'));

// Runs the alarm for the notification of `pieceId` now, without the
// minute's wait and without the other pieces' notifications.
async function sendNow(pieceId) {
  await runInDurableObject(site(), (_, state) => {
    state.storage.sql.exec('delete from outbox where piece_id != ?', pieceId);
    state.storage.sql.exec('update outbox set due = 0');
  });
  for (let i = 0; i < 10 && await runDurableObjectAlarm(site()); i++);
}

// The push services, answered here: nothing leaves the test.
function pushServices() {
  const sent = [];
  vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
    const url = typeof input === 'string' ? input : input.url;
    sent.push({ url, init });
    return new Response(null, { status: url.endsWith('/gone') ? 410 : 201 });
  });
  return sent;
}

const followers = async () => (await admin.get('overview')).body.followers;

afterEach(() => vi.restoreAllMocks());

// no alarm of this file may reach a real push service later
afterAll(async () => {
  await runInDurableObject(site(), async (_, state) => {
    state.storage.sql.exec('delete from followers');
    state.storage.sql.exec('delete from outbox');
    await state.storage.deleteAlarm();
  });
});

describe('following', () => {
  it('the feed names the key a browser follows with', async () => {
    const feed = await json('/api/feed');
    expect(feed.body.site.push).toMatch(/^B[A-Za-z0-9_-]{86}$/);
  });

  it('refuses an address at no push service, or without its keys', async () => {
    const b = await browser();
    const follow = (subscription) => post('/api/follow', { subscription });
    expect((await follow({ endpoint: 'https://evil.example/fcm', keys: b.keys })).status).toBe(422);
    expect((await follow({ endpoint: 'http://fcm.googleapis.com/fcm/send/x', keys: b.keys })).status).toBe(422);
    expect((await follow({ endpoint: 'https://fcm.googleapis.com:8443/fcm/send/x', keys: b.keys })).status).toBe(422);
    expect((await follow({ endpoint: 'https://fcm.googleapis.com/fcm/send/x', keys: { ...b.keys, p256dh: 'abc' } })).status).toBe(422);
    expect((await follow({ endpoint: 'https://fcm.googleapis.com/fcm/send/x', keys: { p256dh: b.keys.p256dh } })).status).toBe(422);
  });

  it('a browser follows and stops, and the creator sees how many follow', async () => {
    const before = await followers();
    const b = await browser();
    const endpoint = 'https://fcm.googleapis.com/fcm/send/count-me';
    expect((await post('/api/follow', { subscription: { endpoint, keys: b.keys } })).body).toEqual({ following: true });
    await post('/api/follow', { subscription: { endpoint, keys: b.keys } });
    expect(await followers()).toBe(before + 1);
    expect((await post('/api/unfollow', { endpoint })).body).toEqual({ following: false });
    expect(await followers()).toBe(before);
  });

  it('a renewed subscription replaces the old one', async () => {
    const before = await followers();
    const b = await browser();
    await post('/api/follow', { subscription: { endpoint: 'https://web.push.apple.com/old-one', keys: b.keys } });
    await post('/api/follow', {
      subscription: { endpoint: 'https://web.push.apple.com/new-one', keys: b.keys },
      replaces: 'https://web.push.apple.com/old-one',
    });
    expect(await followers()).toBe(before + 1);
    await post('/api/unfollow', { endpoint: 'https://web.push.apple.com/new-one' });
  });

  it('a new piece reaches each follower, readable only by its browser; a browser that left is forgotten', async () => {
    const fan = await browser();
    const left = await browser();
    await post('/api/follow', { subscription: { endpoint: 'https://fcm.googleapis.com/fcm/send/fan', keys: fan.keys } });
    await post('/api/follow', { subscription: { endpoint: 'https://updates.push.services.mozilla.com/wpush/v2/gone', keys: left.keys } });
    await admin.post('settings', { settings: { name: 'Ana' } });
    const before = await followers();
    const published = await piece('Fresh video');
    expect(published.notify).toBe(true);

    const sent = pushServices();
    await sendNow(published.id);
    const toFan = sent.find((s) => s.url === 'https://fcm.googleapis.com/fcm/send/fan');
    expect(toFan.init.method).toBe('POST');
    expect(toFan.init.headers['content-encoding']).toBe('aes128gcm');
    expect(toFan.init.headers.ttl).toBe('172800');
    const key = (await json('/api/feed')).body.site.push;
    expect(toFan.init.headers.authorization).toMatch(new RegExp(`^vapid t=[\\w-]+\\.[\\w-]+\\.[\\w-]+, k=${key}$`));
    expect(await decrypt(fan, toFan.init.body)).toEqual({ title: 'Ana', body: 'Fresh video', url: `${origin}/p/${published.id}` });
    expect(sent.some((s) => s.url.endsWith('/gone'))).toBe(true);
    expect(await followers()).toBe(before - 1);
    await post('/api/unfollow', { endpoint: 'https://fcm.googleapis.com/fcm/send/fan' });
  });

  it('an import, a video first posted long ago or notify false tells nobody', async () => {
    expect((await piece('Imported', { source: 'import:instagram' })).notify).toBe(false);
    expect((await piece('Old', { 'original-at': '2020-01-01T00:00:00Z' })).notify).toBe(false);
    expect((await piece('Quiet', { notify: false })).notify).toBe(false);
    expect((await piece('Just now', { 'original-at': new Date().toISOString() })).notify).toBe(true);
  });

  it('a piece taken down before its notification went out tells nobody', async () => {
    const b = await browser();
    await post('/api/follow', { subscription: { endpoint: 'https://fcm.googleapis.com/fcm/send/patient', keys: b.keys } });
    const published = await piece('Oops');
    await admin.delete(`pieces/${published.id}`);
    const sent = pushServices();
    await sendNow(published.id);
    expect(sent).toEqual([]);
    await post('/api/unfollow', { endpoint: 'https://fcm.googleapis.com/fcm/send/patient' });
  });
});

describe('the home screen', () => {
  it('the manifest names the site; its icon is the picture once that is a PNG', async () => {
    await admin.post('settings', { settings: { name: 'Ana Videos And More', avatar: null } });
    let manifest = await json('/manifest.webmanifest');
    expect(manifest.body).toMatchObject({ name: 'Ana Videos And More', short_name: 'Ana Videos …', display: 'standalone', start_url: '/' });
    expect(manifest.body.icons).toEqual([{ src: '/favicon.svg', sizes: 'any', type: 'image/svg+xml' }]);
    expect((await request('/apple-touch-icon.png')).status).toBe(404);

    const png = await admin.put('files?type=image/png', new Uint8Array([137, 80, 78, 71]), 'image/png');
    await admin.post('settings', { settings: { avatar: png.body.key } });
    manifest = await json('/manifest.webmanifest');
    expect(manifest.body.icons).toEqual([{ src: `${origin}/media/${png.body.key.slice(6)}`, sizes: '512x512', type: 'image/png', purpose: 'any' }]);
    const icon = await request('/apple-touch-icon.png');
    expect(icon.status).toBe(200);
    expect(icon.headers.get('content-type')).toBe('image/png');
  });
});
