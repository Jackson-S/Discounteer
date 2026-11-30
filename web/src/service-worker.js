/// <reference types="@sveltejs/kit" />
/// <reference lib="webworker" />
// Makes Discounteer installable and usable offline: the app shell is cached per build, and the latest
// deals/stats responses are kept so saved codes can be shown in a shop with no reception.
import { build, files, version } from '$service-worker';

const SHELL = `shell-${version}`;
const DATA = 'discounteer-data';
const ASSETS = [...build, ...files.filter((f) => !f.endsWith('.webmanifest')), '/'];
// GET endpoints whose last response is kept for offline use (network first, cache as fallback).
const OFFLINE_API = [/^\/api\/deals$/, /^\/api\/stats$/, /^\/api\/auth\/state$/, /^\/api\/me$/, /^\/api\/emails\/\d+$/];

self.addEventListener('install', (event) => {
  event.waitUntil(caches.open(SHELL).then((c) => c.addAll(ASSETS)).then(() => self.skipWaiting()));
});

self.addEventListener('activate', (event) => {
  event.waitUntil(
    caches.keys()
      .then((keys) => Promise.all(keys.filter((k) => k.startsWith('shell-') && k !== SHELL).map((k) => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

self.addEventListener('fetch', (event) => {
  const req = event.request;
  if (req.method !== 'GET') return;
  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;

  if (url.pathname.startsWith('/api/')) {
    if (OFFLINE_API.some((r) => r.test(url.pathname))) event.respondWith(networkFirst(req));
    return;
  }
  if (req.mode === 'navigate') {
    // SPA: every route is index.html. Online uses the server; offline uses the cached shell.
    event.respondWith(fetch(req).catch(async () => (await caches.match('/')) ?? Response.error()));
    return;
  }
  if (ASSETS.includes(url.pathname)) {
    event.respondWith(caches.match(req).then((hit) => hit ?? fetch(req)));
  }
});

async function networkFirst(req) {
  const cache = await caches.open(DATA);
  try {
    const res = await fetch(req);
    if (res.ok) cache.put(req, res.clone());
    return res;
  } catch {
    const hit = await cache.match(req);
    if (hit) {
      const headers = new Headers(hit.headers);
      headers.set('X-Discounteer-Offline', '1');
      return new Response(hit.body, { status: hit.status, headers });
    }
    return new Response(JSON.stringify({ error: "You're offline and this hasn't been saved yet." }), {
      status: 503,
      headers: { 'Content-Type': 'application/json' }
    });
  }
}
