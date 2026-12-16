// What the tests of the Worker share: requests to the site as a visitor
// and as the creator's coding agent (AGENT_KEY, vitest.config.mjs).
import { SELF, env } from 'cloudflare:test';

export const origin = 'https://site.test';
export const adminToken = env.AGENT_KEY;

export function request(path, init = {}) {
  return SELF.fetch(new Request(origin + path, init));
}

export async function json(path, init = {}) {
  const response = await request(path, init);
  return { status: response.status, body: await response.json() };
}

export function post(path, body, headers = {}) {
  return json(path, {
    method: 'POST',
    headers: { 'content-type': 'application/json', ...headers },
    body: JSON.stringify(body),
  });
}

export const admin = {
  get: (path) => json(`/admin/api/${path}`, { headers: { authorization: `Bearer ${adminToken}` } }),
  post: (path, body) => post(`/admin/api/${path}`, body, { authorization: `Bearer ${adminToken}` }),
  put: (path, bytes, type) => json(`/admin/api/${path}`, {
    method: 'PUT',
    headers: { authorization: `Bearer ${adminToken}`, 'content-type': type },
    body: bytes,
  }),
  delete: (path) => json(`/admin/api/${path}`, { method: 'DELETE', headers: { authorization: `Bearer ${adminToken}` } }),
};

// A piece published the way the admin page does it: the video and the
// poster uploaded, then the piece.
export async function piece(caption = 'Hello', extra = {}) {
  const video = await admin.put('files?type=video/mp4', new Uint8Array([0, 0, 0, 24, 102, 116, 121, 112]), 'video/mp4');
  const poster = await admin.put('files?type=image/jpeg', new Uint8Array([255, 216, 255, 224]), 'image/jpeg');
  const published = await admin.post('pieces', {
    video: { key: video.body.key, type: 'video/mp4', width: 1080, height: 1920, duration: 9.5, bytes: 8 },
    poster: { key: poster.body.key },
    caption,
    ...extra,
  });
  return {
    id: published.body.id,
    video: video.body.key,
    poster: poster.body.key,
    status: published.status,
    notify: published.body.notify,
  };
}
