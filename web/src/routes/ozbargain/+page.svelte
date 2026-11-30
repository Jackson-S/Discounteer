<script>
  import { onMount } from 'svelte';
  import { api, qs } from '$lib/api.js';
  import { toast } from '$lib/session.svelte.js';
  import { expiry, relative } from '$lib/format.js';

  let watches = $state([]);
  let matches = $state([]);
  let total = $state(0);
  let status = $state(null);
  let filterWatch = $state(null);
  let showDismissed = $state(false);
  let showPast = $state(false);
  let editing = $state(null);
  let preview = $state(null);
  let busy = $state('');
  let loaded = $state(false);
  let brokenImages = $state({});

  const blank = () => ({ id: 0, name: '', keywords: '', sites: '', tags: '', exclude: '', minVotes: 0, inRoundup: true, enabled: true });

  async function loadWatches() {
    watches = await api.get('/ozb/watches');
  }
  async function loadMatches(append = false) {
    const r = await api.get('/ozb/matches' + qs({ watch: filterWatch, status: showDismissed ? 'dismissed' : 'active', expired: showPast ? 'include' : '', limit: 60, offset: append ? matches.length : 0 }));
    matches = append ? [...matches, ...r.items] : r.items;
    total = r.total;
  }
  async function loadStatus() {
    status = await api.get('/ozb/status');
  }
  onMount(async () => {
    try {
      await Promise.all([loadWatches(), loadMatches(), loadStatus()]);
    } catch (e) {
      toast(e.message, 'error');
    }
    loaded = true;
  });

  async function refresh() {
    busy = 'refresh';
    try {
      status = await api.post('/ozb/refresh');
      await Promise.all([loadWatches(), loadMatches()]);
      if (status.lastError) toast(`Feed problem: ${status.lastError}`, 'error');
    } catch (e) {
      toast(e.message, 'error');
    }
    busy = '';
  }

  function edit(w) {
    editing = w ? { ...w } : blank();
    preview = null;
    if (w) runPreview();
  }

  let timer;
  function schedulePreview() {
    clearTimeout(timer);
    timer = setTimeout(runPreview, 350);
  }
  async function runPreview() {
    if (!editing || !(editing.keywords.trim() || editing.sites.trim() || editing.tags.trim())) { preview = null; return; }
    try {
      preview = await api.post('/ozb/preview', { ...editing, name: editing.name || 'preview', minVotes: +editing.minVotes });
    } catch { preview = null; }
  }

  async function save(e) {
    e.preventDefault();
    busy = 'save';
    try {
      const body = { ...editing, minVotes: +editing.minVotes };
      const w = editing.id ? await api.put(`/ozb/watches/${editing.id}`, body) : await api.post('/ozb/watches', body);
      const lookingBack = body.tags.trim() && body.enabled;
      toast(`Saved. ${w.activeMatches} current match${w.activeMatches === 1 ? '' : 'es'}.` + (lookingBack ? ' Looking back through OzBargain for older deals…' : ''));
      editing = null;
      await Promise.all([loadWatches(), loadMatches()]);
      if (lookingBack) setTimeout(() => { loadWatches(); loadMatches(); }, 20000);
    } catch (err) {
      toast(err.message, 'error');
    }
    busy = '';
  }

  async function findPast(w) {
    busy = 'history';
    try {
      const r = await api.post(`/ozb/watches/${w.id}/history`);
      const parts = [`Found ${r.itemsFound} older deal${r.itemsFound === 1 ? '' : 's'}, ${r.newMatches} new match${r.newMatches === 1 ? '' : 'es'}.`];
      if (r.unresolved.length) parts.push(`No OzBargain page for: ${r.unresolved.join(', ')}.`);
      toast(parts.join(' '));
      showPast = true;
      await Promise.all([loadWatches(), loadMatches()]);
    } catch (e) {
      toast(e.message, 'error');
    }
    busy = '';
  }

  async function remove(w) {
    if (!confirm(`Delete the watch "${w.name}" and its matches?`)) return;
    await api.del(`/ozb/watches/${w.id}`);
    if (filterWatch === w.id) filterWatch = null;
    editing = null;
    await Promise.all([loadWatches(), loadMatches()]);
  }

  async function setStatus(m, s) {
    await api.patch(`/ozb/matches/${m.watchId}/${m.item.id}`, { status: s });
    matches = matches.filter((x) => !(x.watchId === m.watchId && x.item.id === m.item.id));
    total -= 1;
    loadWatches();
  }

  function pick(id) {
    filterWatch = filterWatch === id ? null : id;
    loadMatches();
  }
</script>

<div class="page-head">
  <div>
    <h1>OzBargain</h1>
    <p>Watch the OzBargain feed for the products, brands and shops you care about. Matches appear here and in your round-up.</p>
  </div>
  <div class="row">
    {#if status}<span class="small muted">{status.lastFetchAt ? `Feed checked ${relative(status.lastFetchAt)}` : 'Feed not checked yet'}</span>{/if}
    <button class="btn" onclick={refresh} disabled={busy === 'refresh' || watches.length === 0}>{busy === 'refresh' ? 'Checking…' : 'Check now'}</button>
    {#if !editing}<button class="btn primary" onclick={() => edit(null)}>New watch</button>{/if}
  </div>
</div>

{#if editing}
  <form class="panel stack" onsubmit={save}>
    <h2>{editing.id ? `Edit “${editing.name}”` : 'New watch'}</h2>
    <p class="lead">Fill in any of the three groups. A deal must match something in each group you fill in. Put one item per line or separate them with commas.</p>
    <label class="field">Name<input type="text" bind:value={editing.name} required placeholder="e.g. SSDs, Coffee gear, Amazon Kindle" /></label>
    <div class="grid-3">
      <label class="field">Products and keywords
        <span class="hint">Words or phrases in the title, description or tags, e.g. <code>4tb ssd</code>, <code>kindle</code>.</span>
        <textarea rows="4" bind:value={editing.keywords} oninput={schedulePreview}></textarea>
      </label>
      <label class="field">Websites or stores
        <span class="hint">A domain matches the deal's link, e.g. <code>amazon.com.au</code>. Anything else matches the store name, e.g. <code>JB Hi-Fi</code>.</span>
        <textarea rows="4" bind:value={editing.sites} oninput={schedulePreview}></textarea>
      </label>
      <label class="field">OzBargain brands, products and tags
        <span class="hint">As shown on OzBargain, e.g. <code>Breville</code>, <code>Robotic Vacuum Cleaner</code>, <code>Gaming</code>. These also let Discounteer look back through older deals.</span>
        <textarea rows="4" bind:value={editing.tags} oninput={schedulePreview}></textarea>
      </label>
    </div>
    <div class="grid-2">
      <label class="field">Leave out deals mentioning<span class="hint">e.g. <code>refurbished</code>, <code>in-store only</code>.</span><input type="text" bind:value={editing.exclude} oninput={schedulePreview} /></label>
      <label class="field">Minimum votes<span class="hint">Net votes (up minus down). Deals that climb past it later still match.</span><input type="number" min="-50" max="5000" bind:value={editing.minVotes} oninput={schedulePreview} /></label>
    </div>
    <div class="row">
      <label class="check"><input type="checkbox" bind:checked={editing.inRoundup} /> Include matches in my round-up</label>
      <label class="check"><input type="checkbox" bind:checked={editing.enabled} /> Active</label>
    </div>

    {#if preview}
      <div class="preview">
        <h3>{preview.length === 0 ? 'Nothing in the last two weeks matches yet' : `Matches from the last two weeks (${preview.length}${preview.length === 30 ? '+' : ''})`}</h3>
        {#each preview.slice(0, 6) as item (item.id)}<div class="pv small"><span class="price">{item.price ?? ''}</span> {item.title}</div>{/each}
      </div>
    {/if}

    <div class="row">
      <button class="btn primary" disabled={!!busy}>Save watch</button>
      <button type="button" class="btn quiet" onclick={() => (editing = null)}>Cancel</button>
      {#if editing.id && editing.tags.trim()}
        <button type="button" class="btn" onclick={() => findPast(editing)} disabled={!!busy} title="Uses OzBargain's own feed for each brand, product or tag in this watch">
          {busy === 'history' ? 'Searching OzBargain…' : 'Find past deals'}
        </button>
      {/if}
      {#if editing.id}<button type="button" class="btn quiet danger" onclick={() => remove(editing)}>Delete</button>{/if}
    </div>
  </form>
{/if}

{#if loaded && watches.length === 0 && !editing}
  <div class="empty">
    <h3>No watches yet</h3>
    <p>Create a watch for a product (“air fryer”), a brand (“Dyson”) or a shop (“amazon.com.au”). Discounteer checks the OzBargain feed every few minutes and collects anything that matches.</p>
    <button class="btn primary" onclick={() => edit(null)}>New watch</button>
  </div>
{:else if !editing}
  <div class="watches" role="group" aria-label="Filter by watch">
    {#each watches as w (w.id)}
      <span class="watch" class:off={!w.enabled}>
        <button class="chip" aria-pressed={filterWatch === w.id} onclick={() => pick(w.id)}>
          {w.name}<span class="count">{w.activeMatches}</span>
        </button>
        <button class="edit" onclick={() => edit(w)} aria-label={`Edit ${w.name}`}>Edit</button>
      </span>
    {/each}
    <span class="toggles">
      <label class="check small"><input type="checkbox" bind:checked={showPast} onchange={() => loadMatches()} /> Show past deals</label>
      <label class="check small"><input type="checkbox" bind:checked={showDismissed} onchange={() => loadMatches()} /> Show dismissed</label>
    </span>
  </div>

  {#if matches.length === 0}
    <div class="empty"><h3>No matches right now</h3><p>New OzBargain deals are checked every {status?.intervalMinutes ?? 10} minutes. Watches also look back over the last two weeks when you save them.</p></div>
  {:else}
    <div class="list">
      {#each matches as m (m.watchId + '-' + m.item.id)}
        {@const exp = expiry(m.item.expiresAt)}
        <article class="deal">
          {#if m.item.image && !brokenImages[m.item.id]}<img src={m.item.image} alt="" loading="lazy" referrerpolicy="no-referrer" onerror={() => (brokenImages[m.item.id] = true)} />{:else}<div class="noimg" aria-hidden="true"></div>{/if}
          <div class="body">
            <a class="title" href={m.item.link} target="_blank" rel="noopener noreferrer">{m.item.title}</a>
            <div class="meta small">
              {#if m.item.price}<span class="price">{m.item.price}</span>{/if}
              {#if m.item.store}<span>{m.item.store}</span>{/if}
              <span class="votes" class:hot={m.item.votes >= 50}>{m.item.votes} votes</span>
              {#if m.item.expiresAt}<span class="exp {exp.level}">{exp.text}</span>{/if}
              {#if exp.level === 'expired'}<span class="pill">Past deal</span>{/if}
              <span class="muted">{relative(m.item.publishedAt)}</span>
              <span class="pill">{m.watchName}</span>
            </div>
            <div class="actions">
              {#if m.item.merchantUrl}<a class="btn primary small" href={m.item.merchantUrl} target="_blank" rel="noopener noreferrer">Go to deal</a>{/if}
              <a class="btn quiet small" href={m.item.link} target="_blank" rel="noopener noreferrer">OzBargain page</a>
              {#if m.status === 'active'}
                <button class="btn quiet small" onclick={() => setStatus(m, 'dismissed')}>Dismiss</button>
              {:else}
                <button class="btn quiet small" onclick={() => setStatus(m, 'active')}>Restore</button>
              {/if}
            </div>
          </div>
        </article>
      {/each}
    </div>
    {#if matches.length < total}<div class="more"><button class="btn" onclick={() => loadMatches(true)}>Show more</button></div>{/if}
  {/if}
{/if}

<style>
  .grid-3 { display: grid; grid-template-columns: repeat(auto-fit, minmax(15rem, 1fr)); gap: 0.9rem; }
  textarea { resize: vertical; font-family: var(--font); }
  .field code { font-size: 0.85em; background: var(--surface-2); padding: 0 0.25rem; border-radius: 4px; }
  .preview { border-top: 1.5px solid var(--line); padding-top: 0.75rem; display: grid; gap: 0.3rem; }
  .preview h3 { font-size: var(--t-sm); }
  .pv { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .price { font-weight: 800; color: var(--go); }

  .watches { display: flex; flex-wrap: wrap; gap: 0.5rem; align-items: center; margin-bottom: 1.1rem; }
  .watch { display: inline-flex; align-items: center; border: 1.5px solid var(--line); border-radius: 99px; background: var(--surface); }
  .watch.off { opacity: 0.55; }
  .chip { font: inherit; font-size: var(--t-sm); font-weight: 650; display: inline-flex; gap: 0.45rem; align-items: center; padding: 0.35rem 0.4rem 0.35rem 0.85rem; border: none; background: none; color: var(--ink); cursor: pointer; border-radius: 99px; }
  .chip[aria-pressed='true'] { background: var(--ink); color: var(--surface); }
  .count { font-size: var(--t-xs); background: var(--tag); color: var(--tag-ink); border-radius: 99px; padding: 0 0.45rem; min-width: 1.4rem; text-align: center; }
  .edit { font: inherit; font-size: var(--t-xs); font-weight: 600; color: var(--muted); background: none; border: none; padding: 0.35rem 0.75rem 0.35rem 0.4rem; cursor: pointer; }
  .edit:hover { color: var(--ink); }
  .toggles { margin-left: auto; display: flex; gap: 1rem; }

  .list { display: grid; gap: 0.6rem; }
  .deal { display: grid; grid-template-columns: 5.5rem 1fr; gap: 0.9rem; background: var(--surface); border: 1.5px solid var(--line); border-radius: var(--r-md); padding: 0.8rem; }
  .deal img, .noimg { width: 5.5rem; height: 5.5rem; object-fit: contain; border-radius: 8px; background: #fff; }
  .noimg { background: var(--surface-2); }
  .body { display: grid; gap: 0.35rem; min-width: 0; }
  .title { font-weight: 700; text-decoration: none; line-height: 1.3; }
  .title:hover { text-decoration: underline; }
  .meta { display: flex; flex-wrap: wrap; gap: 0.3rem 0.9rem; align-items: center; color: var(--ink-2); }
  .votes.hot { color: var(--clearance); font-weight: 750; }
  .exp.soon { color: var(--clearance); font-weight: 700; }
  .actions { display: flex; flex-wrap: wrap; gap: 0.25rem; }
  .more { margin-top: 1rem; }
  @media (max-width: 520px) {
    .deal { grid-template-columns: 4rem 1fr; }
    .deal img, .noimg { width: 4rem; height: 4rem; }
    .toggles { margin-left: 0; }
  }
</style>
