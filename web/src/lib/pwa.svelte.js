/** Install-as-app and connectivity state, shared by the layout and Settings. */
export const pwa = $state({
  canPrompt: false,
  installed: false,
  online: true,
  ios: false
});

let deferred = null;

export function initPwa() {
  if (typeof window === 'undefined') return;
  pwa.installed = window.matchMedia('(display-mode: standalone)').matches || window.navigator.standalone === true;
  pwa.ios = /iphone|ipad|ipod/i.test(navigator.userAgent) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1);
  pwa.online = navigator.onLine;
  window.addEventListener('beforeinstallprompt', (e) => {
    e.preventDefault();
    deferred = e;
    pwa.canPrompt = true;
  });
  window.addEventListener('appinstalled', () => {
    pwa.installed = true;
    pwa.canPrompt = false;
  });
  window.addEventListener('online', () => (pwa.online = true));
  window.addEventListener('offline', () => (pwa.online = false));
}

export async function promptInstall() {
  if (!deferred) return false;
  deferred.prompt();
  const { outcome } = await deferred.userChoice;
  deferred = null;
  pwa.canPrompt = false;
  return outcome === 'accepted';
}

/** Removes deals cached for offline use (called on sign-out so the next person can't see them). */
export async function clearOfflineData() {
  try {
    if ('caches' in window) await caches.delete('discounteer-data');
  } catch {
    /* ignore */
  }
}
