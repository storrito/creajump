#!/usr/bin/env node
// Moves a creator's archive from Instagram or TikTok onto the site, in
// the order it was first posted. Each video keeps its first posting time
// and its caption. Running it again skips what is there already, and
// also what the creator took down.
//
//   node bin/import.mjs instagram <unzipped export folder> [--dry-run] [--stories] [--limit N]
//   node bin/import.mjs tiktok <unzipped export folder or user_data_tiktok.json> [--dry-run] [--limit N]
//
// Instagram: "Download your information" in the JSON format, with media.
// The export holds the video files; posts, reels and (with --stories)
// stories are read from every JSON file in the folder.
//
// TikTok: "Download your data" in the JSON format. The export holds a
// link per posted video, not the file: each is downloaded, and when the
// link no longer works yt-dlp (if on the PATH) tries the video's page.
//
// The site comes from site.json, the key for the job from the creator's
// Cloudflare login, like bin/publish.mjs.
import { createHash } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { basename, join, resolve } from 'node:path';
import { agentConfig } from './agent-key.mjs';
import { publish } from './publish.mjs';

const videoFile = /\.(mp4|mov|m4v|webm)$/i;

// Instagram writes UTF-8 text as if each byte were a character ("Ã¤"
// for "ä"); this turns it back.
export function fixText(s) {
  if (typeof s !== 'string' || ![...s].every((c) => c.charCodeAt(0) < 256)) return s || '';
  try {
    const fixed = Buffer.from(s, 'latin1').toString('utf8');
    return fixed.includes('�') ? s : fixed;
  } catch {
    return s;
  }
}

function jsonFiles(dir) {
  const found = [];
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const path = join(dir, entry.name);
    if (entry.isDirectory()) found.push(...jsonFiles(path));
    else if (entry.name.endsWith('.json')) found.push(path);
  }
  return found;
}

function stableId(prefix, value) {
  return `${prefix}-${createHash('sha256').update(value).digest('hex').slice(0, 32)}`;
}

// Every video of an Instagram export: objects with a uri to a video file
// and a creation_timestamp, wherever they sit. A post's caption may sit
// on the post around its media.
export function instagramVideos(root, { stories = false } = {}) {
  const videos = new Map();
  const walk = (node, caption, file) => {
    if (Array.isArray(node)) return node.forEach((n) => walk(n, caption, file));
    if (!node || typeof node !== 'object') return;
    const own = typeof node.title === 'string' && node.title ? node.title : caption;
    if (typeof node.uri === 'string' && videoFile.test(node.uri) && node.creation_timestamp) {
      const story = /stories/i.test(node.uri) || /stories/i.test(file);
      if (!story || stories) {
        videos.set(node.uri, {
          id: stableId('ig', node.uri),
          path: join(root, node.uri),
          caption: fixText(own || ''),
          originalAt: new Date(node.creation_timestamp * 1000).toISOString(),
          source: story ? 'import:instagram-story' : 'import:instagram',
        });
      }
    }
    for (const value of Object.values(node)) walk(value, own, file);
  };
  for (const file of jsonFiles(root)) {
    if (/messages|inbox/i.test(file)) continue;
    try { walk(JSON.parse(readFileSync(file, 'utf8')), '', file); } catch { /* not ours */ }
  }
  return [...videos.values()].sort((a, b) => a.originalAt.localeCompare(b.originalAt));
}

function tiktokTime(s) {
  const m = String(s || '').match(/^(\d{4}-\d{2}-\d{2})[ T](\d{2}:\d{2}:\d{2})/);
  return m ? new Date(`${m[1]}T${m[2]}Z`).toISOString() : null;
}

// The creator's own posted videos in a TikTok export: entries with a
// Date and a Link inside the part about videos the creator posted (not
// the liked, favourite or watched ones).
export function tiktokVideos(data) {
  const videos = new Map();
  const walk = (node, path) => {
    if (Array.isArray(node)) return node.forEach((n) => walk(n, path));
    if (!node || typeof node !== 'object') return;
    const link = node.Link || node.link || node.VideoLink;
    const date = node.Date || node.date;
    const posted = /(^|\/)(video|post)s?(\/|$)/i.test(path) && !/like|favou?rite|watch|browsing|share|repost/i.test(path);
    if (posted && typeof link === 'string' && /^https?:\/\//.test(link) && tiktokTime(date)) {
      videos.set(link, {
        id: stableId('tt', link),
        link,
        caption: node.Title || node.Description || node.Desc || '',
        originalAt: tiktokTime(date),
        source: 'import:tiktok',
      });
    }
    for (const [key, value] of Object.entries(node)) walk(value, `${path}/${key}`);
  };
  walk(data, '');
  return [...videos.values()].sort((a, b) => a.originalAt.localeCompare(b.originalAt));
}

async function download(video, dir) {
  const target = join(dir, 'video.mp4');
  try {
    const response = await fetch(video.link, { redirect: 'follow' });
    const type = response.headers.get('content-type') || '';
    if (response.ok && type.startsWith('video/')) {
      writeFileSync(target, Buffer.from(await response.arrayBuffer()));
      return target;
    }
  } catch { /* try yt-dlp */ }
  try {
    execFileSync('yt-dlp', ['-q', '--no-playlist', '-f', 'mp4/best', '-o', target, video.link], { stdio: 'ignore' });
    if (existsSync(target)) return target;
  } catch { /* no yt-dlp or it failed */ }
  return null;
}

async function known(config, id) {
  const response = await fetch(`${config.site}/admin/api/pieces/${id}`, {
    headers: { authorization: `Bearer ${config.token}` },
  });
  if (!response.ok) throw new Error(`Checking ${id}: ${response.status}`);
  return (await response.json()).known;
}

function args(argv) {
  const [kind, from, ...rest] = argv;
  const options = { dryRun: rest.includes('--dry-run'), stories: rest.includes('--stories') };
  const limit = rest.indexOf('--limit');
  if (limit >= 0) options.limit = Number(rest[limit + 1]);
  return { kind, from, options };
}

async function main() {
  const { kind, from, options } = args(process.argv.slice(2));
  if (!['instagram', 'tiktok'].includes(kind) || !from || !existsSync(from)) {
    console.error('Usage: node bin/import.mjs instagram|tiktok <export folder> [--dry-run] [--stories] [--limit N]');
    process.exit(2);
  }
  let videos;
  if (kind === 'instagram') {
    videos = instagramVideos(resolve(from), options);
  } else {
    const file = statSync(from).isDirectory()
      ? jsonFiles(resolve(from)).find((f) => /user_data/i.test(basename(f))) || jsonFiles(resolve(from))[0]
      : resolve(from);
    if (!file) throw new Error('No JSON file in that folder: the export has to be in the JSON format.');
    videos = tiktokVideos(JSON.parse(readFileSync(file, 'utf8')));
  }
  if (options.limit) videos = videos.slice(0, options.limit);
  console.log(`${videos.length} videos in the ${kind} export.`);
  if (options.dryRun) {
    for (const v of videos) console.log(`${v.originalAt}  ${(v.path || v.link).slice(-60)}  ${v.caption.slice(0, 50).replace(/\n/g, ' ')}`);
    return;
  }
  // long enough for a large archive; the key ends by itself after it
  const config = await agentConfig({ hours: 12 });
  let added = 0, skipped = 0;
  const failed = [];
  for (const [i, video] of videos.entries()) {
    const label = `[${i + 1}/${videos.length}] ${video.originalAt.slice(0, 10)}`;
    if (await known(config, video.id)) { skipped++; continue; }
    const dir = mkdtempSync(join(tmpdir(), 'creajump-import-'));
    try {
      const file = video.path && existsSync(video.path) ? video.path : video.link ? await download(video, dir) : null;
      if (!file) { failed.push(video.path || video.link); console.log(`${label} not found`); continue; }
      await publish(config, file, { caption: video.caption, originalAt: video.originalAt, source: video.source, id: video.id });
      added++;
      console.log(`${label} published`);
    } catch (e) {
      failed.push(video.path || video.link);
      console.log(`${label} failed: ${e.message}`);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  }
  console.log(`Done: ${added} published, ${skipped} there already, ${failed.length} failed.`);
  if (failed.length) {
    writeFileSync('import-failed.txt', failed.join('\n') + '\n');
    console.log('The failed ones are listed in import-failed.txt.');
  }
}

if (import.meta.url === `file://${process.argv[1]}`) {
  main().catch((e) => { console.error(e.message); process.exit(1); });
}
