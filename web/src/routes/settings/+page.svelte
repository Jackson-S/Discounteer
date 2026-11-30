<script>
  import { api } from '$lib/api.js';
  import { session, toast } from '$lib/session.svelte.js';
  import { pwa, promptInstall } from '$lib/pwa.svelte.js';

  const zones = typeof Intl.supportedValuesOf === 'function' ? Intl.supportedValuesOf('timeZone') : [session.user.timezone];
  let p = $state({ ...session.user, applyEngagementToAllSenders: false });
  let pw = $state({ current: '', new: '' });

  async function save(e) {
    e.preventDefault();
    try {
      const u = await api.put('/me', {
        displayName: p.displayName, timezone: p.timezone, engagementEnabled: p.engagementEnabled, clickProbability: +p.clickProbability,
        autoConfirm: p.autoConfirm, rescueSpam: p.rescueSpam, retentionDays: +p.retentionDays, applyEngagementToAllSenders: p.applyEngagementToAllSenders
      });
      session.user = u;
      p.applyEngagementToAllSenders = false;
      toast('Settings saved');
    } catch (err) {
      toast(err.message, 'error');
    }
  }

  async function changePassword(e) {
    e.preventDefault();
    try {
      await api.put('/me/password', pw);
      pw = { current: '', new: '' };
      toast('Password changed');
    } catch (err) {
      toast(err.message, 'error');
    }
  }
</script>

<div class="page-head">
  <div>
    <h1>Settings</h1>
    <p>How Discounteer behaves for your account.</p>
  </div>
</div>

<form class="panel stack" onsubmit={save}>
  <h2>Profile</h2>
  <div class="grid-2">
    <label class="field">Name<input type="text" bind:value={p.displayName} /></label>
    <label class="field">Time zone <span class="hint">Used to read dates in emails and to schedule round-ups.</span>
      <select bind:value={p.timezone}>{#each zones as z}<option value={z}>{z}</option>{/each}</select>
    </label>
  </div>

  <h2 class="gap">Engagement</h2>
  <p class="lead">Senders stop mailing, or start filtering, addresses that never open anything. Discounteer opens marketing emails a little while after they arrive and sometimes clicks a product link. It never clicks unsubscribe, preference or account links, and it follows each redirect only after checking where it leads.</p>
  <label class="check"><input type="checkbox" bind:checked={p.engagementEnabled} /><span>Engage with new senders by default<span class="hint">You can switch individual senders on or off on the Senders page.</span></span></label>
  <label class="check"><input type="checkbox" bind:checked={p.applyEngagementToAllSenders} /><span>Also apply this to all existing senders</span></label>
  <label class="field">Click on a link in {Math.round(p.clickProbability * 100)}% of emails
    <input type="range" min="0" max="1" step="0.05" bind:value={p.clickProbability} />
  </label>
  <label class="check"><input type="checkbox" bind:checked={p.autoConfirm} /><span>Confirm double opt-in subscriptions<span class="hint">Clicks the confirm link in "please confirm your subscription" emails.</span></span></label>
  <label class="check"><input type="checkbox" bind:checked={p.rescueSpam} /><span>Move wanted mail out of spam<span class="hint">Newsletters from senders with engagement on are moved back to the inbox, which teaches the provider they're wanted.</span></span></label>

  <h2 class="gap">Storage</h2>
  <label class="field">Keep email bodies for
    <select bind:value={p.retentionDays}>
      {#each [[30, '30 days'], [90, '90 days'], [180, '6 months'], [365, '1 year'], [0, 'Forever']] as [v, l]}<option value={v}>{l}</option>{/each}
    </select>
    <span class="hint">Older bodies are deleted to keep the database small. Deals and email subjects are kept.</span>
  </label>

  <div><button class="btn primary">Save settings</button></div>
</form>

<section class="panel stack">
  <h2>Discounteer on your phone</h2>
  {#if pwa.installed}
    <p class="small">You're using the installed app. Your latest deals are saved on this device, so codes still show in a shop with no signal.</p>
  {:else if pwa.canPrompt}
    <p class="lead">Install Discounteer as an app: it gets its own icon, opens full-screen, and keeps your latest deals available offline.</p>
    <div><button class="btn primary" onclick={promptInstall}>Install app</button></div>
  {:else if pwa.ios}
    <p class="lead">To install on iPhone or iPad, open Discounteer in Safari, tap <strong>Share</strong>, then <strong>Add to Home Screen</strong>. It opens full-screen and keeps your latest deals available offline.</p>
  {:else}
    <p class="lead">Open Discounteer on your phone's browser and use <strong>Install app</strong> or <strong>Add to Home Screen</strong> from the browser menu. Installing needs the HTTPS address (e.g. through Caddy).</p>
  {/if}
</section>

<form class="panel stack" onsubmit={changePassword}>
  <h2>Password</h2>
  <div class="grid-2">
    <label class="field">Current password<input type="password" bind:value={pw.current} required autocomplete="current-password" /></label>
    <label class="field">New password<input type="password" bind:value={pw.new} required minlength="10" autocomplete="new-password" /></label>
  </div>
  <div><button class="btn">Change password</button></div>
</form>

<style>
  .panel { max-width: 48rem; }
  .gap { margin-top: 0.75rem; }
  input[type='range'] { accent-color: var(--go); }
</style>
