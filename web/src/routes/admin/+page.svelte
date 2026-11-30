<script>
  import { onMount } from 'svelte';
  import { api } from '$lib/api.js';
  import { session, toast } from '$lib/session.svelte.js';
  import { dateTime, relative } from '$lib/format.js';

  let users = $state([]);
  let settings = $state(null);
  let apiKey = $state('');
  let oauthSecrets = $state({});
  let jevKey = $state('');
  let jevTest = $state(null);
  let ozbFeeds = $state('');
  let llmTest = $state(null);
  let newUser = $state({ email: '', password: '', displayName: '', isAdmin: false });
  let timer;

  async function load() {
    const [u, s] = await Promise.all([api.get('/admin/users'), api.get('/admin/settings')]);
    users = u;
    settings = s;
    ozbFeeds = s.ozbargain.feeds.join('\n');
  }
  onMount(() => {
    load().catch((e) => toast(e.message, 'error'));
    // Keep the LLM status fresh while the page is open.
    timer = setInterval(async () => { try { const s = await api.get('/admin/settings'); if (settings) { settings.llmStatus = s.llmStatus; settings.jevStatus = s.jevStatus; } } catch {} }, 15000);
    return () => clearInterval(timer);
  });

  async function saveSettings(e) {
    e.preventDefault();
    try {
      const saved = await api.put('/admin/settings', {
        registrationOpen: settings.registrationOpen,
        llm: { ...settings.llm, apiKey: apiKey === '' ? null : apiKey, backfillDays: +settings.llm.backfillDays, timeoutSeconds: +settings.llm.timeoutSeconds, maxChars: +settings.llm.maxChars },
        ozbargain: { feeds: ozbFeeds.split('\n').map((f) => f.trim()).filter(Boolean), intervalMinutes: +settings.ozbargain.intervalMinutes, alwaysCollect: settings.ozbargain.alwaysCollect, retentionDays: +settings.ozbargain.retentionDays },
        jev: { ...settings.jev, apiKey: jevKey === '' ? null : jevKey, backfillDays: +settings.jev.backfillDays, threshold: +settings.jev.threshold },
        oauth: settings.oauth.map((o) => ({ provider: o.provider, clientId: o.clientId, clientSecret: oauthSecrets[o.provider] ? oauthSecrets[o.provider] : null, tenant: o.tenant }))
      });
      settings = saved;
      ozbFeeds = saved.ozbargain.feeds.join('\n');
      apiKey = '';
      oauthSecrets = {};
      jevKey = '';
      toast('Settings saved');
    } catch (err) {
      toast(err.message, 'error');
    }
  }

  async function copy(text) {
    try { await navigator.clipboard.writeText(text); toast('Copied'); } catch { /* needs https */ }
  }

  const httpsWarning = $derived(settings?.oauth?.[0]?.redirectUri?.startsWith('http://'));

  async function testJev() {
    jevTest = null;
    try { jevTest = await api.post('/admin/jev/test', { ...settings.jev, apiKey: jevKey || null }); } catch (e) { jevTest = { ok: false, error: e.message }; }
  }

  async function testLlm() {
    llmTest = null;
    try { llmTest = await api.post('/admin/llm/test', { ...settings.llm, apiKey: apiKey || null }); } catch (e) { llmTest = { ok: false, error: e.message }; }
  }

  async function addUser(e) {
    e.preventDefault();
    try {
      await api.post('/admin/users', newUser);
      newUser = { email: '', password: '', displayName: '', isAdmin: false };
      toast('User added');
      load();
    } catch (err) {
      toast(err.message, 'error');
    }
  }

  async function toggleAdmin(u) {
    try { await api.patch(`/admin/users/${u.id}`, { isAdmin: !u.isAdmin }); load(); } catch (e) { toast(e.message, 'error'); }
  }
  async function removeUser(u) {
    if (!confirm(`Delete ${u.email} and all their mailboxes, emails and deals?`)) return;
    try { await api.del(`/admin/users/${u.id}`); load(); } catch (e) { toast(e.message, 'error'); }
  }
</script>

<div class="page-head">
  <div>
    <h1>Admin</h1>
    <p>Settings shared by everyone on this Discounteer server.</p>
  </div>
</div>

{#if settings}
  <form class="panel stack" onsubmit={saveSettings}>
    <h2>Language model</h2>
    <p class="lead">Optional. A local model served through an OpenAI-compatible API (Ollama, LM Studio, llama.cpp, vLLM) double-checks each email: it judges whether an offer is really subscriber-only and tidies up titles and dates. It doesn't need to be running all the time. Whenever it's reachable, Discounteer works through every email it hasn't checked yet, newest first.</p>

    {#if settings.llmStatus}
      {@const st = settings.llmStatus}
      <div class="status" class:up={st.available} class:down={st.enabled && !st.available}>
        <strong>{!st.enabled ? 'Off' : st.available ? 'Reachable' : 'Not reachable right now'}</strong>
        <span>{st.pending} email{st.pending === 1 ? '' : 's'} waiting</span>
        <span>{st.processedTotal} checked since start</span>
        {#if st.lastCheckAt}<span class="muted">Last tried {relative(st.lastCheckAt)}</span>{/if}
        {#if st.lastError && !st.available}<span class="error-text">{st.lastError}</span>{/if}
      </div>
    {/if}

    <label class="check"><input type="checkbox" bind:checked={settings.llm.enabled} /> Use a language model</label>
    <div class="grid-2">
      <label class="field">API base URL <span class="hint">e.g. http://host.docker.internal:11434/v1 for Ollama on the Docker host.</span><input type="url" bind:value={settings.llm.baseUrl} placeholder="http://host.docker.internal:11434/v1" /></label>
      <label class="field">Model <span class="hint">e.g. qwen3:8b or llama3.1:8b.</span><input type="text" bind:value={settings.llm.model} /></label>
      <label class="field">API key <span class="hint">{settings.llm.apiKeySet ? 'A key is saved. Type to replace it.' : 'Optional for local servers.'}</span><input type="password" bind:value={apiKey} autocomplete="off" /></label>
      <label class="field">Backfill window <span class="hint">Only check emails newer than this many days.</span><input type="number" min="1" max="365" bind:value={settings.llm.backfillDays} /></label>
      <label class="field">Timeout per email (seconds)<input type="number" min="10" max="900" bind:value={settings.llm.timeoutSeconds} /></label>
      <label class="field">Max characters sent per email<input type="number" min="1000" max="60000" step="500" bind:value={settings.llm.maxChars} /></label>
    </div>
    {#if llmTest}
      <p class="small" class:error-text={!llmTest.ok}>{llmTest.ok ? `Connected. Models: ${llmTest.models.join(', ') || 'none listed'}` : `Couldn't connect: ${llmTest.error}`}</p>
    {/if}

    <h2 class="gap">jev decision model</h2>
    <p class="lead">Optional. <a href="https://github.com/feder-cr/jev" target="_blank" rel="noopener noreferrer">jev</a> is a small CPU-only model that answers yes/no questions with a probability in well under a second. Discounteer asks it, for each deal, whether the offer is really subscriber-only and whether it's actually redeemable. Its answer becomes the exclusivity score, and doubtful offers lose confidence so they drop out of round-ups. It works alongside the language model above and re-checks deals the model rewrites.</p>
    {#if settings.jevStatus}
      {@const js = settings.jevStatus}
      <div class="status" class:up={js.available} class:down={js.enabled && !js.available}>
        <strong>{!js.enabled ? 'Off' : js.available ? 'Reachable' : 'Not reachable right now'}</strong>
        <span>{js.pending} deal{js.pending === 1 ? '' : 's'} waiting</span>
        <span>{js.checkedTotal} checked since start</span>
        {#if js.lastCheckAt}<span class="muted">Last tried {relative(js.lastCheckAt)}</span>{/if}
        {#if js.lastError && !js.available}<span class="error-text">{js.lastError}</span>{/if}
      </div>
    {/if}
    <label class="check"><input type="checkbox" bind:checked={settings.jev.enabled} /> Use jev</label>
    <div class="grid-2">
      <label class="field">jev URL <span class="hint">Run it with <code>./jev serve --host 0.0.0.0</code>. Default port 8017.</span><input type="url" bind:value={settings.jev.baseUrl} placeholder="http://host.docker.internal:8017" /></label>
      <label class="field">Model name <span class="hint">Sent as "model"; jev-latest unless you've named it otherwise.</span><input type="text" bind:value={settings.jev.model} /></label>
      <label class="field">API key <span class="hint">{settings.jev.apiKeySet ? 'A key is saved. Type to replace it.' : 'Only if jev runs with JEV_API_KEY.'}</span><input type="password" bind:value={jevKey} autocomplete="off" /></label>
      <label class="field">Exclusive when at least {Math.round(settings.jev.threshold * 100)}% likely
        <input type="range" min="0.2" max="0.9" step="0.05" bind:value={settings.jev.threshold} />
      </label>
      <label class="field">Backfill window <span class="hint">Re-check deals from this many days back.</span><input type="number" min="1" max="365" bind:value={settings.jev.backfillDays} /></label>
    </div>
    <div class="row">
      <button type="button" class="btn" onclick={testJev} disabled={!settings.jev.baseUrl}>Test jev connection</button>
      {#if jevTest}
        <span class="small" class:error-text={!jevTest.ok}>{jevTest.ok ? `Connected. Sample welcome-code email judged ${Math.round(jevTest.sample * 100)}% subscriber-only.` : `Couldn't use jev: ${jevTest.error}`}</span>
      {/if}
    </div>

    <h2 class="gap">OzBargain feed</h2>
    <p class="lead">Used by everyone's OzBargain watches. Discounteer only fetches while at least one watch is active, sends an honest user agent, and skips unchanged feeds.</p>
    <div class="grid-2">
      <label class="field">Feed URLs <span class="hint">One per line; OzBargain HTTPS feeds only. The main deals feed covers everything new.</span>
        <textarea rows="3" bind:value={ozbFeeds}></textarea>
      </label>
      <label class="field">Check every (minutes) <span class="hint">5 to 240. Please keep it modest; it's a community site.</span>
        <input type="number" min="5" max="240" bind:value={settings.ozbargain.intervalMinutes} />
      </label>
      <label class="field">Keep deals for (days) <span class="hint">7 to 365. Older deals and their matches are removed.</span>
        <input type="number" min="7" max="365" bind:value={settings.ozbargain.retentionDays} />
      </label>
    </div>
    <label class="check"><input type="checkbox" bind:checked={settings.ozbargain.alwaysCollect} /><span>Keep collecting when nobody has a watch<span class="hint">Builds up history so a new watch immediately finds matching deals from the past, at the cost of fetching the feed all the time.</span></span></label>

    <h2 class="gap" id="mailbox-signin">Mailbox sign-in</h2>
    <p class="lead">Gmail and Outlook.com mailboxes connect with "Sign in with Google/Microsoft" instead of a password. That needs a one-time OAuth app of your own with each provider. Discounteer doesn't have to be reachable from the internet: the sign-in redirect happens in your browser, so a private HTTPS address works.</p>
    {#if httpsWarning}
      <p class="error-text">Your public URL starts with http://. Google and Microsoft require an HTTPS redirect address on a real domain. Set PUBLIC_URL to your HTTPS address (e.g. behind Caddy) and restart.</p>
    {/if}
    {#each settings.oauth as o (o.provider)}
      <div class="oauth">
        <h3>{o.name} {#if o.clientId && o.secretSet}<span class="pill go">Set up</span>{:else}<span class="pill">Not set up</span>{/if}</h3>
        <div class="redirect">
          <span class="small">Redirect URI</span>
          <code>{o.redirectUri}</code>
          <button type="button" class="btn small" onclick={() => copy(o.redirectUri)}>Copy</button>
        </div>
        <details>
          <summary>How to create the {o.name} OAuth app</summary>
          {#if o.provider === 'google'}
            <ol class="steps small">
              <li>In <a href="https://console.cloud.google.com/" target="_blank" rel="noopener noreferrer">Google Cloud Console</a>, create a project (e.g. "Discounteer").</li>
              <li>Under <em>APIs &amp; Services → Library</em>, enable the <strong>Gmail API</strong>.</li>
              <li>Under <em>Google Auth Platform</em>, configure the consent screen: audience <strong>External</strong>, any app name, your email as contact.</li>
              <li>Under <em>Data access</em>, add the scope <code>https://mail.google.com/</code>.</li>
              <li>Under <em>Audience</em>, click <strong>Publish app</strong>. While it's in "Testing", Google expires sign-ins after 7 days. Unverified is fine for personal use; when you sign in, Google warns the app is unverified, so choose <em>Advanced → Go to Discounteer</em>.</li>
              <li>Under <em>Clients</em>, create a client of type <strong>Web application</strong> and add the redirect URI above as an authorised redirect URI.</li>
              <li>Copy the <strong>Client ID</strong> and <strong>Client secret</strong> shown when the client is created (the secret is also under the client's details) and paste them below, then save.</li>
            </ol>
          {:else}
            <ol class="steps small">
              <li>In the <a href="https://entra.microsoft.com/" target="_blank" rel="noopener noreferrer">Microsoft Entra admin center</a>, go to <em>App registrations → New registration</em>.</li>
              <li>For supported account types, choose one that includes <strong>personal Microsoft accounts</strong> (needed for Outlook.com and Hotmail), e.g. "Accounts in any organizational directory and personal Microsoft accounts".</li>
              <li>Add a <strong>Web</strong> redirect URI with the value above.</li>
              <li>Under <em>Certificates &amp; secrets → Client secrets → New client secret</em>, create a secret and immediately copy its <strong>Value</strong> (not the Secret ID). Entra only shows the full value right after you create it; if it's already masked, create a new one. Note the expiry date: Microsoft sign-in stops working when the secret expires, until you add a new one here.</li>
              <li>Under <em>API permissions → Add a permission</em>, choose <strong>Microsoft Graph</strong> → <strong>Delegated permissions</strong>, then search for and tick <code>IMAP.AccessAsUser.All</code>, <code>SMTP.Send</code>, <code>offline_access</code>, <code>openid</code> and <code>email</code>. (Graph's IMAP and SMTP permissions are what grant Outlook mail access; there's no separate Exchange API to pick.)</li>
              <li>On the app's <em>Overview</em> page, copy the <strong>Application (client) ID</strong> (not the Object ID or Directory ID). Paste it and the secret value below and save.</li>
            </ol>
          {/if}
        </details>
        <div class="grid-2">
          <label class="field">Client ID<input type="text" bind:value={o.clientId} autocomplete="off" /></label>
          <label class="field">Client secret <span class="hint">{o.secretSet ? 'Saved. Type to replace it.' : ''}</span><input type="password" bind:value={oauthSecrets[o.provider]} autocomplete="off" /></label>
          {#if o.provider === 'microsoft'}
            <label class="field">Accounts allowed
              <span class="hint">Must match "Supported account types" on the app registration's Authentication page.</span>
              <select bind:value={o.tenant}>
                <option value="common">Work, school and personal accounts</option>
                <option value="consumers">Personal Microsoft accounts only</option>
                <option value="organizations">Work or school accounts only</option>
              </select>
            </label>
          {/if}
        </div>
      </div>
    {/each}

    <h2 class="gap">Sign-ups</h2>
    <label class="check"><input type="checkbox" bind:checked={settings.registrationOpen} /><span>Let anyone with the link create an account<span class="hint">When off, only admins can add people.</span></span></label>

    <div class="row">
      <button class="btn primary">Save settings</button>
      <button type="button" class="btn" onclick={testLlm} disabled={!settings.llm.baseUrl}>Test model connection</button>
    </div>
  </form>
{/if}

<div class="panel">
  <h2>People</h2>
  <table class="data">
    <thead><tr><th>Email</th><th>Name</th><th>Joined</th><th>Role</th><th></th></tr></thead>
    <tbody>
      {#each users as u (u.id)}
        <tr>
          <td>{u.email}</td><td>{u.displayName}</td><td class="small muted">{dateTime(u.createdAt)}</td>
          <td>{#if u.isAdmin}<span class="pill tag">Admin</span>{:else}<span class="pill">Member</span>{/if}</td>
          <td class="row end">
            <button class="btn quiet small" onclick={() => toggleAdmin(u)}>{u.isAdmin ? 'Remove admin' : 'Make admin'}</button>
            {#if u.id !== session.user.id}<button class="btn quiet small danger" onclick={() => removeUser(u)}>Delete</button>{/if}
          </td>
        </tr>
      {/each}
    </tbody>
  </table>

  <form class="stack add" onsubmit={addUser}>
    <h3>Add a person</h3>
    <div class="grid-2">
      <label class="field">Email<input type="email" bind:value={newUser.email} required /></label>
      <label class="field">Name<input type="text" bind:value={newUser.displayName} /></label>
      <label class="field">Temporary password<input type="password" bind:value={newUser.password} required minlength="10" autocomplete="new-password" /></label>
    </div>
    <label class="check"><input type="checkbox" bind:checked={newUser.isAdmin} /> Admin</label>
    <div><button class="btn">Add person</button></div>
  </form>
</div>

<style>
  input[type='range'] { accent-color: var(--go); }
  .status { display: flex; flex-wrap: wrap; gap: 0.4rem 1.2rem; align-items: baseline; padding: 0.75rem 0.9rem; border-radius: var(--r-sm); background: var(--surface-2); font-size: var(--t-sm); border-left: 4px solid var(--line); }
  .status.up { border-left-color: var(--go); }
  .status.down { border-left-color: var(--clearance); }
  .gap { margin-top: 0.75rem; }
  .oauth { display: grid; gap: 0.6rem; padding: 1rem; border: 1.5px solid var(--line); border-radius: var(--r-md); }
  .oauth h3 { font-size: var(--t-md); display: flex; gap: 0.5rem; align-items: center; }
  .redirect { display: flex; gap: 0.6rem; align-items: center; flex-wrap: wrap; }
  .redirect code { background: var(--surface-2); padding: 0.25rem 0.5rem; border-radius: var(--r-sm); font-size: var(--t-sm); overflow-wrap: anywhere; }
  .steps { margin: 0.5rem 0 0; padding-left: 1.2rem; display: grid; gap: 0.35rem; max-width: 75ch; }
  details summary { cursor: pointer; font-weight: 650; font-size: var(--t-sm); }
  .end { justify-content: flex-end; }
  .add { margin-top: 1.5rem; padding-top: 1.25rem; border-top: 1.5px solid var(--line); }
  .add h3 { font-size: var(--t-md); }
</style>
