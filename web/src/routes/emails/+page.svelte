<script>
  import { onMount } from 'svelte';
  import { page } from '$app/state';
  import { api, qs } from '$lib/api.js';
  import { toast } from '$lib/session.svelte.js';
  import { dateTime } from '$lib/format.js';

  let items = $state([]);
  let total = $state(0);
  let q = $state('');
  let dealsOnly = $state(false);
  let loading = $state(true);
  const sender = page.url.searchParams.get('sender');

  async function load(append = false) {
    loading = true;
    try {
      const r = await api.get('/emails' + qs({ q, sender, deals: dealsOnly ? 'only' : '', limit: 50, offset: append ? items.length : 0 }));
      items = append ? [...items, ...r.items] : r.items;
      total = r.total;
    } catch (e) {
      toast(e.message, 'error');
    } finally {
      loading = false;
    }
  }
  onMount(() => load());
  let t;
  const search = () => { clearTimeout(t); t = setTimeout(() => load(), 250); };
</script>

<div class="page-head">
  <div>
    <h1>Emails</h1>
    <p>Everything that arrived in your newsletter mailboxes, with what Discounteer found and did.</p>
  </div>
</div>

<div class="row filters">
  <input type="search" placeholder="Search subject or sender" bind:value={q} oninput={search} aria-label="Search emails" />
  <label class="check small"><input type="checkbox" bind:checked={dealsOnly} onchange={() => load()} /> Only emails with deals</label>
  {#if sender}<a class="btn small" href="/emails">Clear sender filter</a>{/if}
</div>

{#if !loading && items.length === 0}
  <div class="empty"><h3>No emails yet</h3><p>Once a mailbox is connected, new mail shows up here after each check.</p></div>
{:else}
  <div class="panel flush">
    <table class="data">
      <thead><tr><th>Received</th><th>From</th><th>Subject</th><th>Deals</th><th>Engagement</th></tr></thead>
      <tbody>
        {#each items as e (e.id)}
          <tr>
            <td class="nowrap muted">{dateTime(e.receivedAt)}</td>
            <td class="from">{e.senderName}</td>
            <td><a href={`/emails/${e.id}`} class="subject">{e.subject || '(no subject)'}</a>
              {#if e.rescuedFromSpam}<span class="pill go">Rescued from spam</span>{:else if e.inSpam}<span class="pill red">In spam</span>{/if}
              {#if e.isConfirmation}<span class="pill">Confirmation</span>{/if}
            </td>
            <td>
              {#if e.exclusiveCount > 0}<span class="pill tag">{e.exclusiveCount} exclusive</span>{/if}
              {#if e.dealCount - e.exclusiveCount > 0}<span class="pill">{e.dealCount - e.exclusiveCount} public</span>{/if}
              {#if e.dealCount === 0}<span class="muted">None</span>{/if}
            </td>
            <td class="nowrap small">
              {e.opened ? 'Opened' : 'Not opened'}{e.clicks ? `, ${e.clicks} click${e.clicks > 1 ? 's' : ''}` : ''}{e.isRead ? ', read' : ''}
            </td>
          </tr>
        {/each}
      </tbody>
    </table>
  </div>
  {#if items.length < total}<div class="more"><button class="btn" onclick={() => load(true)} disabled={loading}>Show more</button></div>{/if}
{/if}

<style>
  .filters { margin-bottom: 1rem; }
  .filters input { flex: 1 1 16rem; width: auto; }
  .flush { padding: 0; overflow-x: auto; }
  .nowrap { white-space: nowrap; }
  .from { font-weight: 600; max-width: 14rem; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .subject { font-weight: 550; text-decoration: none; margin-right: 0.4rem; }
  .subject:hover { text-decoration: underline; }
  td .pill { margin-right: 0.25rem; }
  .more { margin-top: 1rem; }
</style>
