#!/usr/bin/env node
// Publishes videos on the site: each file made web-ready with ffmpeg
// (H.264 MP4, at most 1080x1920, moov atom first so it starts at once,
// AAC sound), a poster drawn from it, both uploaded through the admin
// API, then the piece published.
//
//   node bin/publish.mjs <video> [<video> …] [--caption "…"] [--original-at 2024-05-01T10:00:00Z]
//                        [--source import:instagram] [--keep] [--quiet]
//
// The site and its key come from .site.env (written by the setup) or the
// environment: SITE_URL=https://example.com and ADMIN_TOKEN=….
// --keep uploads the file as it is (only when it is an H.264 MP4 already).
// Followers get a notification of a new video a minute later; --quiet
// publishes without one (an import or an --original-at more than two
// days ago never notifies).
// Needs ffmpeg and ffprobe on the PATH.
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, statSync, existsSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

export function siteConfig() {
  const env = { ...process.env };
  if (existsSync('.site.env')) {
    for (const line of readFileSync('.site.env', 'utf8').split('\n')) {
      const m = line.match(/^\s*([A-Z_]+)\s*=\s*(.*)\s*$/);
      if (m && !env[m[1]]) env[m[1]] = m[2].replace(/^["']|["']$/g, '');
    }
  }
  if (!env.SITE_URL || !env.ADMIN_TOKEN) {
    throw new Error('SITE_URL and ADMIN_TOKEN are needed, in .site.env or the environment.');
  }
  return { site: env.SITE_URL.replace(/\/$/, ''), token: env.ADMIN_TOKEN };
}

async function api({ site, token }, method, path, body, type) {
  const response = await fetch(`${site}/admin/api/${path}`, {
    method,
    headers: { authorization: `Bearer ${token}`, ...(type ? { 'content-type': type } : {}) },
    body,
  });
  const text = await response.text();
  let parsed;
  try { parsed = JSON.parse(text); } catch { parsed = { error: text }; }
  if (!response.ok) throw new Error(`${method} ${path}: ${parsed.error || response.status}`);
  return parsed;
}

function probe(file) {
  const out = execFileSync('ffprobe', ['-v', 'error', '-select_streams', 'v:0', '-show_entries',
    'stream=width,height,codec_name:stream_side_data=rotation:format=duration', '-of', 'json', file]).toString();
  const info = JSON.parse(out);
  const stream = info.streams[0];
  const rotation = Math.abs(Number(stream.side_data_list?.find((d) => 'rotation' in d)?.rotation || 0));
  const turned = rotation === 90 || rotation === 270;
  return {
    width: turned ? stream.height : stream.width,
    height: turned ? stream.width : stream.height,
    codec: stream.codec_name,
    duration: Number(info.format.duration),
  };
}

// The web-ready MP4 and the poster, in a folder of their own.
export function prepare(file, keep) {
  const dir = mkdtempSync(join(tmpdir(), 'creajump-'));
  const video = join(dir, 'video.mp4');
  const poster = join(dir, 'poster.jpg');
  if (keep) {
    execFileSync('ffmpeg', ['-v', 'error', '-y', '-i', file, '-c', 'copy', '-movflags', '+faststart', video]);
  } else {
    execFileSync('ffmpeg', ['-v', 'error', '-y', '-i', file,
      '-vf', "scale='if(gt(iw,ih),min(1920,iw),-2)':'if(gt(iw,ih),-2,min(1920,ih))',scale=trunc(iw/2)*2:trunc(ih/2)*2",
      '-c:v', 'libx264', '-preset', 'medium', '-crf', '23', '-pix_fmt', 'yuv420p', '-profile:v', 'high',
      '-c:a', 'aac', '-b:a', '128k', '-movflags', '+faststart', video]);
  }
  const meta = probe(video);
  const at = Math.min(1, meta.duration / 2);
  execFileSync('ffmpeg', ['-v', 'error', '-y', '-ss', String(at), '-i', video, '-frames:v', '1',
    '-vf', 'scale=-2:min(1920\\,ih)', '-q:v', '3', poster]);
  return { dir, video, poster, meta };
}

async function uploadVideo(config, path) {
  const bytes = readFileSync(path);
  const started = await api(config, 'POST', 'uploads', JSON.stringify({ type: 'video/mp4' }), 'application/json');
  const parts = [];
  for (let i = 0, n = 1; i < bytes.length || n === 1; i += started['part-size'], n++) {
    const chunk = bytes.subarray(i, Math.min(bytes.length, i + started['part-size']));
    const q = `key=${encodeURIComponent(started.key)}&upload=${encodeURIComponent(started['upload-id'])}&n=${n}`;
    parts.push(await api(config, 'PUT', `uploads/part?${q}`, chunk, 'application/octet-stream'));
    if (i + started['part-size'] >= bytes.length) break;
  }
  await api(config, 'POST', 'uploads/complete', JSON.stringify({ key: started.key, 'upload-id': started['upload-id'], parts }), 'application/json');
  return { key: started.key, bytes: bytes.length };
}

export async function publish(config, file, { caption = '', originalAt, source, keep = false, id, quiet = false } = {}) {
  const { dir, video, poster, meta } = prepare(file, keep);
  try {
    const uploaded = await uploadVideo(config, video);
    const posterKey = (await api(config, 'PUT', 'files?type=image/jpeg', readFileSync(poster), 'image/jpeg')).key;
    const body = {
      video: { key: uploaded.key, type: 'video/mp4', width: meta.width, height: meta.height, duration: meta.duration, bytes: uploaded.bytes },
      poster: { key: posterKey },
      caption,
      ...(originalAt ? { 'original-at': originalAt } : {}),
      ...(source ? { source } : {}),
      ...(id ? { id } : {}),
      ...(quiet ? { notify: false } : {}),
    };
    return await api(config, 'POST', 'pieces', JSON.stringify(body), 'application/json');
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

function args(argv) {
  const files = [];
  const options = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--caption') options.caption = argv[++i];
    else if (a === '--original-at') options.originalAt = argv[++i];
    else if (a === '--source') options.source = argv[++i];
    else if (a === '--keep') options.keep = true;
    else if (a === '--quiet') options.quiet = true;
    else files.push(a);
  }
  return { files, options };
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const { files, options } = args(process.argv.slice(2));
  if (!files.length) {
    console.error('Usage: node bin/publish.mjs <video> [<video> …] [--caption "…"] [--original-at <ISO time>] [--keep] [--quiet]');
    process.exit(2);
  }
  const config = siteConfig();
  for (const file of files) {
    statSync(file);
    const answer = await publish(config, file, options);
    const note = !answer.published ? ' (was there already)' : answer.notify ? ' (followers get a notification in a minute)' : '';
    console.log(`${file} -> ${config.site}/p/${answer.id}${note}`);
  }
}
