<script>
  import { onMount } from 'svelte';
  import { api } from '$lib/api.js';
  import { toast } from '$lib/session.svelte.js';
  import { relative } from '$lib/format.js';

  let senders = $state([]);
  let loaded = $state(false);
  let q = $state('');
  const shown = $derived(senders.filter((s) => !q || (s.displayName + ' ' + s.address).toLowerCase().includes(q.toLowerCase())));

  onMount(async () => {
    try { senders = await api.get('/senders'); } catch (e) { toast(e.message, 'error'); }
    loaded = true;
  });

  async function patch(s, change) {
    const before = { ...s };
    Object.assign(s, change);
    try {
      await api.patch(`/senders/${s.id}`, change);
    } catch (e) {
      Object.assign(s, before);
      toast(e.message, 'error');
    }
  }
</script>

<div class="page-head">
  <div>
    <h1>Senders</h1>
    <p>Choose who gets engagement (opens and clicks that keep you on their good list) and mute senders whose deals you don't want to see.</p>
  </div>
  <input type="search" placeholder="Filter senders" bind:value={q} aria-label="Filter senders" class="filter" />
</div>

{#if loaded && senders.length === 0}
  <div class="empty"><h3>No senders yet</h3><p>Senders appear after the first emails arrive.</p></div>
{:else}
  <div class="panel flush">
    <table class="data">
      <thead>
        <tr><th>Sender</th><th>Emails</th><th>Live deals</th><th>Opens / clicks</th><th>Last email</th><th>Engagement</th><th>Muted</th></tr>
      </thead>
      <tbody>
        {#each shown as s (s.id)}
          <tr class:muted-row={s.muted}>
            <td>
              <a href={`/emails?sender=${s.id}`} class="name">{s.displayName || s.address}</a>
              <div class="small muted">{s.address}</div>
            </td>
            <td>{s.emailCount}</td>
            <td>{s.activeDeals}<span class="muted"> / {s.dealCount}</span></td>
            <td>{s.opens} / {s.clicks}</td>
            <td class="small muted nowrap">{relative(s.lastSeenAt)}</td>
            <td>
              <label class="switch" title="Engage with this sender's emails">
                <input type="checkbox" checked={s.engagementEnabled} onchange={(e) => patch(s, { engagementEnabled: e.currentTarget.checked })} aria-label={`Engagement for ${s.displayName || s.address}`} />
                <span></span>
              </label>
            </td>
            <td>
              <label class="switch" title="Hide this sender's deals">
                <input type="checkbox" checked={s.muted} onchange={(e) => patch(s, { muted: e.currentTarget.checked })} aria-label={`Mute ${s.displayName || s.address}`} />
                <span></span>
              </label>
            </td>
          </tr>
        {/each}
      </tbody>
    </table>
  </div>
{/if}

<style>
  .filter { width: 16rem; }
  .flush { padding: 0; overflow-x: auto; }
  .name { font-weight: 650; text-decoration: none; }
  .name:hover { text-decoration: underline; }
  .nowrap { white-space: nowrap; }
  .muted-row td:first-child { opacity: 0.55; }
</style>
