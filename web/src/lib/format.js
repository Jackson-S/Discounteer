const rtf = new Intl.RelativeTimeFormat(undefined, { numeric: 'auto' });

export function relative(iso, now = Date.now()) {
  if (!iso) return '';
  const diff = new Date(iso).getTime() - now;
  const abs = Math.abs(diff);
  const units = [
    ['day', 86400000],
    ['hour', 3600000],
    ['minute', 60000]
  ];
  for (const [unit, ms] of units) if (abs >= ms || unit === 'minute') return rtf.format(Math.round(diff / ms), unit);
  return '';
}

export function shortDate(iso) {
  if (!iso) return '';
  const d = new Date(iso);
  const sameYear = d.getFullYear() === new Date().getFullYear();
  return d.toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: sameYear ? undefined : 'numeric' });
}

export function dateTime(iso) {
  if (!iso) return '';
  return new Date(iso).toLocaleString(undefined, { day: 'numeric', month: 'short', hour: 'numeric', minute: '2-digit' });
}

/** Expiry wording + urgency level used for colour. */
export function expiry(iso, now = Date.now()) {
  if (!iso) return { text: 'No expiry found', level: 'none' };
  const ms = new Date(iso).getTime() - now;
  if (ms <= 0) return { text: `Expired ${shortDate(iso)}`, level: 'expired' };
  const hours = ms / 3600000;
  if (hours < 48) return { text: `Ends ${relative(iso, now)}`, level: 'soon' };
  return { text: `Ends ${shortDate(iso)}`, level: 'later' };
}

export const kindLabels = {
  coupon: 'Code',
  percent_off: '% off',
  amount_off: 'Money off',
  gift_card: 'Gift card / credit',
  free_shipping: 'Free shipping',
  bogo: 'Multi-buy',
  freebie: 'Freebie',
  sale: 'Private sale',
  other: 'Other'
};

export function initials(name) {
  const parts = (name || '?').replace(/[^\p{L}\p{N} ]/gu, ' ').trim().split(/\s+/);
  return ((parts[0]?.[0] ?? '?') + (parts[1]?.[0] ?? '')).toUpperCase();
}

export function plural(n, word, pluralWord = word + 's') {
  return `${n} ${n === 1 ? word : pluralWord}`;
}
