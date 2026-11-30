<script>
  import { onMount } from 'svelte';
  import { page } from '$app/state';
  import { goto } from '$app/navigation';
  import { api } from '$lib/api.js';
  import { toast, session } from '$lib/session.svelte.js';
  import { relative } from '$lib/format.js';

  // Providers that still accept app passwords over IMAP.
  const presets = {
    fastmail: { label: 'Fastmail', imapHost: 'imap.fastmail.com', imapPort: 993, imapSecurity: 'ssl', smtpHost: 'smtp.fastmail.com', smtpPort: 465, smtpSecurity: 'ssl', note: 'Create an app password under Settings → Privacy & Security.' },
    icloud: { label: 'iCloud', imapHost: 'imap.mail.me.com', imapPort: 993, imapSecurity: 'ssl', smtpHost: 'smtp.mail.me.com', smtpPort: 587, smtpSecurity: 'starttls', note: 'Use an app-specific password from account.apple.com.' },
    yahoo: { label: 'Yahoo', imapHost: 'imap.mail.yahoo.com', imapPort: 993, imapSecurity: 'ssl', smtpHost: 'smtp.mail.yahoo.com', smtpPort: 465, smtpSecurity: 'ssl', note: 'Generate an app password in Yahoo account security.' },
    gmail: { label: 'Gmail (app password)', imapHost: 'imap.gmail.com', imapPort: 993, imapSecurity: 'ssl', smtpHost: 'smtp.gmail.com', smtpPort: 465, smtpSecurity: 'ssl', note: 'Only if your Google account still offers app passwords. Otherwise use Sign in with Google.' },
    custom: { label: 'Other', note: '' }
  };
  const providerLabel = { oauth_google: 'Google sign-in', oauth_microsoft: 'Microsoft sign-in' };

  const blank = () => ({
    id: null, label: '', imapHost: '', imapPort: 993, imapSecurity: 'ssl', imapUsername: '', imapPassword: '', inboxFolder: 'INBOX',
    spamFolder: '', smtpHost: '', smtpPort: 465, smtpSecurity: 'ssl', smtpUsername: '', smtpPassword: '', smtpFrom: '', enabled: true,
    initialSyncDays: 14, authType: 'password'
  });

  let accounts = $state([]);
  let providers = $state([]);
  let loaded = $state(false);
  let choosing = $state(false);
  let editing = $state(null);
  let preset = $state('fastmail');
  let testResult = $state(null);
  let busy = $state('');

  async function load() {
    try {
      [accounts, providers] = await Promise.all([api.get('/accounts'), api.get('/oauth/providers')]);
    } catch (e) {
      toast(e.message, 'error');
    }
    loaded = true;
  }

  onMount(() => {
    const q = page.url.searchParams;
    if (q.get('connected')) toast(`Connected ${q.get('connected')}. The first check starts within a few minutes.`);
    if (q.get('oauthError')) toast(q.get('oauthError'), 'error');
    if (q.has('connected') || q.has('oauthError')) goto('/mailboxes', { replaceState: true });
    load();
  });

  async function signIn(providerId, accountId = null) {
    busy = `oauth-${providerId}`;
    try {
      const { url } = await api.post(`/oauth/${providerId}/start`, { accountId });
      window.location.href = url;
    } catch (e) {
      toast(e.message, 'error');
      busy = '';
    }
  }

  function pick(p) {
    const { label, note, ...rest } = p;
    return rest;
  }
  function usePassword(key) {
    preset = key;
    editing = { ...blank(), ...pick(presets[key]) };
    choosing = false;
    testResult = null;
  }
  function edit(a) {
    editing = { ...blank(), ...a, imapPassword: '', smtpPassword: '', spamFolder: a.spamFolder ?? '', smtpHost: a.smtpHost ?? '', smtpUsername: a.smtpUsername ?? '', smtpFrom: a.smtpFrom ?? '' };
    preset = 'custom';
    choosing = false;
    testResult = null;
  }
  const isOAuth = $derived(editing && editing.authType !== 'password');

  function payload() {
    const e = editing;
    return {
      ...e,
      imapPort: Number(e.imapPort), smtpPort: e.smtpHost ? Number(e.smtpPort) : null, initialSyncDays: Number(e.initialSyncDays),
      spamFolder: e.spamFolder || null, smtpHost: e.smtpHost || null, smtpSecurity: e.smtpHost ? e.smtpSecurity : null,
      smtpUsername: e.smtpUsername || null, smtpPassword: e.smtpPassword || null, smtpFrom: e.smtpFrom || null,
      imapPassword: e.imapPassword || null
    };
  }

  async function test() {
    busy = 'test';
    testResult = null;
    try { testResult = await api.post('/accounts/test', payload()); } catch (e) { toast(e.message, 'error'); }
    busy = '';
  }

  async function save(ev) {
    ev.preventDefault();
    busy = 'save';
    try {
      if (editing.id) await api.put(`/accounts/${editing.id}`, payload());
      else await api.post('/accounts', payload());
      toast(editing.id ? 'Mailbox saved' : 'Mailbox added. The first check starts within a few minutes.');
      editing = null;
      await load();
    } catch (e) {
      toast(e.message, 'error');
    }
    busy = '';
  }

  async function remove(a) {
    if (!confirm(`Remove ${a.label || a.imapUsername}? Its emails and deals are deleted from Discounteer (not from the mailbox).`)) return;
    await api.del(`/accounts/${a.id}`);
    toast('Mailbox removed');
    load();
  }

  async function poll(a) {
    busy = `poll-${a.id}`;
    try {
      const r = await api.post(`/accounts/${a.id}/poll`);
      toast(`Checked: ${r.newEmails} new email${r.newEmails === 1 ? '' : 's'}, ${r.newDeals} deal${r.newDeals === 1 ? '' : 's'}${r.rescued ? `, ${r.rescued} rescued from spam` : ''}`);
    } catch (e) {
      toast(e.message, 'error');
    }
    busy = '';
    load();
  }

  const providerOf = (a) => a.authType.replace('oauth_', '');
</script>

<div class="page-head">
  <div>
    <h1>Mailboxes</h1>
    <p>Connect the address you give to shops and newsletters. Discounteer reads it over IMAP and sends your round-ups through it to your main address.</p>
  </div>
  {#if !editing && !choosing}<button class="btn primary" onclick={() => (choosing = true)}>Add a mailbox</button>{/if}
</div>

{#if choosing}
  <div class="panel stack">
    <h2>Add a mailbox</h2>
    <p class="lead">Gmail and Outlook.com don't accept passwords from mail apps anymore, so connect them by signing in.</p>
    <div class="signin">
      {#each providers as p}
        <div class="option">
          <button class="btn primary big" disabled={!p.configured || busy === `oauth-${p.id}`} onclick={() => signIn(p.id)}>
            Sign in with {p.name}
          </button>
          <span class="small muted">{p.id === 'google' ? 'Gmail and Google Workspace' : 'Outlook.com, Hotmail and Microsoft 365'}</span>
          {#if !p.configured}
            <span class="small">
              {#if session.user.isAdmin}<a href="/admin#mailbox-signin">Set up {p.name} sign-in</a> first (one-time, about 5 minutes).
              {:else}An admin needs to set up {p.name} sign-in first.{/if}
            </span>
          {/if}
        </div>
      {/each}
    </div>
    <div class="password-opts">
      <h3>Or use an app password</h3>
      <div class="presets">
        {#each Object.entries(presets) as [k, p]}<button class="chip" onclick={() => usePassword(k)}>{p.label}</button>{/each}
      </div>
    </div>
    <div><button class="btn quiet" onclick={() => (choosing = false)}>Cancel</button></div>
  </div>
{/if}

{#if editing}
  <form class="panel stack" onsubmit={save}>
    <h2>{editing.id ? `Edit ${editing.label || editing.imapUsername}` : `Add ${presets[preset]?.label ?? ''} mailbox`}</h2>
    {#if !editing.id && presets[preset]?.note}<p class="small muted">{presets[preset].note}</p>{/if}

    {#if isOAuth}
      <p class="small">Connected to <strong>{editing.imapUsername}</strong> with {providerLabel[editing.authType]}. Server settings come from the sign-in.</p>
      <div class="grid-2">
        <label class="field">Name<input type="text" bind:value={editing.label} /></label>
        <label class="field">Look back on first sync <span class="hint">Days of existing mail to scan.</span><input type="number" min="0" max="365" bind:value={editing.initialSyncDays} /></label>
        <label class="field">Spam folder <span class="hint">Empty = detect automatically.</span><input type="text" bind:value={editing.spamFolder} placeholder="Auto" /></label>
      </div>
    {:else}
      <div class="grid-2">
        <label class="field">Name <span class="hint">Just for you, e.g. "Deals inbox".</span><input type="text" bind:value={editing.label} /></label>
        <label class="field">Email / username<input type="text" bind:value={editing.imapUsername} required autocomplete="off" /></label>
        <label class="field">App password {#if editing.id}<span class="hint">Leave empty to keep the saved one.</span>{/if}<input type="password" bind:value={editing.imapPassword} required={!editing.id} autocomplete="new-password" /></label>
        <label class="field">Look back on first sync <span class="hint">Days of existing mail to scan.</span><input type="number" min="0" max="365" bind:value={editing.initialSyncDays} /></label>
      </div>

      <details open={preset === 'custom' || !!editing.id}>
        <summary>Server settings</summary>
        <div class="grid-2 inner">
          <label class="field">IMAP server<input type="text" bind:value={editing.imapHost} required /></label>
          <label class="field">IMAP port<input type="number" bind:value={editing.imapPort} required /></label>
          <label class="field">IMAP security
            <select bind:value={editing.imapSecurity}><option value="ssl">SSL/TLS</option><option value="starttls">STARTTLS</option><option value="none">None</option></select>
          </label>
          <label class="field">Inbox folder<input type="text" bind:value={editing.inboxFolder} /></label>
          <label class="field">Spam folder <span class="hint">Empty = detect automatically.</span><input type="text" bind:value={editing.spamFolder} placeholder="Auto" /></label>
        </div>
        <div class="grid-2 inner">
          <label class="field">SMTP server <span class="hint">Needed to send round-ups.</span><input type="text" bind:value={editing.smtpHost} /></label>
          <label class="field">SMTP port<input type="number" bind:value={editing.smtpPort} /></label>
          <label class="field">SMTP security
            <select bind:value={editing.smtpSecurity}><option value="ssl">SSL/TLS</option><option value="starttls">STARTTLS</option><option value="none">None</option></select>
          </label>
          <label class="field">SMTP username <span class="hint">Empty = same as IMAP.</span><input type="text" bind:value={editing.smtpUsername} /></label>
          <label class="field">SMTP password <span class="hint">Empty = same as IMAP.</span><input type="password" bind:value={editing.smtpPassword} autocomplete="new-password" /></label>
          <label class="field">Send round-ups from <span class="hint">Empty = the username.</span><input type="text" bind:value={editing.smtpFrom} /></label>
        </div>
      </details>
    {/if}

    <label class="check"><input type="checkbox" bind:checked={editing.enabled} /> Check this mailbox automatically</label>

    {#if testResult}
      <div class="test" role="status">
        <div class:ok={testResult.imapOk} class:bad={!testResult.imapOk}>
          {testResult.imapOk ? `IMAP connected. Found ${testResult.folders.length} folders${testResult.detectedSpamFolder ? `, spam folder “${testResult.detectedSpamFolder}”` : ', no spam folder detected'}.` : `IMAP failed: ${testResult.imapError}`}
        </div>
        {#if testResult.smtpOk !== null}
          <div class:ok={testResult.smtpOk} class:bad={!testResult.smtpOk}>{testResult.smtpOk ? 'SMTP connected.' : `SMTP failed: ${testResult.smtpError}`}</div>
        {/if}
      </div>
    {/if}

    <div class="row">
      <button class="btn primary" disabled={!!busy}>{editing.id ? 'Save mailbox' : 'Add mailbox'}</button>
      <button type="button" class="btn" onclick={test} disabled={!!busy}>{busy === 'test' ? 'Testing…' : 'Test connection'}</button>
      {#if isOAuth}<button type="button" class="btn" onclick={() => signIn(providerOf(editing), editing.id)}>Reconnect</button>{/if}
      <button type="button" class="btn quiet" onclick={() => (editing = null)}>Cancel</button>
    </div>
  </form>
{/if}

{#if loaded && accounts.length === 0 && !editing && !choosing}
  <div class="empty">
    <h3>No mailboxes yet</h3>
    <p>Create a fresh address just for sign-ups (a free Gmail or Outlook.com account works well), then connect it here. Use that address whenever a shop offers a discount for joining its list.</p>
    <button class="btn primary" onclick={() => (choosing = true)}>Add a mailbox</button>
  </div>
{:else if !editing && !choosing}
  <div class="stack">
    {#each accounts as a (a.id)}
      <div class="panel acct">
        <div>
          <h3>{a.label || a.imapUsername}</h3>
          <p class="small muted">
            {a.imapUsername}{#if a.authType !== 'password'}, {providerLabel[a.authType]}{:else} on {a.imapHost}{a.smtpHost ? '' : ', no SMTP (round-ups need it)'}{/if}
          </p>
          <p class="small">
            {#if !a.enabled}<span class="pill">Paused</span>{/if}
            {#if a.lastError}<span class="error-text">Last check failed: {a.lastError}</span>
            {:else if a.lastPolledAt}<span class="muted">Checked {relative(a.lastPolledAt)}</span>
            {:else}<span class="muted">Not checked yet</span>{/if}
          </p>
        </div>
        <div class="row">
          {#if a.authType !== 'password' && a.lastError}
            <button class="btn primary" onclick={() => signIn(providerOf(a), a.id)}>Reconnect</button>
          {/if}
          <button class="btn" onclick={() => poll(a)} disabled={busy === `poll-${a.id}`}>{busy === `poll-${a.id}` ? 'Checking…' : 'Check now'}</button>
          <button class="btn quiet" onclick={() => edit(a)}>Edit</button>
          <button class="btn quiet danger" onclick={() => remove(a)}>Remove</button>
        </div>
      </div>
    {/each}
  </div>
{/if}

<style>
  .signin { display: grid; grid-template-columns: repeat(auto-fit, minmax(16rem, 1fr)); gap: 1rem; }
  .option { display: grid; gap: 0.35rem; justify-items: start; padding: 1rem; border: 1.5px solid var(--line); border-radius: var(--r-md); }
  .btn.big { font-size: var(--t-md); padding: 0.65rem 1.1rem; }
  .password-opts { padding-top: 1rem; border-top: 1.5px solid var(--line); display: grid; gap: 0.6rem; }
  .password-opts h3 { font-size: var(--t-md); }
  .presets { display: flex; flex-wrap: wrap; gap: 0.4rem; }
  .chip { font: inherit; border: 1.5px solid var(--line); background: var(--surface); color: var(--ink); border-radius: 99px; padding: 0.3rem 0.85rem; font-size: var(--t-sm); font-weight: 600; cursor: pointer; }
  .chip:hover { border-color: var(--ink); }
  details summary { cursor: pointer; font-weight: 650; font-size: var(--t-sm); }
  .inner { margin-top: 0.9rem; }
  .test { display: grid; gap: 0.3rem; font-size: var(--t-sm); font-weight: 600; }
  .test .ok { color: var(--go); }
  .test .bad { color: var(--clearance); }
  .acct { display: flex; justify-content: space-between; gap: 1rem; flex-wrap: wrap; align-items: center; }
  .acct p { margin-top: 0.2rem; }
</style>
