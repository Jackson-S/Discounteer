<script>
  import { onMount } from 'svelte';
  import { page } from '$app/state';
  import { api, qs } from '$lib/api.js';
  import { toast } from '$lib/session.svelte.js';
  import { kindLabels, plural, relative } from '$lib/format.js';
  import Coupon from '$lib/Coupon.svelte';

  let stats = $state(null);
  let deals = $state([]);
  let total = $state(0);
  let loading = $state(true);
  let filters = $state({ exclusive: 'true', status: 'active', kind: '', q: '', expired: '', expiring: page.url.searchParams.get('expiring') ? '48' : '' });
  const PAGE = 60;

  async function load(append = false) {
    loading = true;
    try {
      const res = await api.get('/deals' + qs({ ...filters, limit: PAGE, offset: append ? deals.length : 0 }));
      deals = append ? [...deals, ...res.items] : res.items;
      total = res.total;
    } catch (e) {
      toast(e.message, 'error');
    } finally {
      loading = false;
    }
  }

  async function loadStats() {
    try { stats = await api.get('/stats'); } catch { /* shown elsewhere */ }
  }

  onMount(() => { load(); loadStats(); });

  let searchTimer;
  function onSearch() {
    clearTimeout(searchTimer);
    searchTimer = setTimeout(() => load(), 250);
  }

  async function setStatus(deal, status) {
    try {
      await api.patch(`/deals/${deal.id}`, { status });
      deals = deals.filter((d) => d.id !== deal.id || filters.status === 'all');
      if (filters.status === 'all') deal.status = status;
      total = Math.max(0, total - (filters.status === 'all' ? 0 : 1));
      toast(status === 'used' ? 'Marked as used' : status === 'dismissed' ? 'Deal dismissed' : 'Deal restored');
      loadStats();
    } catch (e) {
      toast(e.message, 'error');
    }
  }
</script>

<div class="page-head">
  <div>
    <h1>Deals</h1>
    {#if stats}
      <p class="tally">
        <strong>{plural(stats.exclusiveDeals, 'subscriber exclusive')}</strong> of {stats.activeDeals} live deals
        {#if stats.expiringSoon > 0}
          <button class="soon" aria-pressed={!!filters.expiring} onclick={() => { filters.expiring = filters.expiring ? '' : '48'; filters.exclusive = 'all'; load(); }}>
            {stats.expiringSoon} ending within 48 hours{filters.expiring ? ' (showing)' : ''}
          </button>
        {/if}
        {#if stats.lastPolledAt}<span class="muted">Inbox checked {relative(stats.lastPolledAt)}</span>{/if}
      </p>
    {/if}
  </div>
</div>

{#if stats?.accountErrors?.length}
  <div class="alert" role="alert">
    <strong>A mailbox can't be reached.</strong>
    {#each stats.accountErrors as err}<div class="small">{err}</div>{/each}
    <a href="/mailboxes" class="btn small">Check mailboxes</a>
  </div>
{/if}

<div class="filters">
  <div class="seg" role="group" aria-label="Which deals">
    <button class:on={filters.exclusive === 'true'} onclick={() => { filters.exclusive = 'true'; load(); }}>Exclusive</button>
    <button class:on={filters.exclusive === 'all'} onclick={() => { filters.exclusive = 'all'; load(); }}>Everything</button>
    <button class:on={filters.exclusive === 'false'} onclick={() => { filters.exclusive = 'false'; load(); }}>Public only</button>
  </div>
  <input type="search" placeholder="Search brand, code or offer" bind:value={filters.q} oninput={onSearch} aria-label="Search deals" />
  <select bind:value={filters.kind} onchange={() => load()} aria-label="Deal type">
    <option value="">All types</option>
    {#each Object.entries(kindLabels) as [k, v]}<option value={k}>{v}</option>{/each}
  </select>
  <select bind:value={filters.status} onchange={() => load()} aria-label="Status">
    <option value="active">Live</option>
    <option value="used">Used</option>
    <option value="dismissed">Dismissed</option>
    <option value="all">Any status</option>
  </select>
  <label class="check small"><input type="checkbox" checked={filters.expired === 'include'} onchange={(e) => { filters.expired = e.currentTarget.checked ? 'include' : ''; load(); }} /> Show expired</label>
</div>

{#if loading && deals.length === 0}
  <div class="grid">{#each Array(6) as _}<div class="ghost"></div>{/each}</div>
{:else if deals.length === 0}
  <div class="empty">
    {#if stats && stats.accounts === 0}
      <h3>Connect your newsletter mailbox</h3>
      <p>Discounteer reads the mailbox you use for sign-ups and pulls out the codes and offers sent only to subscribers.</p>
      <a class="btn primary" href="/mailboxes">Add a mailbox</a>
    {:else if filters.q || filters.kind || filters.status !== 'active'}
      <h3>No deals match these filters</h3>
      <p>Try a different search or clear the filters.</p>
    {:else if filters.exclusive === 'true'}
      <h3>No exclusive deals right now</h3>
      <p>Sign up to more newsletters with your Discounteer address. Welcome offers usually arrive within minutes.</p>
      <button class="btn" onclick={() => { filters.exclusive = 'all'; load(); }}>Show public deals too</button>
    {:else}
      <h3>Nothing yet</h3>
      <p>New deals appear here after the next inbox check.</p>
    {/if}
  </div>
{:else}
  <div class="grid">
    {#each deals as deal (deal.id)}
      <Coupon {deal} onstatus={setStatus} />
    {/each}
  </div>
  {#if deals.length < total}
    <div class="more"><button class="btn" onclick={() => load(true)} disabled={loading}>Show more ({total - deals.length} left)</button></div>
  {/if}
{/if}

<style>
  .tally { display: flex; flex-wrap: wrap; gap: 0.35rem 1rem; color: var(--ink-2); }
  .tally .soon { color: var(--clearance); font-weight: 700; font: inherit; font-weight: 700; background: none; border: none; padding: 0; cursor: pointer; text-decoration: underline; text-underline-offset: 3px; }
  .alert { border: 2px solid var(--clearance); border-radius: var(--r-md); padding: 0.9rem 1rem; margin-bottom: 1.25rem; display: grid; gap: 0.35rem; justify-items: start; background: var(--surface); }
  .filters { display: flex; flex-wrap: wrap; gap: 0.6rem; align-items: center; margin-bottom: 1.25rem; }
  .filters input[type='search'] { flex: 1 1 14rem; width: auto; }
  .filters select { width: auto; }
  .seg { display: inline-flex; border: 1.5px solid var(--ink); border-radius: var(--r-sm); overflow: hidden; }
  .seg button { font: inherit; font-size: var(--t-sm); font-weight: 650; padding: 0.45rem 0.8rem; border: none; background: var(--surface); color: var(--ink); cursor: pointer; }
  .seg button + button { border-left: 1.5px solid var(--ink); }
  .seg button.on { background: var(--ink); color: var(--surface); }
  .grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(min(100%, 25rem), 1fr)); gap: 1rem; }
  .ghost { height: 11rem; border-radius: 12px; border: 2px dashed var(--line); }
  .more { margin-top: 1.5rem; }
</style>
