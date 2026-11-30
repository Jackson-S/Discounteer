<script>
  import { goto } from '$app/navigation';
  import { api } from '$lib/api.js';
  import { session, refreshSession } from '$lib/session.svelte.js';

  let mode = $state(session.hasUsers ? 'login' : 'register');
  let email = $state('');
  let password = $state('');
  let displayName = $state('');
  let error = $state('');
  let busy = $state(false);

  $effect(() => {
    if (!session.hasUsers) mode = 'register';
  });

  async function retry() {
    try {
      await refreshSession();
    } catch (e) {
      session.error = e.message || 'The server did not respond';
    }
  }

  async function submit(e) {
    e.preventDefault();
    error = '';
    busy = true;
    try {
      if (mode === 'login') {
        await api.post('/auth/login', { email, password });
      } else {
        const timezone = Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
        await api.post('/auth/register', { email, password, displayName, timezone });
      }
      await refreshSession();
      goto(session.user && mode === 'register' ? '/mailboxes' : '/');
    } catch (err) {
      error = err.message;
    } finally {
      busy = false;
    }
  }
</script>

<div class="wrap">
  <div class="ticket">
    <div class="body">
      <div class="logo">Discounteer</div>
      <h1>{mode === 'login' ? 'Sign in' : session.hasUsers ? 'Create an account' : 'Set up Discounteer'}</h1>
      <p class="muted">
        {#if !session.hasUsers}
          You're the first person here, so this account will be the admin.
        {:else if mode === 'login'}
          Deals from your newsletter inbox, sorted and waiting.
        {:else}
          Create your account, then connect the mailbox you use for newsletters.
        {/if}
      </p>

      {#if session.error}
        <div class="server-error" role="alert">
          <strong>Discounteer's server returned an error, so sign-in may not work.</strong>
          <span class="small">{session.error}</span>
          <button type="button" class="btn small" onclick={retry}>Try again</button>
        </div>
      {/if}

      <form onsubmit={submit} class="stack">
        {#if mode === 'register'}
          <label class="field">Name <input type="text" bind:value={displayName} autocomplete="name" /></label>
        {/if}
        <label class="field">Email <input type="email" bind:value={email} required autocomplete="email" /></label>
        <label class="field">
          Password
          <input type="password" bind:value={password} required minlength={mode === 'register' ? 10 : undefined} autocomplete={mode === 'login' ? 'current-password' : 'new-password'} />
          {#if mode === 'register'}<span class="hint">At least 10 characters.</span>{/if}
        </label>
        {#if error}<p class="error-text" role="alert">{error}</p>{/if}
        <button class="btn primary" disabled={busy}>{mode === 'login' ? 'Sign in' : 'Create account'}</button>
      </form>

      {#if session.hasUsers && session.registrationOpen}
        <p class="switch-mode small">
          {#if mode === 'login'}
            New here? <button class="link" onclick={() => (mode = 'register')}>Create an account</button>
          {:else}
            Already have an account? <button class="link" onclick={() => (mode = 'login')}>Sign in</button>
          {/if}
        </p>
      {/if}
    </div>
    <div class="stub" aria-hidden="true">
      <span>Members only</span>
    </div>
  </div>
</div>

<style>
  .wrap { min-height: 100vh; display: grid; place-items: center; padding: 1.5rem; }
  .ticket {
    display: grid; grid-template-columns: 1fr 4.5rem; width: min(30rem, 100%);
    background: var(--surface); border: 2px solid var(--ink); border-radius: 14px; position: relative;
  }
  .body { padding: 2rem 1.75rem; display: grid; gap: 1rem; }
  .logo { font-weight: 800; font-stretch: 122%; letter-spacing: -0.02em; }
  h1 { font-size: var(--t-2xl); }
  .stub {
    background: var(--tag); color: var(--tag-ink); border-left: 2px dashed var(--ink); border-radius: 0 12px 12px 0;
    display: grid; place-items: center; position: relative;
  }
  .stub span { writing-mode: vertical-rl; transform: rotate(180deg); font-weight: 800; font-stretch: 125%; font-size: 1.1rem; letter-spacing: 0.02em; }
  .stub::before, .stub::after {
    content: ''; position: absolute; left: -0.8rem; width: 1.5rem; height: 1.5rem; border-radius: 50%;
    background: var(--paper); border: 2px solid var(--ink);
  }
  .stub::before { top: -0.8rem; clip-path: inset(50% 0 0 0); }
  .stub::after { bottom: -0.8rem; clip-path: inset(0 0 50% 0); }
  .switch-mode { color: var(--muted); }
  .server-error { display: grid; gap: 0.35rem; justify-items: start; padding: 0.75rem 0.9rem; border: 2px solid var(--clearance); border-radius: var(--r-sm); }
  .link { background: none; border: none; padding: 0; font: inherit; color: var(--go); font-weight: 650; text-decoration: underline; cursor: pointer; }
</style>
