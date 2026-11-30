<script>
  import { page } from '$app/state';
  import { api } from '$lib/api.js';
  import { toast } from '$lib/session.svelte.js';
  import { dateTime } from '$lib/format.js';
  import Coupon from '$lib/Coupon.svelte';

  let data = $state(null);
  let error = $state('');
  let loadImages = $state(false);
  let showText = $state(false);

  async function load() {
    try {
      data = await api.get(`/emails/${page.params.id}`);
    } catch (e) {
      error = e.message;
    }
  }
  $effect(() => { page.params.id; load(); });

  // Remote content is blocked unless asked for: loading images is itself an "open" signal to the sender.
  const srcdoc = $derived.by(() => {
    if (!data?.html) return '';
    const csp = loadImages
      ? "default-src 'none'; img-src https: http: data:; style-src 'unsafe-inline' https:; font-src https:"
      : "default-src 'none'; img-src data:; style-src 'unsafe-inline'";
    return `<!doctype html><html><head><meta http-equiv="Content-Security-Policy" content="${csp}"><base target="_blank"><style>body{margin:0;padding:12px;font-family:system-ui,sans-serif;background:#fff;color:#111}</style></head><body>${data.html}</body></html>`;
  });

  async function reprocess() {
    try {
      const r = await api.post(`/emails/${page.params.id}/reprocess`);
      toast(r.message);
      load();
    } catch (e) {
      toast(e.message, 'error');
    }
  }

  async function setStatus(deal, status) {
    await api.patch(`/deals/${deal.id}`, { status });
    deal.status = status;
  }

  const taskLabel = { open: 'Open (load images)', click: 'Click link', confirm: 'Confirm subscription' };
</script>

{#if error}
  <div class="empty"><h3>Can't show this email</h3><p>{error}</p><a class="btn" href="/emails">Back to emails</a></div>
{:else if data}
  {@const s = data.summary}
  <div class="page-head">
    <div>
      <a class="back small" href="/emails">Emails</a>
      <h1 class="subject">{s.subject || '(no subject)'}</h1>
      <p>{s.senderName} &lt;{s.fromAddress}&gt;, {dateTime(s.receivedAt)}</p>
    </div>
    <div class="row">
      <button class="btn" onclick={reprocess}>Scan again</button>
      {#if s.senderId}<a class="btn quiet" href={`/emails?sender=${s.senderId}`}>More from this sender</a>{/if}
    </div>
  </div>

  <div class="layout">
    <section class="viewer panel">
      <div class="row bar">
        {#if data.html}
          <label class="check small"><input type="checkbox" bind:checked={loadImages} /> Load remote images <span class="hint">Off by default so viewing here doesn't count as an open.</span></label>
          <button class="btn small quiet" onclick={() => (showText = !showText)}>{showText ? 'Show HTML' : 'Show text'}</button>
        {/if}
      </div>
      {#if data.html && !showText}
        <iframe title="Email content" sandbox="allow-popups allow-popups-to-escape-sandbox" {srcdoc}></iframe>
      {:else if data.text}
        <pre class="text">{data.text}</pre>
      {:else}
        <p class="muted">The body of this email was pruned under your retention setting. Its deals are kept.</p>
      {/if}
    </section>

    <aside class="stack">
      <div>
        <h2 class="side-h">Deals found</h2>
        {#if data.deals.length === 0}
          <p class="muted small">No deals in this email{data.llmAt ? ', confirmed by the LLM' : ''}.</p>
        {:else}
          <div class="stack">{#each data.deals as deal (deal.id)}<Coupon {deal} compact onstatus={setStatus} />{/each}</div>
        {/if}
        <p class="small muted scan">
          {#if data.llmAt}Checked by the LLM {dateTime(data.llmAt)}.{:else if data.llmError}LLM check failed: {data.llmError}{:else}Found by rules; waiting for an LLM check if one is set up.{/if}
        </p>
      </div>

      <div>
        <h2 class="side-h">Engagement</h2>
        {#if data.tasks.length === 0}
          <p class="muted small">Nothing scheduled. Engagement only runs for marketing emails from senders with it switched on.</p>
        {:else}
          <ol class="timeline">
            {#each data.tasks as t (t.id)}
              <li class={t.status}>
                <div class="t-head"><strong>{taskLabel[t.kind] ?? t.kind}</strong><span class="pill {t.status === 'done' ? 'go' : t.status === 'failed' ? 'red' : ''}">{t.status}</span></div>
                <div class="small muted">{t.completedAt ? dateTime(t.completedAt) : `Planned ${dateTime(t.scheduledAt)}`}</div>
                {#if t.url}<div class="small url" title={t.url}>{t.url}</div>{/if}
                {#if t.result}<div class="small">{t.result}</div>{/if}
              </li>
            {/each}
          </ol>
        {/if}
        {#if s.rescuedFromSpam}<p class="small"><span class="pill go">Moved out of spam</span></p>{/if}
        {#if s.isRead}<p class="small muted">Marked as read in your mailbox.</p>{/if}
      </div>
    </aside>
  </div>
{/if}

<style>
  .back { color: var(--muted); text-decoration: none; display: inline-block; margin-bottom: 0.4rem; }
  .back::before { content: '‹ '; }
  .subject { font-size: var(--t-xl); max-width: 50ch; overflow-wrap: anywhere; }
  .layout { display: grid; grid-template-columns: minmax(0, 1fr) 24rem; gap: 1.25rem; align-items: start; }
  .viewer { padding: 0; overflow: hidden; }
  .bar { padding: 0.6rem 0.9rem; border-bottom: 1.5px solid var(--line); justify-content: space-between; }
  iframe { width: 100%; height: 75vh; border: 0; background: #fff; display: block; }
  .text { white-space: pre-wrap; font-family: var(--font); font-size: var(--t-sm); padding: 1rem; margin: 0; max-height: 75vh; overflow: auto; }
  .side-h { font-size: var(--t-lg); margin-bottom: 0.6rem; }
  .scan { margin-top: 0.6rem; }
  .timeline { list-style: none; margin: 0; padding: 0 0 0 1rem; border-left: 2px dashed var(--line); display: grid; gap: 0.8rem; }
  .timeline li { position: relative; }
  .timeline li::before { content: ''; position: absolute; left: calc(-1rem - 6px); top: 0.45rem; width: 10px; height: 10px; border-radius: 50%; background: var(--line); }
  .timeline li.done::before { background: var(--go); }
  .timeline li.failed::before { background: var(--clearance); }
  .t-head { display: flex; gap: 0.5rem; align-items: center; }
  .url { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--muted); }
  @media (max-width: 1100px) { .layout { grid-template-columns: 1fr; } }
</style>
