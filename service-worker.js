const CACHE = 'depusic-v4';

const CORE = [
  './',
  './index.html',
  './style.css',
  './app.js',
  './manifest.json',
  './icon.svg'
];

// Install
self.addEventListener('install', event => {
  event.waitUntil(
    caches.open(CACHE).then(cache => cache.addAll(CORE))
  );

  self.skipWaiting();
});

// Activate
self.addEventListener('activate', event => {
  event.waitUntil(
    caches.keys().then(keys =>
      Promise.all(
        keys
          .filter(
            key =>
              key.startsWith('depusic-') &&
              key !== CACHE
          )
          .map(key => caches.delete(key))
      )
    )
  );

  self.clients.claim();
});

// Fetch
self.addEventListener('fetch', event => {
  const request = event.request;

  // Leave non-GET, cross-origin and audio Range requests untouched.
  if (
    request.method !== 'GET' ||
    new URL(request.url).origin !== self.location.origin ||
    request.headers.has('range')
  ) {
    return;
  }

  event.respondWith(
    (async () => {
      try {
        const response = await fetch(request);

        if (response && response.ok) {
          const cache = await caches.open(CACHE);

          try {
            await cache.put(request, response.clone());
          } catch (error) {
            // Ignore requests that cannot be stored in Cache.
          }
        }

        return response;

      } catch (error) {
        const cached = await caches.match(request);

        if (cached) {
          return cached;
        }

        if (request.mode === 'navigate') {
          return (
            await caches.match('./index.html')
          ) || Response.error();
        }

        return Response.error();
      }
    })()
  );
});
