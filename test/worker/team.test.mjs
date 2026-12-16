// Passkey logins and the creator's team on real workerd, with passkeys
// made in software (webauthn.mjs). The tests of a file share one site,
// so each looks only at the members it made.
import { describe, expect, it } from 'vitest';
import { admin, json, origin, post } from './helpers.mjs';
import { authenticator } from './webauthn.mjs';

const as = (token) => ({
  get: (path) => json(`/admin/api/${path}`, { headers: { authorization: `Bearer ${token}` } }),
  post: (path, body = {}) => post(`/admin/api/${path}`, body, { authorization: `Bearer ${token}` }),
});

const codeOf = (link) => new URL(link).hash.replace('#invite=', '');

// An invite made by the agent, used by a new passkey: the member's token.
async function join(name = 'Noa', role = 'owner', by = admin, key) {
  const invite = await by.post('team/invites', { name, role, minutes: 10 });
  expect(invite.status).toBe(201);
  const code = codeOf(invite.body.link);
  const options = await post('/admin/api/auth/register-options', { code });
  expect(options.status).toBe(200);
  const passkey = key || await authenticator();
  const credential = await passkey.create(options.body.options, { origin });
  const done = await post('/admin/api/auth/finish', { credential, label: 'iPhone' });
  expect(done.status).toBe(201);
  return { token: done.body.token, member: done.body.member, passkey, code };
}

async function login(passkey, opts = {}) {
  const options = await post('/admin/api/auth/login-options', {});
  expect(options.status).toBe(200);
  const credential = await passkey.get(options.body.options, { origin, ...opts });
  return post('/admin/api/auth/finish', { credential });
}

describe('the agent', () => {
  it('is an owner while its key lasts, without passkeys', async () => {
    const me = await admin.get('me');
    expect(me.body).toMatchObject({ agent: true, member: { role: 'owner' } });
    expect((await admin.get('overview')).status).toBe(200);
  });

  it('makes an invite that says whose it is, valid as long as asked', async () => {
    const invite = await admin.post('team/invites', { name: 'Noa', role: 'owner', minutes: 10 });
    expect(invite.body.link).toMatch(/^https:\/\/site\.test\/admin#invite=[A-Za-z0-9_-]{32}$/);
    expect(invite.body.expires - Date.now()).toBeLessThanOrEqual(10 * 60 * 1000);
    const info = await post('/admin/api/auth/invite', { code: codeOf(invite.body.link) });
    expect(info.body).toMatchObject({ name: 'Noa', role: 'owner', 'member?': false });
    expect((await post('/admin/api/auth/invite', { code: 'x'.repeat(32) })).status).toBe(410);
  });
});

describe('a passkey made with an invite', () => {
  it('logs the device in, and the invite is used up', async () => {
    const noa = await join('Noa');
    expect(noa.member).toMatchObject({ name: 'Noa', role: 'owner' });
    const me = await as(noa.token).get('me');
    expect(me.body.member.name).toBe('Noa');
    expect(me.body.passkeys).toHaveLength(1);
    expect(me.body.passkeys[0].label).toBe('iPhone');
    expect((await as(noa.token).get('overview')).status).toBe(200);
    expect((await post('/admin/api/auth/register-options', { code: noa.code })).status).toBe(410);
  });

  it('logs in again later, also with EdDSA', async () => {
    for (const alg of [-7, -8]) {
      const key = await authenticator({ alg });
      const member = await join('Noa', 'owner', admin, key);
      const again = await login(member.passkey);
      expect(again.status).toBe(200);
      expect(again.body.member.id).toBe(member.member.id);
      expect((await as(again.body.token).get('me')).status).toBe(200);
    }
  });

  it('is refused from another site, without verification, or with a wrong signature', async () => {
    const options = await post('/admin/api/auth/register-options', { code: codeOf((await admin.post('team/invites', { name: 'A', role: 'owner' })).body.link) });
    const key = await authenticator();
    const elsewhere = await key.create(options.body.options, { origin: 'https://evil.test' });
    const refused = await post('/admin/api/auth/finish', { credential: elsewhere });
    expect(refused.status).toBe(400);
    expect(refused.body.error).toMatch(/another site/);

    const noa = await join('Noa');
    const unverified = await login(noa.passkey, { flags: 0x01 });
    expect(unverified.status).toBe(400);
    expect(unverified.body.error).toMatch(/face, fingerprint/);
    const forged = await login(noa.passkey, { tamper: { signature: true } });
    expect(forged.status).toBe(401);
    const stranger = await login(await authenticator());
    expect(stranger.status).toBe(401);
  });

  it('answers each request once', async () => {
    const noa = await join('Noa');
    const options = await post('/admin/api/auth/login-options', {});
    const credential = await noa.passkey.get(options.body.options, { origin });
    expect((await post('/admin/api/auth/finish', { credential })).status).toBe(200);
    expect((await post('/admin/api/auth/finish', { credential })).status).toBe(410);
  });
});

describe('the team', () => {
  it('a publisher posts videos and handles comments, nothing else', async () => {
    const noa = await join('Noa');
    const sam = await join('Sam', 'publisher', as(noa.token));
    const s = as(sam.token);
    expect(sam.member.role).toBe('publisher');
    expect((await s.get('overview')).status).toBe(200);
    expect((await s.get('comments')).status).toBe(200);
    expect((await s.post('settings', { settings: { name: 'Sam' } })).status).toBe(403);
    expect((await s.post('partners', { domain: 'x.example' })).status).toBe(403);
    expect((await s.get('team')).status).toBe(403);
    expect((await s.post('team/invites', { name: 'Eve', role: 'owner' })).status).toBe(403);
    const team = await as(noa.token).get('team');
    const mine = team.body.members.filter((m) => [noa.member.id, sam.member.id].includes(m.id));
    expect(mine.map((m) => [m.name, m.role])).toEqual([['Noa', 'owner'], ['Sam', 'publisher']]);
  });

  it('a removed member is out on every device at once; the last owner stays', async () => {
    const noa = await join('Noa');
    const sam = await join('Sam', 'publisher', as(noa.token));
    const o = as(noa.token);
    expect((await o.post(`team/members/${sam.member.id}/remove`)).status).toBe(200);
    expect((await as(sam.token).get('me')).status).toBe(401);
    expect((await login(sam.passkey)).status).toBe(401);
    for (const m of (await o.get('team')).body.members) {
      if (m.id !== noa.member.id) expect((await o.post(`team/members/${m.id}/remove`)).status).toBe(200);
    }
    const last = await o.post(`team/members/${noa.member.id}/remove`);
    expect(last.status).toBe(422);
    expect(last.body.error).toMatch(/last owner/);
    expect((await o.post(`team/members/${noa.member.id}/role`, { role: 'publisher' })).status).toBe(422);
  });

  it('a member adds a passkey on another device, and removes one', async () => {
    const noa = await join('Noa');
    const n = as(noa.token);
    const options = await n.post('me/passkey-options');
    expect(options.status).toBe(200);
    expect(options.body.options.excludeCredentials.map((c) => c.id)).toEqual([noa.passkey.id]);
    const laptop = await authenticator();
    const credential = await laptop.create(options.body.options, { origin });
    expect((await post('/admin/api/auth/finish', { credential, label: 'Mac' })).status).toBe(401);

    const options2 = await n.post('me/passkey-options');
    const credential2 = await laptop.create(options2.body.options, { origin });
    const added = await post('/admin/api/auth/finish', { credential: credential2, label: 'Mac' }, { authorization: `Bearer ${noa.token}` });
    expect(added.status).toBe(201);
    const me = await n.get('me');
    expect(me.body.passkeys.map((p) => p.label)).toEqual(['iPhone', 'Mac']);

    const onLaptop = await login(laptop);
    expect(onLaptop.status).toBe(200);
    const macId = me.body.passkeys[1].id;
    expect((await n.post(`me/passkeys/${macId}/remove`)).status).toBe(200);
    expect((await as(onLaptop.body.token).get('me')).status).toBe(401);
    expect((await n.get('me')).status).toBe(200);
  });

  it('an owner whose passkeys are lost gets a new one through the agent', async () => {
    const noa = await join('Noa');
    const again = await admin.post('team/invites', { member: noa.member.id, minutes: 10 });
    const info = await post('/admin/api/auth/invite', { code: codeOf(again.body.link) });
    expect(info.body).toMatchObject({ name: 'Noa', role: 'owner', 'member?': true });
    const options = await post('/admin/api/auth/register-options', { code: codeOf(again.body.link) });
    expect(options.body.options.user.id).toBe(noa.member.id);
    const phone = await authenticator();
    const done = await post('/admin/api/auth/finish', { credential: await phone.create(options.body.options, { origin }), label: 'New phone' });
    expect(done.status).toBe(201);
    expect(done.body.member.id).toBe(noa.member.id);
    expect((await as(done.body.token).get('me')).body.passkeys).toHaveLength(2);
  });

  it('logging out ends the device\'s login only', async () => {
    const noa = await join('Noa');
    const second = await login(noa.passkey);
    expect((await as(noa.token).post('me/logout')).status).toBe(200);
    expect((await as(noa.token).get('me')).status).toBe(401);
    expect((await as(second.body.token).get('me')).status).toBe(200);
  });
});
