import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

import {
  statsForRange, uptimePct, stabilityScore, bucketize, rangeForPreset,
  startOfDayMs, filterOutages, latestOutage, outageDurationMs,
  clippedDurationMs, speedStats, providerComparison, qualityVerdict,
  signalQuality, formatDuration, formatDate, formatMbps, gaugeFraction,
} from '../web/js/logic.js';
import { translations, LANGUAGES, makeT, detectLang, dirForLang } from '../web/js/i18n.js';

const MIN = 60 * 1000;
const HOUR = 60 * MIN;
const DAY = 24 * HOUR;
// Fixed local noon so day-boundary math is timezone-safe.
const NOON = new Date(2026, 11, 14, 12, 0, 0, 0).getTime();
const MIDNIGHT = startOfDayMs(NOON);

const outage = (id, startMs, endMs, extra = {}) => ({
  id, startMs, endMs,
  durationMs: endMs === null ? 0 : endMs - startMs,
  transport: 'wifi', recovered: endMs !== null, ongoing: endMs === null,
  ...extra,
});

// ---------- statsForRange: day / week / month ----------
test('day stats: count, downtime, avg, longest, uptime', () => {
  const outages = [
    outage(1, MIDNIGHT + 1 * HOUR, MIDNIGHT + 1 * HOUR + 10 * MIN),
    outage(2, MIDNIGHT + 3 * HOUR, MIDNIGHT + 3 * HOUR + 30 * MIN),
    outage(3, MIDNIGHT - 2 * HOUR, MIDNIGHT - 1 * HOUR), // yesterday, excluded
  ];
  const s = statsForRange(outages, MIDNIGHT, NOON, MIDNIGHT, NOON);
  assert.equal(s.count, 2);
  assert.equal(s.totalDowntimeMs, 40 * MIN);
  assert.equal(s.avgMs, 20 * MIN);
  assert.equal(s.longestMs, 30 * MIN);
  assert.equal(s.monitoredMs, 12 * HOUR);
  assert.ok(Math.abs(s.uptimePct - (1 - 40 * MIN / (12 * HOUR)) * 100) < 1e-9);
  assert.ok(s.stabilityScore < 100 && s.stabilityScore > 0);
});

test('week and month ranges include older outages', () => {
  const outages = [
    outage(1, NOON - 6 * DAY, NOON - 6 * DAY + HOUR),
    outage(2, NOON - 20 * DAY, NOON - 20 * DAY + 2 * HOUR),
    outage(3, NOON - 40 * DAY, NOON - 40 * DAY + 3 * HOUR),
  ];
  const week = rangeForPreset('week', NOON);
  const month = rangeForPreset('month', NOON);
  assert.equal(statsForRange(outages, week.fromMs, week.toMs, week.fromMs, NOON).count, 1);
  const m = statsForRange(outages, month.fromMs, month.toMs, month.fromMs, NOON);
  assert.equal(m.count, 2);
  assert.equal(m.totalDowntimeMs, 3 * HOUR);
  assert.equal(m.longestMs, 2 * HOUR);
});

test('rangeForPreset day starts at local midnight; all starts at epoch', () => {
  assert.equal(rangeForPreset('day', NOON).fromMs, MIDNIGHT);
  assert.equal(rangeForPreset('today', NOON).toMs, NOON);
  assert.equal(rangeForPreset('all', NOON).fromMs, 0);
  assert.equal(rangeForPreset('90d', NOON).fromMs, NOON - 90 * DAY);
});

// ---------- ongoing + clipping + midnight crossing ----------
test('ongoing outage counts up to now', () => {
  const outages = [outage(1, NOON - 15 * MIN, null)];
  const s = statsForRange(outages, MIDNIGHT, NOON, MIDNIGHT, NOON);
  assert.equal(s.count, 1);
  assert.equal(s.ongoingCount, 1);
  assert.equal(s.totalDowntimeMs, 15 * MIN);
  assert.equal(outageDurationMs(outages[0], NOON), 15 * MIN);
});

test('midnight-crossing outage is split between the two days', () => {
  // 23:30 yesterday -> 00:30 today.
  const o = outage(1, MIDNIGHT - 30 * MIN, MIDNIGHT + 30 * MIN);
  const yesterday = statsForRange([o], MIDNIGHT - DAY, MIDNIGHT, MIDNIGHT - DAY, NOON);
  const today = statsForRange([o], MIDNIGHT, NOON, MIDNIGHT, NOON);
  assert.equal(yesterday.totalDowntimeMs, 30 * MIN);
  assert.equal(today.totalDowntimeMs, 30 * MIN);
  assert.equal(yesterday.count, 1);
  assert.equal(today.count, 1);
  assert.equal(clippedDurationMs(o, MIDNIGHT, NOON, NOON), 30 * MIN);
});

test('outage clipped by monitoring start and by range end', () => {
  const o = outage(1, MIDNIGHT, MIDNIGHT + 2 * HOUR);
  // Monitoring only started 1h into the outage.
  const s = statsForRange([o], MIDNIGHT, NOON, MIDNIGHT + HOUR, NOON);
  assert.equal(s.totalDowntimeMs, HOUR);
  assert.equal(s.monitoredMs, 11 * HOUR);
  // Range ending mid-outage clips the tail.
  const s2 = statsForRange([o], MIDNIGHT, MIDNIGHT + 30 * MIN, MIDNIGHT, NOON);
  assert.equal(s2.totalDowntimeMs, 30 * MIN);
});

test('empty and invalid inputs never invent numbers', () => {
  const s = statsForRange([], MIDNIGHT, NOON, MIDNIGHT, NOON);
  assert.equal(s.count, 0);
  assert.equal(s.totalDowntimeMs, 0);
  assert.equal(s.avgMs, null);
  assert.equal(s.longestMs, 0);
  assert.equal(s.uptimePct, 100);
  assert.equal(s.stabilityScore, 100);
  assert.equal(statsForRange(null, MIDNIGHT, NOON, MIDNIGHT, NOON).count, 0);
  assert.equal(statsForRange([null, {}, outage(1, NaN, NaN)], MIDNIGHT, NOON, MIDNIGHT, NOON).count, 0);
  // Nothing monitored -> uptime/score unknown (null), not 100.
  const none = statsForRange([], NOON, NOON, NOON, NOON);
  assert.equal(none.monitoredMs, 0);
  assert.equal(none.uptimePct, null);
  assert.equal(none.stabilityScore, null);
});

// ---------- uptime / stability ----------
test('uptimePct bounds and null cases', () => {
  assert.equal(uptimePct(0, DAY), 100);
  assert.equal(uptimePct(DAY, DAY), 0);
  assert.equal(uptimePct(2 * DAY, DAY), 0); // clamped
  assert.equal(uptimePct(HOUR, 0), null);
  assert.equal(uptimePct(null, DAY), null);
  assert.ok(Math.abs(uptimePct(DAY / 4, DAY) - 75) < 1e-9);
});

test('stabilityScore bounds: perfect, mild, catastrophic', () => {
  assert.equal(stabilityScore({ count: 0, totalDowntimeMs: 0, longestMs: 0, monitoredMs: DAY }), 100);
  const mild = stabilityScore({ count: 1, totalDowntimeMs: 5 * MIN, longestMs: 5 * MIN, monitoredMs: DAY });
  assert.ok(mild > 90 && mild < 100, `mild=${mild}`);
  const bad = stabilityScore({ count: 50, totalDowntimeMs: DAY / 2, longestMs: 6 * HOUR, monitoredMs: DAY });
  assert.ok(bad >= 0 && bad < 20, `bad=${bad}`);
  const worst = stabilityScore({ count: 500, totalDowntimeMs: DAY, longestMs: DAY, monitoredMs: DAY });
  assert.equal(worst, 0);
  assert.equal(stabilityScore({ count: 3, totalDowntimeMs: HOUR, longestMs: HOUR, monitoredMs: 0 }), null);
  // More outages at equal downtime => lower or equal score.
  const few = stabilityScore({ count: 2, totalDowntimeMs: HOUR, longestMs: 30 * MIN, monitoredMs: DAY });
  const many = stabilityScore({ count: 12, totalDowntimeMs: HOUR, longestMs: 5 * MIN, monitoredMs: DAY });
  assert.ok(many < few);
});

// ---------- bucketize ----------
test('bucketize splits downtime across hourly and daily buckets', () => {
  const o = outage(1, MIDNIGHT + 30 * MIN, MIDNIGHT + 90 * MIN); // 00:30-01:30
  const hours = bucketize([o], MIDNIGHT, MIDNIGHT + DAY, 24, NOON);
  assert.equal(hours.length, 24);
  assert.equal(hours[0].downtimeMs, 30 * MIN);
  assert.equal(hours[1].downtimeMs, 30 * MIN);
  assert.equal(hours[2].downtimeMs, 0);
  assert.equal(hours[0].count, 1);
  assert.equal(hours.reduce((a, b) => a + b.downtimeMs, 0), HOUR);

  const week = bucketize([o], MIDNIGHT - 6 * DAY, MIDNIGHT + DAY, 7, NOON);
  assert.equal(week.length, 7);
  assert.equal(week[6].downtimeMs, HOUR);
  assert.equal(bucketize([o], MIDNIGHT, MIDNIGHT + DAY, { bucketMs: HOUR }, NOON).length, 24);
  assert.deepEqual(bucketize([o], NOON, NOON, 24, NOON), []);
  // Ongoing outage fills buckets up to now.
  const live = bucketize([outage(2, NOON - 30 * MIN, null)], MIDNIGHT, MIDNIGHT + DAY, 24, NOON);
  assert.equal(live[11].downtimeMs, 30 * MIN);
});

// ---------- filter / search / latest ----------
test('filterOutages by range and search text, newest first', () => {
  const outages = [
    outage(1, NOON - 10 * DAY, NOON - 10 * DAY + MIN, { transport: 'cellular' }),
    outage(2, NOON - 2 * HOUR, NOON - HOUR),
    outage(3, NOON - 30 * MIN, null),
  ];
  const week = filterOutages(outages, { fromMs: NOON - 7 * DAY, toMs: NOON, nowMs: NOON });
  assert.deepEqual(week.map((o) => o.id), [3, 2]);
  assert.deepEqual(
    filterOutages(outages, { search: 'CELLULAR', nowMs: NOON }).map((o) => o.id), [1]);
  assert.deepEqual(
    filterOutages(outages, { search: 'ongoing', nowMs: NOON }).map((o) => o.id), [3]);
  assert.deepEqual(
    filterOutages(outages, { search: 'recovered', nowMs: NOON }).map((o) => o.id), [2, 1]);
  assert.equal(filterOutages(outages, { search: 'no-such-thing', nowMs: NOON }).length, 0);
  assert.equal(latestOutage(outages).id, 3);
  assert.equal(latestOutage([]), null);
});

// ---------- provider comparison ----------
test('providerComparison percentages of advertised speed', () => {
  const tests = [
    { id: 1, atMs: NOON - DAY, downloadMbps: 80 },
    { id: 2, atMs: NOON, downloadMbps: 50 },
    { id: 3, atMs: NOON - 2 * DAY, downloadMbps: 20 },
  ];
  const cmp = providerComparison({ name: 'X', subscribedMbps: 100 }, tests);
  assert.equal(cmp.latest, 50);
  assert.equal(cmp.best, 80);
  assert.equal(cmp.avg, 50);
  assert.equal(cmp.latestPct, 50);
  assert.equal(cmp.bestPct, 80);
  assert.equal(cmp.avgPct, 50);
  // Over-delivery is reported as-is (>100%), neutrally.
  assert.equal(providerComparison({ subscribedMbps: 50 }, tests).bestPct, 160);
  // Missing provider / tests -> nulls, never invented.
  const none = providerComparison(null, tests);
  assert.equal(none.subscribedMbps, null);
  assert.equal(none.latestPct, null);
  const noTests = providerComparison({ subscribedMbps: 100 }, []);
  assert.equal(noTests.count, 0);
  assert.equal(noTests.latest, null);
  assert.equal(noTests.avgPct, null);
  assert.equal(providerComparison({ subscribedMbps: 0 }, tests).latestPct, null);
});

test('speedStats latest/avg/best', () => {
  const s = speedStats([
    { atMs: 1, downloadMbps: 10 }, { atMs: 3, downloadMbps: 30 }, { atMs: 2, downloadMbps: 20 },
  ]);
  assert.deepEqual([s.count, s.latest, s.avg, s.best], [3, 30, 20, 30]);
  assert.equal(speedStats([]).latest, null);
  assert.equal(speedStats(null).count, 0);
});

// ---------- quality verdict thresholds ----------
test('qualityVerdict thresholds', () => {
  assert.equal(qualityVerdict({ online: false, latencyMs: 5 }), 'offline');
  assert.equal(qualityVerdict({ online: true, latencyMs: 10, jitterMs: 2, packetLossPct: 0, rssiDbm: -45 }), 'excellent');
  assert.equal(qualityVerdict({ online: true, latencyMs: 90, jitterMs: 5, packetLossPct: 0, rssiDbm: -55 }), 'good');
  assert.equal(qualityVerdict({ online: true, latencyMs: 100, jitterMs: 20, packetLossPct: 0.5, rssiDbm: -65 }), 'fair');
  assert.equal(qualityVerdict({ online: true, latencyMs: 300, jitterMs: 50, packetLossPct: 10, rssiDbm: -85 }), 'poor');
  // Boundary: latency just over 150 alone drops to fair/poor territory.
  assert.equal(qualityVerdict({ online: true, latencyMs: 151 }), 'fair');
  assert.equal(qualityVerdict({ online: true, latencyMs: 40 }), 'excellent');
  assert.equal(qualityVerdict({ online: true }), 'excellent'); // no bad signals
  assert.equal(signalQuality(-50).key, 'signalExcellent');
  assert.equal(signalQuality(-51).bars, 3);
  assert.equal(signalQuality(null).key, 'signalUnknown');
});

// ---------- formatting ----------
test('formatDuration across scales and languages', () => {
  assert.equal(formatDuration(0), '0s');
  assert.equal(formatDuration(45 * 1000), '45s');
  assert.equal(formatDuration(90 * 1000), '1m 30s');
  assert.equal(formatDuration(15 * MIN), '15m');
  assert.equal(formatDuration(HOUR), '1h');
  assert.equal(formatDuration(HOUR + MIN), '1h 1m');
  assert.equal(formatDuration(25 * HOUR), '1d 1h');
  assert.equal(formatDuration(null), '—');
  assert.equal(formatDuration(-5), '—');
  assert.equal(formatDuration(2 * HOUR, 'fr'), '2h');
  assert.ok(formatDuration(2 * HOUR, 'ary').includes('ساعة'));
  assert.equal(formatDuration(HOUR, { h: 'hr' }), '1hr');
});

test('formatDate / formatMbps / gaugeFraction', () => {
  assert.notEqual(formatDate(NOON, 'en'), '—');
  assert.notEqual(formatDate(NOON, 'ary'), '—');
  assert.equal(formatDate(null), '—');
  assert.equal(formatDate('junk'), '—');
  assert.equal(formatMbps(123.4), '123');
  assert.equal(formatMbps(12.34), '12.3');
  assert.equal(formatMbps(1.234), '1.23');
  assert.equal(formatMbps(null), '—');
  assert.equal(gaugeFraction(0), 0);
  assert.ok(gaugeFraction(500) > 0.99);
  assert.ok(gaugeFraction(10) < gaugeFraction(100));
});

// ---------- i18n parity + Darija phrases ----------
test('i18n: four complete languages with identical key sets', () => {
  assert.deepEqual(LANGUAGES.map((l) => l.code), ['en', 'fr', 'ar', 'ary']);
  const enKeys = Object.keys(translations.en).sort();
  assert.ok(enKeys.length >= 250, `only ${enKeys.length} keys`);
  for (const code of ['fr', 'ar', 'ary']) {
    assert.deepEqual(Object.keys(translations[code]).sort(), enKeys, `${code} key parity`);
  }
  for (const code of Object.keys(translations)) {
    for (const [key, value] of Object.entries(translations[code])) {
      assert.equal(typeof value, 'string', `${code}.${key} is a string`);
      assert.ok(value.trim().length > 0, `${code}.${key} is not empty`);
    }
  }
  // Pipe-lists have the same number of items in every language.
  for (const key of Object.keys(translations.en)) {
    const counts = Object.values(translations).map((d) => d[key].split('|').length);
    assert.ok(counts.every((c) => c === counts[0]), `${key} list parity: ${counts}`);
  }
});

test('i18n: required Moroccan Darija phrases present verbatim', () => {
  const phrases = [
    'بدا المراقبة', 'وقف المراقبة', 'الإنترنت خدام', 'تقطع الإنترنت',
    'رجع الإنترنت', 'شحال دام انقطاع الإنترنت', 'مجموع وقت الانقطاع',
    'سجل الاتصالات', 'سرعة الإنترنت', 'صايب التقرير', 'الاتصال مستقر',
  ];
  const aryText = Object.values(translations.ary).join('\n');
  for (const phrase of phrases) assert.ok(aryText.includes(phrase), `missing: ${phrase}`);
  assert.equal(translations.ary.startMonitoring, 'بدا المراقبة');
  assert.equal(translations.ary.stopMonitoring, 'وقف المراقبة');
  assert.equal(translations.ary.generatePdf, 'صايب التقرير');
});

test('i18n helpers: detect, direction, placeholders', () => {
  assert.equal(detectLang('ar-MA'), 'ary');
  assert.equal(detectLang('fr-FR'), 'fr');
  assert.equal(detectLang('ar-EG'), 'ar');
  assert.equal(detectLang('de-DE'), 'en');
  assert.equal(dirForLang('ary'), 'rtl');
  assert.equal(dirForLang('ar'), 'rtl');
  assert.equal(dirForLang('en'), 'ltr');
  const t = makeT('en');
  assert.equal(t('exportDone', { file: 'x.json' }), 'Exported: x.json');
  assert.equal(t('noSuchKey'), 'noSuchKey');
});

// ---------- static wiring checks ----------
const here = dirname(fileURLToPath(import.meta.url));
const indexHtml = readFileSync(join(here, '..', 'web', 'index.html'), 'utf8');
const appJs = readFileSync(join(here, '..', 'web', 'js', 'app.js'), 'utf8');

test('static: every data-i18n key in index.html exists in all languages', () => {
  const keys = [...indexHtml.matchAll(/data-i18n(?:-placeholder)?="([^"]+)"/g)].map((m) => m[1]);
  assert.ok(keys.length > 100);
  for (const key of new Set(keys)) {
    for (const code of Object.keys(translations)) {
      assert.ok(key in translations[code], `${key} missing in ${code}`);
    }
  }
});

test('static: every literal el()/getElementById id in app.js exists in index.html', () => {
  const ids = new Set([...indexHtml.matchAll(/ id="([^"]+)"/g)].map((m) => m[1]));
  const used = [
    ...appJs.matchAll(/\bel\('([^']+)'\)/g),
    ...appJs.matchAll(/getElementById\('([^']+)'\)/g),
  ].map((m) => m[1]);
  assert.ok(used.length > 60, `only ${used.length} id lookups found`);
  for (const id of new Set(used)) assert.ok(ids.has(id), `id #${id} not in index.html`);
  // Dynamic ids: screens, tabs, onboarding steps.
  for (const screen of ['dashboard', 'stats', 'speed', 'quality', 'history', 'provider',
    'reports', 'assistant', 'more', 'settings', 'premium', 'privacy']) {
    assert.ok(ids.has(`screen-${screen}`), `screen-${screen} missing`);
  }
  for (const n of [1, 2, 3, 4]) assert.ok(ids.has(`obStep${n}`), `obStep${n} missing`);
});

test('static: bridge contract actions are the ones app.js calls', () => {
  const called = new Set([...appJs.matchAll(/callNative\('([^']+)'/g)].map((m) => m[1]));
  const contract = new Set([
    'getStatus', 'startMonitoring', 'stopMonitoring', 'getOutages', 'deleteOutage',
    'clearHistory', 'getSpeedHistory', 'deleteSpeedTest', 'clearSpeedHistory',
    'speedTest', 'cancelSpeedTest', 'qualityCheck', 'getProvider', 'saveProvider',
    'deleteProvider', 'generatePdfReport', 'exportData', 'getSettings',
    'saveSettings', 'requestPermissions', 'copyText', 'openWifiSettings',
    'openAppSettings', 'showInterstitial', 'appInfo',
  ]);
  for (const action of called) assert.ok(contract.has(action), `unknown action ${action}`);
  for (const required of ['getStatus', 'startMonitoring', 'stopMonitoring', 'getOutages',
    'speedTest', 'qualityCheck', 'generatePdfReport', 'exportData', 'getSettings',
    'saveSettings', 'requestPermissions']) {
    assert.ok(called.has(required), `app.js never calls ${required}`);
  }
});
