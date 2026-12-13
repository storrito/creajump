// The export readers of bin/import.mjs, on small made-up exports shaped
// like the real ones.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fixText, instagramVideos, tiktokVideos } from '../../bin/import.mjs';

test('Instagram text written byte by byte turns back into UTF-8', () => {
  assert.equal(fixText('SchÃ¶n ð\u009f\u0098\u0080'), 'Schön 😀');
  assert.equal(fixText('plain'), 'plain');
  assert.equal(fixText('Schön'), 'Schön');
});

test('an Instagram export: reels and post videos, oldest first, stories only when asked', () => {
  const root = mkdtempSync(join(tmpdir(), 'ig-'));
  try {
    mkdirSync(join(root, 'your_instagram_activity/content'), { recursive: true });
    writeFileSync(join(root, 'your_instagram_activity/content/reels.json'), JSON.stringify({
      ig_reels_media: [{ media: [{ uri: 'media/reels/202405/r1.mp4', creation_timestamp: 1714550400, title: 'Reel one' }] }],
    }));
    writeFileSync(join(root, 'your_instagram_activity/content/posts_1.json'), JSON.stringify([
      { title: 'A post caption', creation_timestamp: 1704067200,
        media: [{ uri: 'media/posts/202401/p1.mp4', creation_timestamp: 1704067200, title: '' },
                { uri: 'media/posts/202401/p1.jpg', creation_timestamp: 1704067200, title: '' }] },
    ]));
    writeFileSync(join(root, 'your_instagram_activity/content/stories.json'), JSON.stringify({
      ig_stories: [{ uri: 'media/stories/202402/s1.mp4', creation_timestamp: 1706745600, title: '' }],
    }));
    const videos = instagramVideos(root);
    assert.deepEqual(videos.map((v) => [v.caption, v.originalAt, v.source]), [
      ['A post caption', '2024-01-01T00:00:00.000Z', 'import:instagram'],
      ['Reel one', '2024-05-01T08:00:00.000Z', 'import:instagram'],
    ]);
    assert.match(videos[0].id, /^ig-[0-9a-f]{32}$/);
    assert.equal(instagramVideos(root).map((v) => v.id).join(), videos.map((v) => v.id).join(), 'the same id each run');
    assert.equal(instagramVideos(root, { stories: true }).length, 3);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('a TikTok export: only the videos the creator posted', () => {
  const data = {
    Activity: {
      'Like List': { ItemFavoriteList: [{ Date: '2024-03-01 10:00:00', Link: 'https://www.tiktokv.com/share/video/1/' }] },
      'Video Browsing History': { VideoList: [{ Date: '2024-03-02 10:00:00', Link: 'https://www.tiktokv.com/share/video/2/' }] },
    },
    Video: {
      Videos: {
        VideoList: [
          { Date: '2024-02-01 12:30:00', Link: 'https://www.tiktokv.com/share/video/10/', Likes: '5' },
          { Date: '2023-12-24 18:00:00', Link: 'https://www.tiktokv.com/share/video/11/', Title: 'Xmas' },
        ],
      },
    },
  };
  const videos = tiktokVideos(data);
  assert.deepEqual(videos.map((v) => [v.originalAt, v.caption]), [
    ['2023-12-24T18:00:00.000Z', 'Xmas'],
    ['2024-02-01T12:30:00.000Z', ''],
  ]);
  assert.match(videos[0].id, /^tt-[0-9a-f]{32}$/);
});
