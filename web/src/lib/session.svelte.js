import { api } from './api.js';

/** Global auth state shared by the layout and pages. */
export const session = $state({ loaded: false, user: null, hasUsers: true, registrationOpen: false, error: '' });

export async function refreshSession() {
  const s = await api.get('/auth/state');
  session.user = s.user;
  session.hasUsers = s.hasUsers;
  session.registrationOpen = s.registrationOpen;
  session.error = '';
  session.loaded = true;
  return s;
}

/** Small toast store. */
export const toasts = $state({ items: [] });
let nextId = 1;
export function toast(message, kind = 'info') {
  const id = nextId++;
  toasts.items.push({ id, message, kind });
  setTimeout(() => {
    toasts.items = toasts.items.filter((t) => t.id !== id);
  }, kind === 'error' ? 6000 : 3200);
}
