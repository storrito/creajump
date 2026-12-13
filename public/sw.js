// The site's service worker, only for notifications of new videos
// (creajump.worker.push sends them). It caches nothing and has no fetch
// handler: the pages and videos load as they would without it.

self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (event) => event.waitUntil(self.clients.claim()));

self.addEventListener('push', (event) => {
  let message = {};
  try {
    message = event.data ? event.data.json() : {};
  } catch (_) {
    message = {};
  }
  event.waitUntil(self.registration.showNotification(message.title || self.location.hostname, {
    body: message.body || '',
    icon: message.icon,
    // one notification for the newest video, not a pile of them
    tag: 'new-video',
    renotify: true,
    data: { url: message.url || '/' },
  }));
});

self.addEventListener('notificationclick', (event) => {
  event.notification.close();
  const url = new URL((event.notification.data && event.notification.data.url) || '/', self.location.origin);
  if (url.origin !== self.location.origin) return;
  event.waitUntil((async () => {
    const open = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
    const tab = open.find((client) => new URL(client.url).origin === self.location.origin);
    if (tab) {
      await tab.focus();
      try {
        return await tab.navigate(url.href);
      } catch (_) {
        // a page this worker does not control cannot be sent elsewhere
      }
    }
    return self.clients.openWindow(url.href);
  })());
});

// The browser renewed the subscription: the site learns the new address
// and forgets the old one.
self.addEventListener('pushsubscriptionchange', (event) => {
  event.waitUntil((async () => {
    const old = event.oldSubscription;
    const key = old && old.options && old.options.applicationServerKey;
    const fresh = event.newSubscription
      || (key && await self.registration.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: key }));
    if (!fresh) return;
    await fetch('/api/follow', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ subscription: fresh.toJSON(), replaces: old && old.endpoint }),
    });
  })());
});
