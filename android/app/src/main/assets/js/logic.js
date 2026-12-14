// Pure logic for NetWatch — no DOM, no storage, no native calls. Node-testable.
//
// Outage shape (bridge contract):
//   {id, startMs, endMs|null, durationMs, transport, recovered, ongoing}
// An ongoing outage has endMs === null; its effective end is "now".
// All range statistics CLIP outages to the requested range, so an outage
// crossing midnight contributes its in-range part to each day it touches
// (and is counted in each range it overlaps).

const DAY_MS = 24 * 60 * 60 * 1000;

function num(v) {
  if (v === null || v === undefined || v === '' || typeof v === 'boolean') return null;
  const n = Number(v);
  return Number.isFinite(n) ? n : null;
}

/** Effective end of an outage: endMs, or nowMs while ongoing. */
export function outageEndMs(outage, nowMs) {
  if (!outage) return null;
  if (outage.endMs !== null && outage.endMs !== undefined) return num(outage.endMs);
  return num(nowMs);
}

/** Full (unclipped) duration of an outage in ms; 0 when unknown/invalid. */
export function outageDurationMs(outage, nowMs) {
  if (!outage) return 0;
  const start = num(outage.startMs);
  const end = outageEndMs(outage, nowMs);
  if (start !== null && end !== null) return Math.max(0, end - start);
  const d = num(outage.durationMs);
  return d !== null && d > 0 ? d : 0;
}

/** Clipped overlap of an outage with [fromMs, toMs], in ms (0 = no overlap). */
export function clippedDurationMs(outage, fromMs, toMs, nowMs) {
  if (!outage) return 0;
  const start = num(outage.startMs);
  const end = outageEndMs(outage, nowMs ?? toMs);
  const from = num(fromMs); const to = num(toMs);
  if (start === null || end === null || from === null || to === null || to <= from) return 0;
  const overlap = Math.min(end, to) - Math.max(start, from);
  return overlap > 0 ? overlap : 0;
}

/**
 * uptimePct(downtimeMs, monitoredMs) -> 0..100, or null when nothing was
 * monitored (uptime is then unknown, never invented as 100%).
 */
export function uptimePct(downtimeMs, monitoredMs) {
  const down = num(downtimeMs); const mon = num(monitoredMs);
  if (down === null || mon === null || mon <= 0) return null;
  const pct = ((mon - Math.min(down, mon)) / mon) * 100;
  return Math.min(100, Math.max(0, pct));
}

/**
 * stabilityScore({count, totalDowntimeMs, longestMs, monitoredMs}) -> 0..100
 * (one decimal), or null when nothing was monitored.
 * Penalties: downtime share (up to 60), outage frequency (up to 25),
 * a single very long outage (up to 10). No outages while monitored = 100.
 */
export function stabilityScore(stats = {}) {
  const mon = num(stats.monitoredMs);
  if (mon === null || mon <= 0) return null;
  const count = Math.max(0, num(stats.count) ?? 0);
  const down = Math.max(0, num(stats.totalDowntimeMs) ?? 0);
  const longest = Math.max(0, num(stats.longestMs) ?? 0);
  if (count === 0 || down === 0) return 100;
  if (down >= mon) return 0; // down for the whole monitored window
  const downtimePct = (Math.min(down, mon) / mon) * 100;
  const penaltyDown = Math.min(60, downtimePct * 3);
  const penaltyCount = Math.min(25, count * 2.5);
  const penaltyLong = longest >= 60 * 60 * 1000 ? 10
    : longest >= 30 * 60 * 1000 ? 6
    : longest >= 10 * 60 * 1000 ? 3 : 0;
  const score = 100 - penaltyDown - penaltyCount - penaltyLong;
  return Math.round(Math.min(100, Math.max(0, score)) * 10) / 10;
}

/**
 * statsForRange(outages, fromMs, toMs, monitoringSince, nowMs)
 * -> {count, totalDowntimeMs, avgMs, longestMs, monitoredMs, uptimePct,
 *     stabilityScore, ongoingCount}
 *
 * - count: outages overlapping the monitored part of the range.
 * - total/avg/longest use durations clipped to that window, so a
 *   midnight-crossing outage is split across the days it touches.
 * - monitoredMs: overlap of [fromMs,toMs] with [monitoringSince, nowMs].
 *   monitoringSince === null means "monitoring covered the whole range"
 *   (callers that do not know should pass the range start, and callers
 *   with no monitoring at all should not present uptime).
 * - avgMs is null when count is 0; uptimePct/stabilityScore are null
 *   when monitoredMs is 0.
 */
export function statsForRange(outages, fromMs, toMs, monitoringSince, nowMs) {
  const from = num(fromMs) ?? 0;
  const to = num(toMs) ?? from;
  const now = num(nowMs) ?? to;
  const since = monitoringSince === null || monitoringSince === undefined
    ? from : (num(monitoringSince) ?? from);
  const winFrom = Math.max(from, since);
  const winTo = Math.min(to, Math.max(now, from));
  const monitoredMs = Math.max(0, winTo - winFrom);

  let count = 0; let totalDowntimeMs = 0; let longestMs = 0; let ongoingCount = 0;
  const list = Array.isArray(outages) ? outages : [];
  for (const outage of list) {
    const clipped = clippedDurationMs(outage, winFrom, winTo, now);
    if (clipped <= 0) continue;
    count += 1;
    totalDowntimeMs += clipped;
    if (clipped > longestMs) longestMs = clipped;
    if (outage.endMs === null || outage.endMs === undefined || outage.ongoing) ongoingCount += 1;
  }
  // Downtime can never exceed the monitored window (overlapping records).
  totalDowntimeMs = Math.min(totalDowntimeMs, monitoredMs || totalDowntimeMs);
  const base = { count, totalDowntimeMs, longestMs, monitoredMs, ongoingCount };
  return {
    ...base,
    avgMs: count > 0 ? totalDowntimeMs / count : null,
    uptimePct: uptimePct(totalDowntimeMs, monitoredMs),
    stabilityScore: stabilityScore(base),
  };
}

/**
 * bucketize(outages, fromMs, toMs, bucketCountOrMs, nowMs)
 * Splits [fromMs,toMs] into equal buckets for a bar chart. Pass a bucket
 * COUNT (e.g. 24 for hours of a day, 7/30 for days) — or an options object
 * {count} / {bucketMs}. Each bucket: {startMs, endMs, downtimeMs, count}
 * where downtime is clipped per bucket (a long outage fills every bucket
 * it crosses) and count is the outages overlapping that bucket.
 */
export function bucketize(outages, fromMs, toMs, bucketCountOrMs, nowMs) {
  const from = num(fromMs) ?? 0;
  const to = num(toMs) ?? from;
  if (to <= from) return [];
  let count;
  if (bucketCountOrMs && typeof bucketCountOrMs === 'object') {
    if (num(bucketCountOrMs.bucketMs) > 0) {
      count = Math.max(1, Math.ceil((to - from) / num(bucketCountOrMs.bucketMs)));
    } else {
      count = Math.max(1, Math.floor(num(bucketCountOrMs.count) ?? 1));
    }
  } else {
    count = Math.max(1, Math.floor(num(bucketCountOrMs) ?? 1));
  }
  const size = (to - from) / count;
  const buckets = Array.from({ length: count }, (_, i) => ({
    startMs: from + i * size,
    endMs: i === count - 1 ? to : from + (i + 1) * size,
    downtimeMs: 0,
    count: 0,
  }));
  const list = Array.isArray(outages) ? outages : [];
  for (const outage of list) {
    for (const bucket of buckets) {
      const clipped = clippedDurationMs(outage, bucket.startMs, bucket.endMs, nowMs ?? to);
      if (clipped > 0) { bucket.downtimeMs += clipped; bucket.count += 1; }
    }
  }
  return buckets;
}

/** Start of the local day containing ms. */
export function startOfDayMs(ms) {
  const d = new Date(num(ms) ?? 0);
  d.setHours(0, 0, 0, 0);
  return d.getTime();
}

/**
 * rangeForPreset(preset, nowMs) -> {fromMs, toMs}
 * 'day'/'today': local midnight -> now. 'week'/'7d': last 7 days.
 * 'month'/'30d': last 30 days. '90d': last 90 days. 'all': epoch -> now.
 */
export function rangeForPreset(preset, nowMs) {
  const now = num(nowMs) ?? Date.now();
  switch (preset) {
    case 'day': case 'today': return { fromMs: startOfDayMs(now), toMs: now };
    case 'week': case '7d': return { fromMs: now - 7 * DAY_MS, toMs: now };
    case 'month': case '30d': return { fromMs: now - 30 * DAY_MS, toMs: now };
    case '90d': return { fromMs: now - 90 * DAY_MS, toMs: now };
    case 'all': return { fromMs: 0, toMs: now };
    default: return { fromMs: startOfDayMs(now), toMs: now };
  }
}

/**
 * filterOutages(outages, {fromMs, toMs, search, nowMs}) -> newest first.
 * Range keeps outages overlapping [fromMs,toMs]. Search is a
 * case-insensitive substring over id, transport, ISO start/end dates and
 * the words "ongoing"/"recovered".
 */
export function filterOutages(outages, options = {}) {
  const { fromMs, toMs, search, nowMs } = options;
  const needle = String(search ?? '').trim().toLowerCase();
  const list = Array.isArray(outages) ? outages : [];
  return list
    .filter((o) => o && num(o.startMs) !== null)
    .filter((o) => {
      if (fromMs === undefined && toMs === undefined) return true;
      return clippedDurationMs(o, fromMs ?? 0, toMs ?? Number.MAX_SAFE_INTEGER, nowMs) > 0
        || (num(o.startMs) >= (fromMs ?? 0) && num(o.startMs) <= (toMs ?? Number.MAX_SAFE_INTEGER));
    })
    .filter((o) => {
      if (!needle) return true;
      const hay = [
        o.id, o.transport,
        new Date(o.startMs).toISOString(),
        o.endMs ? new Date(o.endMs).toISOString() : 'ongoing',
        o.recovered ? 'recovered' : '',
        o.ongoing ? 'ongoing' : '',
      ].join(' ').toLowerCase();
      return hay.includes(needle);
    })
    .sort((a, b) => num(b.startMs) - num(a.startMs));
}
export const searchOutages = filterOutages;

/** Most recent outage (by start), or null. */
export function latestOutage(outages) {
  const list = (Array.isArray(outages) ? outages : []).filter((o) => o && num(o.startMs) !== null);
  if (!list.length) return null;
  return [...list].sort((a, b) => num(b.startMs) - num(a.startMs))[0];
}

/** Speed-test aggregates over download Mbps: {count, latest, avg, best}. */
export function speedStats(tests) {
  const list = (Array.isArray(tests) ? tests : [])
    .filter((tst) => tst && num(tst.downloadMbps) !== null)
    .sort((a, b) => (num(b.atMs) ?? 0) - (num(a.atMs) ?? 0));
  if (!list.length) return { count: 0, latest: null, avg: null, best: null, latestTest: null };
  const dls = list.map((tst) => num(tst.downloadMbps));
  return {
    count: list.length,
    latest: dls[0],
    avg: dls.reduce((a, b) => a + b, 0) / dls.length,
    best: Math.max(...dls),
    latestTest: list[0],
  };
}

/**
 * providerComparison(provider, tests)
 * provider: {name, subscribedMbps, ...} | null. tests: speed history.
 * -> {subscribedMbps, count, latest, avg, best,
 *     latestPct, avgPct, bestPct}  (pct = measured / subscribed * 100,
 *     null when either side is missing — never invented).
 */
export function providerComparison(provider, tests) {
  const subscribed = provider ? num(provider.subscribedMbps) : null;
  const stats = speedStats(tests);
  const pct = (v) => (subscribed !== null && subscribed > 0 && v !== null
    ? (v / subscribed) * 100 : null);
  return {
    subscribedMbps: subscribed,
    count: stats.count,
    latest: stats.latest,
    avg: stats.avg,
    best: stats.best,
    latestPct: pct(stats.latest),
    avgPct: pct(stats.avg),
    bestPct: pct(stats.best),
  };
}

/**
 * qualityVerdict({online, latencyMs, jitterMs, packetLossPct, rssiDbm})
 * -> 'excellent' | 'good' | 'fair' | 'poor' | 'offline'
 * Score from 100: latency >150ms -35 / >80 -20 / >40 -8;
 * jitter >30ms -20 / >15 -10; loss >5% -40 / >1% -20 / >0 -5;
 * signal <-80dBm -25 / <-70 -15 / <-60 -5.
 * >=90 excellent, >=75 good, >=50 fair, else poor. online===false -> offline.
 */
export function qualityVerdict(input = {}) {
  if (input.online === false) return 'offline';
  let score = 100;
  const latency = num(input.latencyMs);
  const jitter = num(input.jitterMs);
  const loss = num(input.packetLossPct);
  const rssi = num(input.rssiDbm);
  if (latency !== null) {
    if (latency > 150) score -= 35; else if (latency > 80) score -= 20;
    else if (latency > 40) score -= 8;
  }
  if (jitter !== null) {
    if (jitter > 30) score -= 20; else if (jitter > 15) score -= 10;
  }
  if (loss !== null) {
    if (loss > 5) score -= 40; else if (loss > 1) score -= 20;
    else if (loss > 0) score -= 5;
  }
  if (rssi !== null) {
    if (rssi < -80) score -= 25; else if (rssi < -70) score -= 15;
    else if (rssi < -60) score -= 5;
  }
  if (score >= 90) return 'excellent';
  if (score >= 75) return 'good';
  if (score >= 50) return 'fair';
  return 'poor';
}

/** Map RSSI dBm to {key, bars 0..4}. Null/invalid -> unknown, 0 bars. */
export function signalQuality(rssi) {
  const v = num(rssi);
  if (v === null) return { key: 'signalUnknown', bars: 0 };
  if (v >= -50) return { key: 'signalExcellent', bars: 4 };
  if (v >= -60) return { key: 'signalGood', bars: 3 };
  if (v >= -70) return { key: 'signalFair', bars: 2 };
  if (v >= -80) return { key: 'signalWeak', bars: 1 };
  return { key: 'signalVeryWeak', bars: 0 };
}

export function formatMbps(v) {
  const n = num(v);
  if (n === null) return '—';
  if (n >= 100) return n.toFixed(0);
  if (n >= 10) return n.toFixed(1);
  return n.toFixed(2);
}

export function formatMs(v) {
  const n = num(v);
  return n === null ? '—' : String(Math.round(n));
}

export function formatPct(v, digits = 1) {
  const n = num(v);
  return n === null ? '—' : n.toFixed(digits);
}

const DURATION_UNITS = {
  en: { d: 'd', h: 'h', m: 'm', s: 's' },
  fr: { d: 'j', h: 'h', m: 'min', s: 's' },
  ar: { d: 'ي', h: 'س', m: 'د', s: 'ث' },
  ary: { d: 'يوم', h: 'ساعة', m: 'دقيقة', s: 'ثانية' },
};

/**
 * formatDuration(ms, langOrUnits) — compact human duration.
 * langOrUnits: 'en'|'fr'|'ar'|'ary' or {d,h,m,s} unit labels.
 * 0 -> "0s", 45s -> "45s", 90s -> "1m 30s", 1h -> "1h",
 * 1h1m -> "1h 1m", 25h -> "1d 1h". Null/invalid -> "—".
 */
export function formatDuration(ms, langOrUnits = 'en') {
  const n = num(ms);
  if (n === null || n < 0) return '—';
  const units = (langOrUnits && typeof langOrUnits === 'object')
    ? { ...DURATION_UNITS.en, ...langOrUnits }
    : (DURATION_UNITS[langOrUnits] || DURATION_UNITS.en);
  const totalSec = Math.floor(n / 1000);
  const d = Math.floor(totalSec / 86400);
  const h = Math.floor((totalSec % 86400) / 3600);
  const m = Math.floor((totalSec % 3600) / 60);
  const s = totalSec % 60;
  const parts = [];
  if (d > 0) { parts.push(`${d}${units.d}`); if (h > 0) parts.push(`${h}${units.h}`); }
  else if (h > 0) { parts.push(`${h}${units.h}`); if (m > 0) parts.push(`${m}${units.m}`); }
  else if (m > 0) { parts.push(`${m}${units.m}`); if (s > 0 && m < 10) parts.push(`${s}${units.s}`); }
  else parts.push(`${s}${units.s}`);
  return parts.join(' ');
}

const LOCALES = { en: 'en-GB', fr: 'fr-FR', ar: 'ar', ary: 'ar-MA' };
export function localeForLang(lang) { return LOCALES[lang] || 'en-GB'; }

/** Locale-aware date+time; invalid input -> "—". */
export function formatDate(ms, lang = 'en', options) {
  const n = num(ms);
  if (n === null) return '—';
  try {
    return new Intl.DateTimeFormat(localeForLang(lang),
      options || { dateStyle: 'medium', timeStyle: 'short' }).format(new Date(n));
  } catch { return new Date(n).toISOString(); }
}

export function formatTime(ms, lang = 'en') {
  return formatDate(ms, lang, { hour: '2-digit', minute: '2-digit' });
}

/** Gauge fraction 0..1 on a log scale, max ~500 Mbps. */
export function gaugeFraction(mbps) {
  const n = num(mbps);
  if (n === null || n <= 0) return 0;
  return Math.min(1, Math.log10(1 + n) / Math.log10(501));
}
