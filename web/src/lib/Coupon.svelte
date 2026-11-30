<script>
  import { expiry, kindLabels, shortDate } from './format.js';

  /** @type {{ deal: any, onstatus?: (deal: any, status: string) => void, compact?: boolean }} */
  let { deal, onstatus, compact = false } = $props();
  let copied = $state(false);

  const exp = $derived(expiry(deal.expiresAt));

  const canShare = typeof navigator !== 'undefined' && typeof navigator.share === 'function';
  async function share() {
    const sender = deal.senderName || deal.senderAddress;
    const text = `${sender}: ${deal.title}${deal.code ? ` with code ${deal.code}` : ''}${deal.expiresAt ? ` (${exp.text.toLowerCase()})` : ''}`;
    try {
      await navigator.share({ title: `${sender} deal`, text, url: deal.url ?? undefined });
    } catch {
      /* cancelled */
    }
  }

  async function copy() {
    try {
      await navigator.clipboard.writeText(deal.code);
      copied = true;
      setTimeout(() => (copied = false), 1600);
    } catch {
      /* clipboard may be unavailable over plain http */
    }
  }
</script>

<article class="coupon" class:exclusive={deal.isExclusive} class:dim={deal.status !== 'active' || exp.level === 'expired'} class:compact>
  <div class="main">
    <div class="from">
      <span class="sender">{deal.senderName || deal.senderAddress}</span>
      {#if deal.isExclusive}<span class="excl" title={deal.exclusivityReason}>Subscriber exclusive</span>{/if}
    </div>
    <h3>{deal.title}</h3>
    {#if deal.description && !compact}<p class="desc">{deal.description}</p>{/if}
    <div class="meta">
      <span class="exp {exp.level}">{exp.text}</span>
      {#if deal.kind !== 'coupon'}<span class="kind">{kindLabels[deal.kind] ?? deal.kind}</span>{/if}
      {#if deal.source === 'llm'}<span class="kind" title="Checked by the language model">LLM checked</span>{/if}
      {#if deal.jevExclusive != null}<span class="kind" title="jev's estimate that this offer is subscriber-only">jev {Math.round(deal.jevExclusive * 100)}%</span>{/if}
    </div>
    <div class="actions">
      {#if deal.url}<a class="btn primary small" href={deal.url} target="_blank" rel="noopener noreferrer">Shop the deal</a>{/if}
      <a class="btn quiet small" href={`/emails/${deal.emailId}`}>View email</a>
      {#if canShare}<button class="btn quiet small" onclick={share}>Share</button>{/if}
      {#if onstatus}
        {#if deal.status === 'active'}
          <button class="btn quiet small" onclick={() => onstatus(deal, 'used')}>Mark used</button>
          <button class="btn quiet small" onclick={() => onstatus(deal, 'dismissed')}>Dismiss</button>
        {:else}
          <button class="btn quiet small" onclick={() => onstatus(deal, 'active')}>Restore</button>
        {/if}
      {/if}
    </div>
  </div>
  <div class="stub" class:nocode={!deal.code}>
    {#if deal.code}
      <span class="label">Code</span>
      <span class="code">{deal.code}</span>
      <button class="copy" onclick={copy} aria-label={`Copy code ${deal.code}`}>{copied ? 'Copied' : 'Copy'}</button>
    {:else}
      <span class="label">No code</span>
      <span class="nocode-text">{deal.kind === 'sale' ? 'Access via link' : 'Applies via link'}</span>
    {/if}
    {#if deal.receivedAt}<span class="received">Sent {shortDate(deal.receivedAt)}</span>{/if}
  </div>
</article>

<style>
  .coupon {
    --edge: var(--ink);
    --bg: var(--surface);
    --notch: var(--paper);
    display: grid; grid-template-columns: 1fr 9.5rem;
    background: var(--bg); border: 2px solid var(--edge); border-radius: 12px;
    min-height: 11rem; position: relative;
  }
  /* Exclusive deals get the shelf-tag yellow on their stub, so the signal survives a whole grid of them. */
  .coupon.exclusive .stub { background: var(--tag); color: var(--tag-ink); border-radius: 0 10px 10px 0; }
  .coupon.exclusive .copy:hover { background: var(--tag-ink); color: var(--tag); }
  .coupon.dim { opacity: 0.6; }
  .main { padding: 1rem 1.1rem 0.9rem; display: flex; flex-direction: column; gap: 0.35rem; min-width: 0; }
  .from { display: flex; gap: 0.5rem; align-items: baseline; flex-wrap: wrap; font-size: var(--t-sm); }
  .sender { font-weight: 650; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 100%; }
  .excl { font-size: var(--t-xs); font-weight: 750; padding: 0 0.5rem; border-radius: 99px; background: var(--tag); color: var(--tag-ink); }
  h3 { font-size: 1.3rem; font-stretch: 112%; font-weight: 800; line-height: 1.15; overflow-wrap: anywhere; }
  .desc { font-size: var(--t-sm); color: inherit; opacity: 0.82; display: -webkit-box; -webkit-line-clamp: 2; line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
  .meta { display: flex; gap: 0.75rem; flex-wrap: wrap; font-size: var(--t-xs); font-weight: 600; margin-top: auto; padding-top: 0.25rem; }
  .exp.soon { color: var(--clearance); font-weight: 800; }
  .exp.expired { text-decoration: line-through; }
  .kind { opacity: 0.7; }
  .actions { display: flex; gap: 0.25rem; flex-wrap: wrap; margin-left: -0.5rem; }
  .actions .btn.primary { margin-left: 0.5rem; }

  .stub {
    border-left: 2px dashed var(--edge); position: relative; padding: 1rem 0.75rem;
    display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 0.35rem; text-align: center;
  }
  /* the notches where a coupon would be torn */
  .stub::before, .stub::after {
    content: ''; position: absolute; left: -0.78rem; width: 1.4rem; height: 1.4rem; border-radius: 50%;
    background: var(--notch); border: 2px solid var(--edge);
  }
  .stub::before { top: -0.78rem; clip-path: inset(50% 0 0 0); }
  .stub::after { bottom: -0.78rem; clip-path: inset(0 0 50% 0); }
  .label { font-size: var(--t-xs); font-weight: 650; opacity: 0.75; }
  .code { font-family: var(--mono); font-weight: 700; font-size: 1.05rem; letter-spacing: 0.04em; overflow-wrap: anywhere; line-height: 1.2; }
  .copy {
    font: inherit; font-size: var(--t-xs); font-weight: 750; padding: 0.25rem 0.7rem; border-radius: 99px;
    border: 1.5px solid currentColor; background: transparent; color: inherit; cursor: pointer; margin-top: 0.2rem;
  }
  .copy:hover { background: var(--edge); color: var(--bg); }
  .nocode-text { font-size: var(--t-sm); font-weight: 650; }
  .received { position: absolute; bottom: 0.6rem; font-size: 0.68rem; opacity: 0.6; }

  .compact { min-height: 0; }
  @media (max-width: 520px) {
    .coupon { grid-template-columns: 1fr; }
    .stub { border-left: none; border-top: 2px dashed var(--edge); flex-direction: row; flex-wrap: wrap; padding: 0.7rem 1rem 1.4rem; }
    .coupon.exclusive .stub { border-radius: 0 0 10px 10px; }
    .stub::before, .stub::after { display: none; }
  }
</style>
