<script>
  import '../app.css';
  import { page } from '$app/state';
  import { goto } from '$app/navigation';
  import { onMount } from 'svelte';
  import { api } from '$lib/api.js';
  import { session, refreshSession, toasts } from '$lib/session.svelte.js';
  import { pwa, initPwa, clearOfflineData } from '$lib/pwa.svelte.js';

  let { children } = $props();
  let moreOpen = $state(false);

  const publicRoutes = ['/login'];
  const nav = [
    { href: '/', label: 'Deals', tab: true },
    { href: '/ozbargain', label: 'OzBargain', tab: true },
    { href: '/emails', label: 'Emails' },
    { href: '/senders', label: 'Senders' },
    { href: '/mailboxes', label: 'Mailboxes' },
    { href: '/roundup', label: 'Round-up', tab: true },
    { href: '/settings', label: 'Settings' }
  ];
  const moreItems = $derived([
    ...nav.filter((n) => !n.tab),
    ...(session.user?.isAdmin ? [{ href: '/admin', label: 'Admin' }] : [])
  ]);

  onMount(async () => {
    initPwa();
    try {
      await refreshSession();
    } catch (e) {
      session.error = e.message || 'The server did not respond';
      session.loaded = true;
    }
  });

  $effect(() => {
    if (!session.loaded) return;
    const path = page.url.pathname;
    if (!session.user && !publicRoutes.includes(path)) goto('/login', { replaceState: true });
    if (session.user && path === '/login') goto('/', { replaceState: true });
  });

  $effect(() => {
    page.url.pathname;
    moreOpen = false;
  });

  function active(href) {
    const p = page.url.pathname;
    return href === '/' ? p === '/' : p === href || p.startsWith(href + '/');
  }
  const moreActive = $derived(moreItems.some((i) => active(i.href)));

  async function logout() {
    await api.post('/auth/logout');
    await clearOfflineData();
    session.user = null;
    goto('/login');
  }
</script>

<svelte:window onkeydown={(e) => e.key === 'Escape' && (moreOpen = false)} />

{#if !session.loaded}
  <div class="boot" aria-busy="true"></div>
{:else if !session.user}
  {@render children()}
{:else}
  <div class="shell">
    <header class="side">
      <a class="brand" href="/" aria-label="Discounteer home">
        <svg viewBox="0 0 64 64" aria-hidden="true"><path d="M8 14h48v12a6 6 0 0 0 0 12v12H8V38a6 6 0 0 0 0-12z" fill="var(--tag)" stroke="currentColor" stroke-width="4" stroke-linejoin="round"/><path d="M40 16v32" stroke="currentColor" stroke-width="3" stroke-dasharray="3 4"/><circle cx="22" cy="26" r="3.5" fill="currentColor"/><circle cx="30" cy="38" r="3.5" fill="currentColor"/><path d="M32 24 20 40" stroke="currentColor" stroke-width="3" stroke-linecap="round"/></svg>
        <span>Discounteer</span>
      </a>
      <nav class="sidenav" aria-label="Main">
        {#each nav as item}
          <a href={item.href} class:active={active(item.href)} aria-current={active(item.href) ? 'page' : undefined}>{item.label}</a>
        {/each}
        {#if session.user.isAdmin}
          <a href="/admin" class:active={active('/admin')} aria-current={active('/admin') ? 'page' : undefined}>Admin</a>
        {/if}
        <div class="me">
          <span class="who" title={session.user.email}>{session.user.displayName || session.user.email}</span>
          <button class="btn quiet small" onclick={logout}>Sign out</button>
        </div>
      </nav>
    </header>

    <main>
      {#if !pwa.online}
        <div class="offline" role="status">You're offline. Showing deals saved on this device.</div>
      {/if}
      {@render children()}
    </main>

    <!-- Phone navigation: thumb-reachable tabs along the bottom edge. -->
    <nav class="tabbar" aria-label="Main">
      {#each nav.filter((n) => n.tab) as item}
        <a href={item.href} class:active={active(item.href)} aria-current={active(item.href) ? 'page' : undefined}>
          <span class="ico" aria-hidden="true">
            {#if item.href === '/'}
              <svg viewBox="0 0 24 24"><path d="M3 6h18v4a2 2 0 0 0 0 4v4H3v-4a2 2 0 0 0 0-4z" /><path d="M15 7v10" stroke-dasharray="1.5 2" /></svg>
            {:else if item.href === '/ozbargain'}
              <svg viewBox="0 0 24 24"><circle cx="10.5" cy="10.5" r="6" /><path d="m15 15 5 5" /><path d="M8 12.5 13 8.5M8.3 8.6h.01M12.7 12.4h.01" /></svg>
            {:else}
              <svg viewBox="0 0 24 24"><rect x="4" y="5" width="16" height="15" rx="2" /><path d="M8 3v4M16 3v4M4 10h16" /></svg>
            {/if}
          </span>
          {item.label}
        </a>
      {/each}
      <button class:active={moreActive || moreOpen} aria-expanded={moreOpen} aria-controls="more-sheet" onclick={() => (moreOpen = !moreOpen)}>
        <span class="ico" aria-hidden="true"><svg viewBox="0 0 24 24"><circle cx="5" cy="12" r="1.6" /><circle cx="12" cy="12" r="1.6" /><circle cx="19" cy="12" r="1.6" /></svg></span>
        More
      </button>
    </nav>

    {#if moreOpen}
      <button class="scrim" aria-label="Close menu" onclick={() => (moreOpen = false)}></button>
      <div class="sheet" id="more-sheet" role="dialog" aria-label="More">
        {#each moreItems as item}
          <a href={item.href} class:active={active(item.href)}>{item.label}</a>
        {/each}
        <div class="sheet-me">
          <span class="who">{session.user.email}</span>
          <button class="btn small" onclick={logout}>Sign out</button>
        </div>
      </div>
    {/if}
  </div>
{/if}

<div class="toasts" role="status" aria-live="polite">
  {#each toasts.items as t (t.id)}
    <div class="toast {t.kind}">{t.message}</div>
  {/each}
</div>

<style>
  .boot { min-height: 100vh; }
  .shell { display: grid; grid-template-columns: 15rem 1fr; min-height: 100vh; }
  .side {
    position: sticky; top: 0; height: 100vh; padding: 1.25rem 1rem;
    border-right: 1.5px solid var(--line); background: var(--surface);
    display: flex; flex-direction: column; gap: 1.5rem;
  }
  .brand { display: flex; align-items: center; gap: 0.55rem; text-decoration: none; font-weight: 800; font-stretch: 122%; font-size: 1.15rem; letter-spacing: -0.02em; }
  .brand svg { width: 2rem; height: 2rem; }
  .sidenav { display: flex; flex-direction: column; gap: 0.15rem; flex: 1; }
  .sidenav a { text-decoration: none; padding: 0.5rem 0.7rem; border-radius: var(--r-sm); font-weight: 560; color: var(--ink-2); }
  .sidenav a:hover { background: var(--surface-2); color: var(--ink); }
  .sidenav a.active { background: var(--ink); color: var(--surface); font-weight: 700; }
  .me { margin-top: auto; display: grid; gap: 0.3rem; padding-top: 1rem; border-top: 1.5px solid var(--line); }
  .who { font-size: var(--t-sm); font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; padding: 0 0.6rem; }
  .me .btn { justify-self: start; }
  main { padding: 2rem clamp(1rem, 3vw, 2.75rem) 4rem; max-width: 84rem; width: 100%; min-width: 0; }
  .offline { margin-bottom: 1rem; padding: 0.55rem 0.8rem; border-radius: var(--r-sm); background: var(--ink); color: var(--surface); font-size: var(--t-sm); font-weight: 600; }

  .tabbar, .sheet, .scrim { display: none; }

  .toasts { position: fixed; bottom: 1.25rem; right: 1.25rem; display: grid; gap: 0.5rem; z-index: 50; }
  .toast { background: var(--ink); color: var(--surface); padding: 0.7rem 1rem; border-radius: var(--r-sm); font-size: var(--t-sm); font-weight: 600; max-width: 26rem; box-shadow: 0 6px 20px rgb(0 0 0 / 0.2); animation: pop 0.18s ease-out; }
  .toast.error { background: var(--clearance); color: #fff; }
  @keyframes pop { from { transform: translateY(6px); opacity: 0; } }

  @media (max-width: 860px) {
    .shell { grid-template-columns: 1fr; }
    .side {
      position: sticky; top: 0; height: auto; z-index: 20; border-right: none; border-bottom: 1.5px solid var(--line);
      padding: calc(0.7rem + env(safe-area-inset-top)) max(1rem, env(safe-area-inset-right)) 0.7rem max(1rem, env(safe-area-inset-left));
    }
    .brand svg { width: 1.7rem; height: 1.7rem; }
    .sidenav { display: none; }
    main { padding: 1.25rem max(1rem, env(safe-area-inset-right)) calc(5.5rem + env(safe-area-inset-bottom)) max(1rem, env(safe-area-inset-left)); }

    .tabbar {
      display: grid; grid-template-columns: repeat(4, 1fr); position: fixed; left: 0; right: 0; bottom: 0; z-index: 30;
      background: var(--surface); border-top: 1.5px solid var(--line);
      padding: 0.3rem max(0.5rem, env(safe-area-inset-right)) calc(0.3rem + env(safe-area-inset-bottom)) max(0.5rem, env(safe-area-inset-left));
    }
    .tabbar a, .tabbar button {
      display: grid; justify-items: center; gap: 0.1rem; padding: 0.35rem 0; min-height: 3.1rem;
      font: inherit; font-size: 0.72rem; font-weight: 650; color: var(--muted); text-decoration: none;
      background: none; border: none; cursor: pointer; -webkit-tap-highlight-color: transparent;
    }
    .tabbar .ico { display: grid; place-items: center; width: 3.2rem; height: 1.75rem; border-radius: 99px; }
    .tabbar svg { width: 1.35rem; height: 1.35rem; fill: none; stroke: currentColor; stroke-width: 1.9; stroke-linecap: round; stroke-linejoin: round; }
    .tabbar button svg circle { fill: currentColor; stroke: none; }
    .tabbar .active { color: var(--ink); }
    .tabbar .active .ico { background: var(--tag); color: var(--tag-ink); }

    .scrim { display: block; position: fixed; inset: 0; z-index: 35; background: rgb(0 0 0 / 0.35); border: none; }
    .sheet {
      display: grid; position: fixed; left: 0; right: 0; bottom: 0; z-index: 40; background: var(--surface);
      border-radius: 16px 16px 0 0; padding: 0.75rem max(1rem, env(safe-area-inset-right)) calc(1rem + env(safe-area-inset-bottom)) max(1rem, env(safe-area-inset-left));
      box-shadow: 0 -8px 30px rgb(0 0 0 / 0.2); animation: rise 0.18s ease-out;
    }
    .sheet a { padding: 0.85rem 0.6rem; text-decoration: none; font-weight: 650; font-size: 1.05rem; border-bottom: 1px solid var(--line); }
    .sheet a.active { color: var(--go); }
    .sheet-me { display: flex; justify-content: space-between; align-items: center; gap: 1rem; padding-top: 0.9rem; }
    .sheet-me .who { padding: 0; color: var(--muted); }
    @keyframes rise { from { transform: translateY(30px); opacity: 0.3; } }

    .toasts { left: 1rem; right: 1rem; bottom: calc(5rem + env(safe-area-inset-bottom)); }
    .toast { max-width: none; }
  }
</style>
