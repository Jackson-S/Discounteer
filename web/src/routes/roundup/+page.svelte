<script>
  import { onMount } from 'svelte';
  import { api } from '$lib/api.js';
  import { toast, session } from '$lib/session.svelte.js';
  import { dateTime } from '$lib/format.js';

  let s = $state(null);
  let log = $state([]);
  let accounts = $state([]);
  let preview = $state(null);
  let busy = $state('');

  const days = ['Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday', 'Sunday'];

  async function load() {
    const [r, a] = await Promise.all([api.get('/roundup'), api.get('/accounts')]);
    s = r.settings;
    log = r.log;
    accounts = a.filter((x) => x.smtpHost);
    if (!s.toAddress) s.toAddress = session.user.email;
    loadPreview();
  }
  onMount(() => load().catch((e) => toast(e.message, 'error')));

  async function loadPreview() {
    try { preview = await api.get('/roundup/preview'); } catch { preview = null; }
  }

  async function save(e) {
    e?.preventDefault();
    busy = 'save';
    try {
      const saved = await api.put('/roundup', {
        ...s, intervalHours: +s.intervalHours, hourOfDay: +s.hourOfDay, dayOfWeek: +s.dayOfWeek, dayOfMonth: +s.dayOfMonth,
        minConfidence: +s.minConfidence, sendAccountId: s.sendAccountId ? +s.sendAccountId : null,
        customTimes: s.customTimes.filter((t) => t)
      });
      s = saved;
      toast(saved.enabled ? `Round-up saved: ${saved.description}` : 'Round-up saved (off)');
      loadPreview();
    } catch (err) {
      toast(err.message, 'error');
    }
    busy = '';
  }

  async function sendNow() {
    busy = 'send';
    try {
      await save();
      const r = await api.post('/roundup/send');
      toast(r.message);
      load();
    } catch (err) {
      toast(err.message, 'error');
    }
    busy = '';
  }

  const shortDays = ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'];
  function toggleDay(d) {
    s.customDays = s.customDays.includes(d) ? s.customDays.filter((x) => x !== d) : [...s.customDays, d].sort();
  }
  function addTime() {
    const last = s.customTimes[s.customTimes.length - 1] ?? '07:00';
    const [h, m] = last.split(':').map(Number);
    s.customTimes = [...s.customTimes, `${String((h + 4) % 24).padStart(2, '0')}:${String(m).padStart(2, '0')}`];
  }

  const previewDoc = $derived(preview ? preview.html.replace('<head>', `<head><meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; img-src data:"><base target="_blank">`) : '');
</script>

<div class="page-head">
  <div>
    <h1>Round-up</h1>
    <p>A digest of new deals, emailed to your main address on a schedule. Each deal is included once; deals about to expire get a reminder.</p>
  </div>
</div>

{#if s}
  <div class="layout">
    <form class="panel stack" onsubmit={save}>
      <label class="check big">
        <input type="checkbox" bind:checked={s.enabled} />
        <span><strong>Send round-ups</strong>{#if s.enabled && s.nextRunAt}<span class="hint">Next one {dateTime(s.nextRunAt)}</span>{/if}</span>
      </label>

      <fieldset class="stack" disabled={!s.enabled}>
        <legend class="sr-only">Schedule</legend>
        <div class="grid-2">
          <label class="field">How often
            <select bind:value={s.frequency}>
              <option value="hours">Every few hours</option>
              <option value="daily">Daily</option>
              <option value="weekly">Weekly</option>
              <option value="monthly">Monthly</option>
              <option value="custom">Custom days and times</option>
            </select>
          </label>
          {#if s.frequency === 'custom'}
            <span></span>
          {:else if s.frequency === 'hours'}
            <label class="field">Every
              <select bind:value={s.intervalHours}>{#each [1, 2, 3, 4, 6, 8, 12, 24, 48, 72] as h}<option value={h}>{h} hour{h > 1 ? 's' : ''}</option>{/each}</select>
            </label>
          {:else}
            {#if s.frequency === 'weekly'}
              <label class="field">On
                <select bind:value={s.dayOfWeek}>{#each days as d, i}<option value={i + 1}>{d}</option>{/each}</select>
              </label>
            {/if}
            {#if s.frequency === 'monthly'}
              <label class="field">Day of month
                <select bind:value={s.dayOfMonth}>{#each Array(28) as _, i}<option value={i + 1}>{i + 1}</option>{/each}</select>
              </label>
            {/if}
            <label class="field">At
              <select bind:value={s.hourOfDay}>{#each Array(24) as _, h}<option value={h}>{String(h).padStart(2, '0')}:00</option>{/each}</select>
              <span class="hint">Your time zone: {session.user.timezone}</span>
            </label>
          {/if}
        </div>

        {#if s.frequency === 'custom'}
          <div class="custom stack">
            <div>
              <span class="field-label" id="days-label">On these days</span>
              <div class="days" role="group" aria-labelledby="days-label">
                {#each shortDays as d, i}
                  <button type="button" class="day" aria-pressed={s.customDays.includes(i + 1)} onclick={() => toggleDay(i + 1)}>{d}</button>
                {/each}
              </div>
              <div class="quick small">
                <button type="button" class="link" onclick={() => (s.customDays = [1, 2, 3, 4, 5])}>Weekdays</button>
                <button type="button" class="link" onclick={() => (s.customDays = [6, 7])}>Weekends</button>
                <button type="button" class="link" onclick={() => (s.customDays = [1, 2, 3, 4, 5, 6, 7])}>Every day</button>
              </div>
            </div>
            <div>
              <span class="field-label" id="times-label">At these times <span class="hint">Your time zone: {session.user.timezone}</span></span>
              <div class="times" role="group" aria-labelledby="times-label">
                {#each s.customTimes as _, i}
                  <span class="time">
                    <input type="time" bind:value={s.customTimes[i]} required aria-label={`Time ${i + 1}`} />
                    {#if s.customTimes.length > 1}
                      <button type="button" class="remove" aria-label="Remove this time" onclick={() => (s.customTimes = s.customTimes.filter((_, j) => j !== i))}>×</button>
                    {/if}
                  </span>
                {/each}
                {#if s.customTimes.length < 24}<button type="button" class="btn small" onclick={addTime}>Add a time</button>{/if}
              </div>
            </div>
          </div>
        {/if}

        <div class="grid-2">
          <label class="field">Send to<input type="email" bind:value={s.toAddress} required /></label>
          <label class="field">Send through
            <select bind:value={s.sendAccountId}>
              <option value={null}>First mailbox with SMTP</option>
              {#each accounts as a}<option value={a.id}>{a.label || a.imapUsername}</option>{/each}
            </select>
            {#if accounts.length === 0}<span class="hint error-text">Add SMTP settings to a mailbox to send round-ups.</span>{/if}
          </label>
        </div>

        <label class="check"><input type="checkbox" bind:checked={s.exclusiveOnly} /><span>Only subscriber-exclusive deals<span class="hint">Leave public sales out of the email.</span></span></label>
        <label class="check"><input type="checkbox" bind:checked={s.includeExpiring} /><span>Remind me about deals expiring before the next round-up</span></label>
        <label class="check"><input type="checkbox" bind:checked={s.includeOzbargain} /><span>Include OzBargain matches<span class="hint">From the watches on the OzBargain page that have “include in round-up” ticked.</span></span></label>
        <label class="check"><input type="checkbox" bind:checked={s.sendEmpty} /><span>Send even when there's nothing new</span></label>
        <label class="field">Minimum confidence: {Math.round(s.minConfidence * 100)}%
          <input type="range" min="0" max="0.95" step="0.05" bind:value={s.minConfidence} />
          <span class="hint">Higher hides vaguer matches such as free-shipping banners.</span>
        </label>
      </fieldset>

      <div class="row">
        <button class="btn primary" disabled={!!busy}>Save round-up</button>
        <button type="button" class="btn" onclick={sendNow} disabled={!!busy || accounts.length === 0}>{busy === 'send' ? 'Sending…' : 'Send one now'}</button>
      </div>

      {#if log.length}
        <div>
          <h3 class="log-h">Recent round-ups</h3>
          <table class="data">
            <tbody>
              {#each log as l}
                <tr><td class="small">{dateTime(l.sentAt)}</td><td class="small">{l.dealCount} deals</td><td><span class="pill {l.status === 'sent' ? 'go' : l.status === 'failed' ? 'red' : ''}">{l.status}</span></td><td class="small muted">{l.error ?? ''}</td></tr>
              {/each}
            </tbody>
          </table>
        </div>
      {/if}
    </form>

    <section class="preview">
      <div class="row prev-head">
        <h2>Preview</h2>
        {#if preview}<span class="small muted">{preview.subject}</span>{/if}
      </div>
      {#if preview}
        <iframe title="Round-up preview" sandbox="allow-popups" srcdoc={previewDoc}></iframe>
      {:else}
        <p class="muted">Preview unavailable.</p>
      {/if}
    </section>
  </div>
{/if}

<style>
  .layout { display: grid; grid-template-columns: minmax(0, 28rem) minmax(0, 1fr); gap: 1.25rem; align-items: start; }
  .field-label { display: block; font-size: var(--t-sm); font-weight: 600; margin-bottom: 0.4rem; }
  .field-label .hint { font-weight: 400; color: var(--muted); font-size: var(--t-xs); margin-left: 0.3rem; }
  .days { display: flex; flex-wrap: wrap; gap: 0.35rem; }
  .day { font: inherit; font-size: var(--t-sm); font-weight: 650; min-width: 3.1rem; padding: 0.45rem 0.5rem; border-radius: var(--r-sm); border: 1.5px solid var(--line); background: var(--surface); color: var(--ink-2); cursor: pointer; }
  .day[aria-pressed='true'] { background: var(--ink); border-color: var(--ink); color: var(--surface); }
  .quick { display: flex; gap: 1rem; margin-top: 0.45rem; }
  .link { background: none; border: none; padding: 0; font: inherit; color: var(--go); font-weight: 650; cursor: pointer; text-decoration: underline; text-underline-offset: 2px; }
  .times { display: flex; flex-wrap: wrap; gap: 0.5rem; align-items: center; }
  .time { display: inline-flex; align-items: center; gap: 0.2rem; }
  .time input { width: auto; }
  .remove { font: inherit; font-size: 1.1rem; line-height: 1; width: 1.9rem; height: 1.9rem; border-radius: 50%; border: none; background: transparent; color: var(--muted); cursor: pointer; }
  .remove:hover { background: var(--surface-2); color: var(--ink); }
  fieldset { border: none; padding: 0; margin: 0; min-width: 0; }
  fieldset:disabled { opacity: 0.5; }
  .check.big { font-size: var(--t-md); }
  .check .hint { font-weight: 400; }
  input[type='range'] { accent-color: var(--go); }
  .log-h { font-size: var(--t-md); margin: 0.5rem 0; }
  .prev-head { justify-content: space-between; margin-bottom: 0.6rem; }
  .prev-head h2 { font-size: var(--t-lg); }
  iframe { width: 100%; height: 78vh; border: 1.5px solid var(--line); border-radius: var(--r-md); background: #eceff3; }
  @media (max-width: 1000px) { .layout { grid-template-columns: 1fr; } }
</style>
