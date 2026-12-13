// The HTTP API on real workerd, as the pages and Claude Code use it.
import { describe, expect, it } from 'vitest';
import { admin, adminToken, json, piece, post, request } from './helpers.mjs';

describe('the admin API', () => {
  it('needs the token', async () => {
    const none = await json('/admin/api/overview');
    expect(none.status).toBe(401);
    expect(none.body.error).toMatch(/admin token/);
    const wrong = await json('/admin/api/overview', { headers: { authorization: 'Bearer nope' } });
    expect(wrong.status).toBe(401);
  });

  it('changes settings and refuses bad ones with a sentence', async () => {
    const changed = await admin.post('settings', { settings: { name: 'Ana', handle: 'ana.tv', 'jump-after': 4, domain: 'https://Ana.example/' } });
    expect(changed.status).toBe(200);
    const { body } = await admin.get('overview');
    expect(body.settings).toMatchObject({ name: 'Ana', handle: 'ana.tv', 'jump-after': 4, domain: 'ana.example' });
    const bad = await admin.post('settings', { settings: { 'jump-after': 99 } });
    expect(bad.status).toBe(422);
    expect(bad.body.error).toMatch(/from 1 to 50/);
  });

  it('refuses a file type the site does not keep', async () => {
    const answer = await admin.put('files?type=text/html', new Uint8Array([60]), 'text/html');
    expect(answer.status).toBe(415);
    expect(answer.body.error).toMatch(/video\/mp4/);
  });
});

describe('pieces', () => {
  it('are published, served with ranges and listed in the feed', async () => {
    const p = await piece('First video');
    expect(p.status).toBe(201);
    const feed = await json('/api/feed');
    expect(feed.status).toBe(200);
    const listed = feed.body.pieces.find((x) => x.id === p.id);
    expect(listed).toMatchObject({ caption: 'First video', likes: 0, comments: 0 });
    expect(listed.video.url).toBe(`https://site.test/${p.video}`);
    expect(listed.video).not.toHaveProperty('key');
    const ranged = await request(`/${p.video}`, { headers: { range: 'bytes=0-3' } });
    expect(ranged.status).toBe(206);
    expect(ranged.headers.get('content-range')).toBe('bytes 0-3/8');
    expect(ranged.headers.get('access-control-allow-origin')).toBe('*');
  });

  it('can be read from any origin', async () => {
    const response = await request('/api/feed');
    expect(response.headers.get('access-control-allow-origin')).toBe('*');
    expect(response.headers.get('cache-control')).toMatch(/max-age=30/);
  });

  it('a removed piece is gone with its files', async () => {
    const p = await piece('Gone soon');
    const removed = await admin.delete(`pieces/${p.id}`);
    expect(removed.status).toBe(200);
    const overview = await admin.get('overview');
    expect(overview.body.pieces.find((x) => x.id === p.id)).toBeUndefined();
    await new Promise((r) => setTimeout(r, 50));
    expect((await request(`/${p.video}`)).status).toBe(404);
    expect((await admin.get(`pieces/${p.id}`)).body).toEqual({ id: p.id, known: true });
  });

  it('an import asks whether the site ever had a piece', async () => {
    expect((await admin.get('pieces/ig-0123456789abcdef')).body).toEqual({ id: 'ig-0123456789abcdef', known: false });
    expect((await admin.get('pieces/x')).status).toBe(404);
  });

  it('a link to one piece carries its preview tags', async () => {
    const p = await piece('Look at <this> "one"');
    const page = await request(`/p/${p.id}`);
    expect(page.status).toBe(200);
    const html = await page.text();
    expect(html).toContain('<meta property="og:description" content="Look at &lt;this> &quot;one&quot;">');
    expect(html).toContain(`content="https://site.test/${p.poster}"`);
  });

  it('a bad video is refused with what to send', async () => {
    const answer = await admin.post('pieces', { video: { key: 'media/abcdefgh12.mp4', type: 'video/mp4' } });
    expect(answer.status).toBe(422);
    expect(answer.body.error).toMatch(/width and height/);
  });
});

describe('comments', () => {
  it('a visitor comments with just a name', async () => {
    const p = await piece('Talk to me');
    const added = await post(`/api/pieces/${p.id}/comments`, { name: '  Ben ', body: 'Great one!' });
    expect(added.status).toBe(201);
    expect(added.body).toMatchObject({ name: 'Ben', body: 'Great one!', status: 'visible' });
    const listed = await json(`/api/pieces/${p.id}/comments`);
    expect(listed.body.comments.map((c) => c.body)).toEqual(['Great one!']);
  });

  it('a comment with a link waits for the creator', async () => {
    const p = await piece('Spam magnet');
    const added = await post(`/api/pieces/${p.id}/comments`, { name: 'Bot', body: 'cheap pills at www.spam.example' });
    expect(added.body.status).toBe('held');
    expect((await json(`/api/pieces/${p.id}/comments`)).body.comments).toEqual([]);
    const all = await admin.get('comments');
    const held = all.body.comments.find((c) => c.id === added.body.id);
    expect(held).toMatchObject({ status: 'held', reason: 'link', name: 'Bot' });
    await admin.post(`comments/${added.body.id}/show`, {});
    expect((await json(`/api/pieces/${p.id}/comments`)).body.comments).toHaveLength(1);
  });

  it('three reports hide it, erasing deletes the name and text', async () => {
    const p = await piece('Reported');
    const added = await post(`/api/pieces/${p.id}/comments`, { name: 'Troll', body: 'meh' });
    for (let i = 0; i < 3; i++) await post(`/api/comments/${added.body.id}/report`, {});
    expect((await json(`/api/pieces/${p.id}/comments`)).body.comments).toEqual([]);
    await admin.post(`comments/${added.body.id}/erase`, {});
    const all = await admin.get('comments');
    expect(all.body.comments.find((c) => c.id === added.body.id)).toBeUndefined();
  });

  it('refuses an empty name or a long text', async () => {
    const p = await piece('Rules');
    expect((await post(`/api/pieces/${p.id}/comments`, { name: ' ', body: 'hi' })).status).toBe(422);
    expect((await post(`/api/pieces/${p.id}/comments`, { name: 'A', body: 'x'.repeat(501) })).status).toBe(422);
    expect((await post('/api/pieces/nope-nope-nope/comments', { name: 'A', body: 'hi' })).status).toBe(404);
  });

  it('closed comments are refused', async () => {
    const p = await piece('Closed');
    await admin.post('settings', { settings: { 'comments-open': false } });
    const answer = await post(`/api/pieces/${p.id}/comments`, { name: 'A', body: 'hi' });
    await admin.post('settings', { settings: { 'comments-open': true } });
    expect(answer.status).toBe(403);
  });
});

describe('visits', () => {
  it('count likes and views, sent as text like a beacon', async () => {
    const p = await piece('Counted');
    const sent = await request('/api/visits', {
      method: 'POST',
      headers: { 'content-type': 'text/plain' },
      body: JSON.stringify({ likes: { [p.id]: 1 }, views: { [p.id]: 3, 'not-a-piece': 5 } }),
    });
    expect(sent.status).toBe(200);
    const overview = await admin.get('overview');
    expect(overview.body.pieces.find((x) => x.id === p.id)).toMatchObject({ likes: 1, views: 3 });
  });

  it('do not count a site that is no partner', async () => {
    await post('/api/visits', { from: 'stranger.example', via: 'stranger.example', views: {} });
    const overview = await admin.get('overview');
    expect(overview.body.partners.find((x) => x.domain === 'stranger.example')).toBeUndefined();
  });
});

describe('subscribing', () => {
  it('answers the same for a new and a known address', async () => {
    const first = await post('/api/subscribe', { email: 'fan@example.com' });
    expect(first.status).toBe(202);
    const again = await post('/api/subscribe', { email: 'FAN@example.com' });
    expect(again.status).toBe(202);
    expect(again.body).toEqual(first.body);
    const overview = await admin.get('overview');
    expect(overview.body.subscribers.requested).toBeGreaterThanOrEqual(1);
  });

  it('refuses what is no address', async () => {
    expect((await post('/api/subscribe', { email: 'nope' })).status).toBe(422);
  });

  it('a stale token is refused, leaving with one is quiet', async () => {
    expect((await post('/api/subscribe/confirm', { token: 'x'.repeat(72) })).status).toBe(410);
    expect((await post('/api/subscribe/leave', { token: 'x'.repeat(72) })).status).toBe(200);
  });
});

describe('the card for partners', () => {
  it('names the site and its offers', async () => {
    await admin.post('settings', { settings: { name: 'Ana', domain: 'ana.example' } });
    await admin.post('partners', { domain: 'ben.example' });
    const card = await json('/.well-known/creajump.json');
    expect(card.status).toBe(200);
    expect(card.body).toMatchObject({ creajump: 1, domain: 'ana.example', name: 'Ana', feed: '/api/feed' });
    expect(card.body.partners).toContain('ben.example');
  });

  it('a notice from a site whose card cannot be read changes nothing', async () => {
    const answer = await post('/api/partners/notify', { from: 'unreachable.invalid' });
    expect(answer.status).toBe(422);
  });
});

describe('the pages', () => {
  it('are served from the assets, an unknown path gets the feed page', async () => {
    const page = await request('/some/where');
    expect(page.status).toBe(200);
    expect(await page.text()).toContain('<div id="app">');
  });

  it('an unknown API path is a JSON 404', async () => {
    const answer = await json('/api/nothing');
    expect(answer.status).toBe(404);
  });
});

export { adminToken };
