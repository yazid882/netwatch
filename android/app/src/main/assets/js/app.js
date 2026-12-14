import { LANGUAGES, makeT, detectLang, dirForLang, isSupportedLang } from './i18n.js';
import { callNative, isNative, onNativeEvent } from './native.js';
import {
  statsForRange, bucketize, rangeForPreset, filterOutages, latestOutage,
  outageDurationMs, speedStats, providerComparison, qualityVerdict,
  signalQuality, formatMbps, formatMs, formatPct, formatDuration, formatDate,
  formatTime, gaugeFraction,
} from './logic.js';
import * as store from './store.js';

const el = (id) => document.getElementById(id);
const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => (
  { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

const hadLocalLang = !!store.getLang();
let lang = store.getLang();
if (!isSupportedLang(lang)) lang = detectLang(navigator.language);
let t = makeT(lang);
let theme = store.getTheme();
let currentScreen = 'dashboard';
let status = null;            // last getStatus / status event (null = unknown)
let todayOutages = [];
let recentOutages = [];       // last 30 days, for "latest outage"
let statsPeriod = 'day';
let statsOutages = [];
let speedTests = [];
let speedRunning = false;
let quality = null;
let historyFilter = '30d';
let historyOutages = [];
let provider = null;
let reportPeriod = '30d';
let settings = {
  intervalSec: 30, alertDisconnect: true, alertRecovery: true,
  alertLong: false, longThresholdMin: 10, dailySummary: false,
  weeklySummary: false, language: lang, premium: false,
};
let appInfo = null;
let pendingInterstitial = false;
let lastInterstitialAt = 0;
let confirmResolve = null;
let searchTimer = null;

const TAB_OF = {
  dashboard: 'dashboard', stats: 'stats', speed: 'speed', history: 'history',
  more: 'more', quality: 'more', provider: 'more', reports: 'more',
  assistant: 'more', settings: 'more', premium: 'more', privacy: 'more',
};
const LIMITATIONS = [
  'dashLimitation', 'statsLimitation', 'speedLimitation', 'qualityLimitation',
  'historyLimitation', 'providerLimitation', 'reportsLimitation',
];
const dur = (ms) => formatDuration(ms, lang);
// Dataset ids are strings; send numeric ids back to native as numbers.
const idValue = (v) => (/^-?\d+$/.test(String(v)) ? Number(v) : v);
const fmtDate = (ms) => formatDate(ms, lang);

// ---------- toast / confirm / errors ----------
let toastTimer = null;
function toast(msg) {
  const box = el('toast');
  box.textContent = msg;
  box.classList.remove('hidden');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => box.classList.add('hidden'), 3000);
}
function confirmDialog(msg) {
  el('confirmText').textContent = msg;
  el('confirmModal').classList.remove('hidden');
  return new Promise((resolve) => { confirmResolve = resolve; });
}
function closeConfirm(value) {
  el('confirmModal').classList.add('hidden');
  if (confirmResolve) { confirmResolve(value); confirmResolve = null; }
}
function errorToast(err) {
  if (err?.code === 'unavailable') toast(t('errorUnavailable'));
  else if (err?.code === 'timeout') toast(t('errorTimeout'));
  else if (err?.code === 'offline' || err?.code === 'no_network') toast(t('errorOffline'));
  else toast(t('errorGeneric'));
}

// ---------- language / theme ----------
function applyI18n() {
  document.documentElement.lang = lang === 'ary' ? 'ar-MA' : lang;
  document.documentElement.dir = dirForLang(lang);
  document.querySelectorAll('[data-i18n]').forEach((node) => {
    node.textContent = t(node.getAttribute('data-i18n'));
  });
  document.querySelectorAll('[data-i18n-placeholder]').forEach((node) => {
    node.setAttribute('placeholder', t(node.getAttribute('data-i18n-placeholder')));
  });
  renderLangOptions(); renderThemeOptions(); renderIntervalOptions();
  renderDashboard(); renderStats(); renderSpeedHistory(); renderQuality();
  renderHistory(); renderProvider(); renderReportIncludes();
  renderAssistant(); renderPremium(); renderPrivacy(); updateSpeedIdleLabel();
}
function setLang(code, syncNative = true) {
  if (!isSupportedLang(code)) return;
  lang = code; t = makeT(lang); store.setLang(lang);
  settings.language = lang;
  applyI18n();
  if (syncNative && isNative()) {
    callNative('saveSettings', { settings }, 15000).catch(() => {});
  }
}
function applyTheme() {
  const dark = theme === 'dark'
    || (theme === 'system' && window.matchMedia('(prefers-color-scheme: dark)').matches);
  document.documentElement.dataset.theme = dark ? 'dark' : 'light';
}
function setTheme(value) { theme = value; store.setTheme(value); applyTheme(); renderThemeOptions(); }

function langChips(containerId) {
  const box = el(containerId);
  box.innerHTML = LANGUAGES.map((l) =>
    `<button type="button" class="chip${l.code === lang ? ' on' : ''}" data-lang="${l.code}">${esc(t(l.labelKey))}</button>`).join('');
  box.querySelectorAll('[data-lang]').forEach((b) =>
    b.addEventListener('click', () => setLang(b.getAttribute('data-lang'))));
}
function renderLangOptions() { langChips('langOptions'); langChips('obLangOptions'); }
function renderThemeOptions() {
  const opts = [['light', 'themeLight'], ['dark', 'themeDark'], ['system', 'themeSystem']];
  el('themeOptions').innerHTML = opts.map(([v, k]) =>
    `<button type="button" class="chip${v === theme ? ' on' : ''}" data-theme-opt="${v}">${esc(t(k))}</button>`).join('');
  el('themeOptions').querySelectorAll('[data-theme-opt]').forEach((b) =>
    b.addEventListener('click', () => setTheme(b.getAttribute('data-theme-opt'))));
}
function renderIntervalOptions() {
  const opts = [[15, 'interval15'], [30, 'interval30'], [60, 'interval60']];
  el('intervalOptions').innerHTML = opts.map(([v, k]) =>
    `<button type="button" class="chip${v === settings.intervalSec ? ' on' : ''}" data-interval="${v}">${esc(t(k))}</button>`).join('');
  el('intervalOptions').querySelectorAll('[data-interval]').forEach((b) =>
    b.addEventListener('click', () => {
      settings.intervalSec = Number(b.getAttribute('data-interval'));
      renderIntervalOptions(); saveSettings();
    }));
}

// ---------- navigation + interstitial ----------
function navigate(screen) {
  if (!TAB_OF[screen]) return;
  const changed = screen !== currentScreen;
  currentScreen = screen;
  document.querySelectorAll('.screen').forEach((s) => s.classList.remove('active'));
  document.querySelector(`#screen-${screen}`)?.classList.add('active');
  document.querySelectorAll('.tab').forEach((tab) =>
    tab.classList.toggle('active', tab.getAttribute('data-tab') === TAB_OF[screen]));
  window.scrollTo(0, 0);
  if (screen === 'dashboard') refreshDashboard();
  if (screen === 'stats') loadStats();
  if (screen === 'speed') loadSpeedHistory();
  if (screen === 'history') loadHistory();
  if (screen === 'provider') loadProvider();
  if (screen === 'assistant') { renderAssistant(); refreshStatus(); }
  // Interstitial only after a completed speed test / report, on navigation,
  // at most once per 3 minutes, never for premium, never mid-test.
  if (changed && pendingInterstitial && !speedRunning && isNative() && !settings.premium
      && Date.now() - lastInterstitialAt >= 3 * 60 * 1000) {
    pendingInterstitial = false;
    lastInterstitialAt = Date.now();
    callNative('showInterstitial', {}, 10000).catch(() => {});
  }
}

// ---------- status helpers ----------
function stateLabel(state) {
  const map = {
    online: 'stateOnline', offline: 'stateOffline',
    wifi_no_internet: 'stateWifiNoInternet', no_network: 'stateNoNetwork',
    unknown: 'stateUnknown',
  };
  return t(map[state] || 'stateUnknown');
}
function transportLabel(transport) {
  const map = {
    wifi: 'transportWifi', cellular: 'transportCellular',
    ethernet: 'transportEthernet', none: 'transportNone', unknown: 'transportUnknown',
  };
  return t(map[transport] || 'transportUnknown');
}
function statusHeadline() {
  if (!isNative()) return { title: t('openInApp'), sub: t('stateUnknown'), dot: '' };
  if (!status) return { title: t('stateUnknown'), sub: t('loading'), dot: '' };
  if (status.state === 'online' || status.online === true) {
    return { title: t('internetWorking'), sub: t('stableConnection'), dot: 'on' };
  }
  if (status.state === 'wifi_no_internet') {
    return { title: t('stateWifiNoInternet'), sub: t('internetCut'), dot: 'warn' };
  }
  if (status.state === 'offline' || status.state === 'no_network' || status.online === false) {
    return { title: t('internetCut'), sub: stateLabel(status.state), dot: 'off' };
  }
  return { title: t('stateUnknown'), sub: t('neverChecked'), dot: '' };
}
async function refreshStatus() {
  if (!isNative()) { renderDashboard(); renderAssistant(); return; }
  try { status = await callNative('getStatus', {}, 15000); } catch { /* keep last */ }
  renderDashboard(); renderAssistant();
}
async function loadOutages(fromMs, toMs, search = '') {
  const data = await callNative('getOutages', { fromMs, toMs, search }, 30000);
  return Array.isArray(data?.outages) ? data.outages : [];
}

// ---------- dashboard ----------
async function refreshDashboard() {
  LIMITATIONS.forEach((id) => el(id).classList.toggle('hidden', isNative()));
  renderDashboard();
  if (!isNative()) return;
  await refreshStatus();
  const now = Date.now();
  const { fromMs } = rangeForPreset('day', now);
  try {
    // 30 days so "latest outage" is meaningful even on a quiet day.
    recentOutages = await loadOutages(now - 30 * 24 * 3600 * 1000, now);
    todayOutages = recentOutages.filter((o) => (o.endMs ?? now) >= fromMs && o.startMs <= now);
    renderDashboard();
  } catch { /* keep last rendered values */ }
}
function renderDashboard() {
  const head = statusHeadline();
  el('dashStatusTitle').textContent = head.title;
  el('dashStatusSub').textContent = head.sub;
  el('dashStatusDot').className = `status-dot ${head.dot}`;
  const monitoring = !!status?.monitoring;
  el('dashMonitoringState').textContent = !isNative() || !status
    ? '—'
    : `${monitoring ? t('monitoringOn') : t('monitoringOff')}${
      monitoring && status.monitoringSince
        ? ` · ${t('monitoringSince')} ${fmtDate(status.monitoringSince)}` : ''}`;
  el('dashTransport').textContent = status ? transportLabel(status.transport) : '—';
  el('dashSsid').textContent = status?.ssid
    ? `${status.ssid}${status.band ? ` · ${status.band}` : ''}` : '';
  el('dashLastCheck').textContent = status?.lastCheckAt
    ? fmtDate(status.lastCheckAt) : t('neverChecked');
  const toggle = el('btnMonitorToggle');
  el('monitorToggleLabel').textContent = monitoring ? t('stopMonitoring') : t('startMonitoring');
  toggle.classList.toggle('stop', monitoring);
  toggle.classList.toggle('primary', !monitoring);
  el('dashMonitorHint').classList.toggle('hidden', monitoring);

  if (!isNative()) {
    el('dashOutagesToday').textContent = '—';
    el('dashDowntimeToday').textContent = '—';
    el('dashUptimeToday').textContent = '—';
    el('dashLatestOutage').textContent = '—';
    el('dashLatestSub').textContent = '';
    return;
  }
  const now = Date.now();
  const { fromMs, toMs } = rangeForPreset('day', now);
  const monitoredSince = status?.monitoringSince ?? null;
  const stats = statsForRange(todayOutages, fromMs, toMs,
    monitoredSince === null ? fromMs : monitoredSince, now);
  el('dashOutagesToday').textContent = String(stats.count);
  el('dashDowntimeToday').textContent = dur(stats.totalDowntimeMs);
  el('dashUptimeToday').textContent = monitoredSince === null || stats.uptimePct === null
    ? '—' : `${formatPct(stats.uptimePct)}%`;
  const latest = latestOutage(recentOutages.length ? recentOutages : todayOutages);
  if (!latest) {
    el('dashLatestOutage').textContent = t('noOutageYet');
    el('dashLatestSub').textContent = '';
  } else if (latest.ongoing || latest.endMs === null) {
    el('dashLatestOutage').textContent = t('ongoingOutage');
    el('dashLatestSub').textContent =
      `${t('startedAt')} ${fmtDate(latest.startMs)} · ${dur(outageDurationMs(latest, now))}`;
  } else {
    el('dashLatestOutage').textContent = fmtDate(latest.startMs);
    el('dashLatestSub').textContent =
      `${t('outageDurationLabel')}: ${dur(outageDurationMs(latest, now))} · ${transportLabel(latest.transport)}`;
  }
}
async function toggleMonitoring() {
  if (!isNative()) { toast(t('errorUnavailable')); return; }
  const btn = el('btnMonitorToggle');
  btn.disabled = true;
  try {
    if (status?.monitoring) {
      status = await callNative('stopMonitoring', {}, 30000);
      toast(t('toastMonitoringStopped'));
    } else {
      // Alerts need notification permission; denial does not block monitoring.
      await callNative('requestPermissions', { kind: 'notifications' }, 30000)
        .catch(() => null);
      status = await callNative('startMonitoring', {}, 30000);
      toast(t('toastMonitoringStarted'));
    }
    await refreshDashboard();
  } catch (err) { errorToast(err); }
  btn.disabled = false;
}

// ---------- statistics ----------
async function loadStats() {
  renderStats();
  if (!isNative()) return;
  const now = Date.now();
  const { fromMs, toMs } = rangeForPreset(statsPeriod, now);
  try {
    statsOutages = await loadOutages(fromMs, toMs);
    if (!status) await refreshStatus();
    renderStats();
  } catch (err) { errorToast(err); }
}
function renderStats() {
  document.querySelectorAll('[data-stats-period]').forEach((b) =>
    b.classList.toggle('on', b.getAttribute('data-stats-period') === statsPeriod));
  const now = Date.now();
  const { fromMs, toMs } = rangeForPreset(statsPeriod, now);
  if (!isNative()) {
    ['statScore', 'statCount', 'statDowntime', 'statAvg', 'statLongest', 'statUptime']
      .forEach((id) => { el(id).textContent = '—'; });
    el('statsChart').innerHTML = '';
    el('statsEmpty').classList.add('hidden');
    return;
  }
  const since = status?.monitoringSince ?? fromMs;
  const stats = statsForRange(statsOutages, fromMs, toMs, since, now);
  // Never monitored and nothing recorded: uptime/score are unknown, not 100.
  const neverMonitored = !!status && !status.monitoring
    && !status.monitoringSince && stats.count === 0;
  el('statScore').textContent = neverMonitored || stats.stabilityScore === null
    ? '—' : formatPct(stats.stabilityScore, stats.stabilityScore % 1 ? 1 : 0);
  el('statCount').textContent = String(stats.count);
  el('statDowntime').textContent = dur(stats.totalDowntimeMs);
  el('statAvg').textContent = stats.avgMs === null ? '—' : dur(stats.avgMs);
  el('statLongest').textContent = stats.count ? dur(stats.longestMs) : '—';
  el('statUptime').textContent = neverMonitored || stats.uptimePct === null
    ? '—' : `${formatPct(stats.uptimePct)}%`;
  el('statsEmpty').classList.toggle('hidden', stats.count > 0);
  renderChart(fromMs, toMs, now);
}
function renderChart(fromMs, toMs, now) {
  const bucketCount = statsPeriod === 'day' ? 24 : statsPeriod === 'week' ? 7 : 30;
  const buckets = bucketize(statsOutages, fromMs, toMs, bucketCount, now);
  const max = Math.max(...buckets.map((b) => b.downtimeMs), 1);
  const W = 640; const H = 190; const padB = 26; const padT = 12;
  const slot = W / buckets.length;
  const barW = Math.max(3, slot * 0.62);
  const labelEvery = statsPeriod === 'day' ? 4 : statsPeriod === 'month' ? 5 : 1;
  const bars = buckets.map((b, i) => {
    const h = Math.max(b.downtimeMs > 0 ? 3 : 0, ((H - padB - padT) * b.downtimeMs) / max);
    const x = i * slot + (slot - barW) / 2;
    const y = H - padB - h;
    const hot = b.downtimeMs >= 30 * 60 * 1000 ? ' hot' : '';
    const label = i % labelEvery === 0
      ? `<text x="${(i * slot + slot / 2).toFixed(1)}" y="${H - 8}" text-anchor="middle">${
        esc(statsPeriod === 'day'
          ? formatTime(b.startMs, lang)
          : formatDate(b.startMs, lang, { day: 'numeric', month: 'numeric' }))}</text>`
      : '';
    return `<rect class="bar${hot}" x="${x.toFixed(1)}" y="${y.toFixed(1)}" width="${barW.toFixed(1)}" height="${h.toFixed(1)}" rx="3"><title>${esc(t('chartDowntime'))}: ${esc(dur(b.downtimeMs))} · ${b.count}</title></rect>${label}`;
  }).join('');
  el('statsChart').innerHTML =
    `<svg class="chart" viewBox="0 0 ${W} ${H}" role="img" aria-label="${esc(t('chartTitle'))}">`
    + `<line class="axis" x1="0" y1="${H - padB}" x2="${W}" y2="${H - padB}"/>${bars}</svg>`;
}

// ---------- speed ----------
function setGauge(mbps) {
  const frac = gaugeFraction(mbps);
  const arcLen = 267; // approx length of the semicircle path
  const arc = el('gaugeArc');
  arc.style.strokeDasharray = String(arcLen);
  arc.style.strokeDashoffset = String(arcLen * (1 - frac));
  el('gaugeNeedle').style.transform = `rotate(${-90 + frac * 180}deg)`;
  el('gaugeValue').textContent = formatMbps(mbps ?? 0);
}
function updateSpeedIdleLabel() {
  if (!speedRunning) {
    el('speedPhase').textContent = isNative() ? t('speedReady') : t('openInApp');
    el('btnSpeedStartLabel').textContent = speedTests.length ? t('repeatTest') : t('startTest');
  }
}
async function loadSpeedHistory() {
  renderSpeedHistory();
  if (!isNative()) return;
  try {
    const data = await callNative('getSpeedHistory', {}, 30000);
    speedTests = Array.isArray(data?.tests) ? data.tests : [];
    renderSpeedHistory(); renderProvider();
  } catch { /* keep last */ }
}
function renderSpeedHistory() {
  const list = [...speedTests].sort((a, b) => (b.atMs || 0) - (a.atMs || 0));
  el('speedHistoryEmpty').classList.toggle('hidden', list.length > 0);
  el('btnClearSpeed').classList.toggle('hidden', list.length === 0);
  el('speedHistoryList').innerHTML = list.map((test) => `
    <div class="history-item">
      <div class="history-main">
        <strong>${esc(formatMbps(test.downloadMbps))} ${esc(t('mbps'))}</strong>
        <small>${esc(t('upload'))} ${esc(formatMbps(test.uploadMbps))} ${esc(t('mbps'))} · ${esc(t('ping'))} ${esc(formatMs(test.pingMs))} ${esc(t('ms'))} · ${esc(t('jitter'))} ${esc(formatMs(test.jitterMs))} ${esc(t('ms'))}</small>
        <small>${esc(fmtDate(test.atMs))}</small>
      </div>
      <button type="button" class="del-btn" data-delete-test="${esc(test.id)}" aria-label="${esc(t('delete'))}"><svg class="ic"><use href="#i-trash"/></svg></button>
    </div>`).join('');
  el('speedHistoryList').querySelectorAll('[data-delete-test]').forEach((b) =>
    b.addEventListener('click', async () => {
      if (!(await confirmDialog(t('deleteTestConfirm')))) return;
      try {
        await callNative('deleteSpeedTest', { id: idValue(b.getAttribute('data-delete-test')) }, 30000);
        toast(t('toastDeleted')); await loadSpeedHistory();
      } catch (err) { errorToast(err); }
    }));
  const stats = speedStats(speedTests);
  const parts = [];
  if (stats.count >= 2 && stats.avg) {
    parts.push(t('compareLatestAvg', { pct: formatPct((stats.latest / stats.avg) * 100, 0) }));
  }
  if (stats.count >= 2 && stats.best) {
    parts.push(t('compareLatestBest', { pct: formatPct((stats.latest / stats.best) * 100, 0) }));
  }
  el('speedCompare').textContent = parts.join(' ');
  updateSpeedIdleLabel();
}
function showSpeedResult(result) {
  el('speedResults').classList.remove('hidden');
  el('resDl').textContent = formatMbps(result.downloadMbps);
  el('resUl').textContent = formatMbps(result.uploadMbps);
  el('resPing').textContent = formatMs(result.pingMs);
  el('resJitter').textContent = formatMs(result.jitterMs);
  el('resDate').textContent = result.atMs ? fmtDate(result.atMs) : '';
  setGauge(result.downloadMbps);
}
async function runSpeedTest() {
  if (!isNative()) { toast(t('errorUnavailable')); return; }
  if (speedRunning) return;
  speedRunning = true;
  el('btnSpeedStart').classList.add('hidden');
  el('btnSpeedCancel').classList.remove('hidden');
  el('speedProgressWrap').classList.remove('hidden');
  el('speedProgressBar').style.width = '0%';
  el('speedError').classList.add('hidden');
  el('speedPhase').textContent = t('speedRunning');
  setGauge(0);
  try {
    const result = await callNative('speedTest', {}, 0); // progress via events
    el('speedPhase').textContent = t('phaseDone');
    showSpeedResult(result);
    pendingInterstitial = true;
    await loadSpeedHistory();
  } catch (err) {
    if (err?.code === 'cancelled') {
      el('speedPhase').textContent = t('testCancelled');
    } else {
      el('speedPhase').textContent = t('phaseIdle');
      const box = el('speedError');
      box.textContent = err?.code === 'offline' || err?.code === 'no_network'
        ? t('errorOffline') : t('testFailed');
      box.classList.remove('hidden');
    }
  }
  speedRunning = false;
  el('btnSpeedStart').classList.remove('hidden');
  el('btnSpeedCancel').classList.add('hidden');
  el('speedProgressWrap').classList.add('hidden');
  updateSpeedIdleLabel();
}
function onSpeedEvent(event) {
  if (!speedRunning) return;
  const phases = {
    ping: 'phasePing', download: 'phaseDownload', upload: 'phaseUpload', done: 'phaseDone',
  };
  if (phases[event.phase]) el('speedPhase').textContent = t(phases[event.phase]);
  if (Number.isFinite(Number(event.progress))) {
    el('speedProgressBar').style.width = `${Math.min(100, Math.max(0, Number(event.progress) * (Number(event.progress) <= 1 ? 100 : 1)))}%`;
  }
  if (Number.isFinite(Number(event.currentMbps))) setGauge(Number(event.currentMbps));
}

// ---------- quality ----------
function renderQuality() {
  if (!quality) {
    el('qualityVerdict').textContent = '—';
    el('qualityVerdict').className = 'verdict';
    el('qualityVerdictDesc').textContent = '';
    el('qualityResults').classList.add('hidden');
    return;
  }
  const verdict = qualityVerdict(quality);
  const cap = verdict[0].toUpperCase() + verdict.slice(1);
  el('qualityVerdict').textContent = t(`verdict${cap}`);
  el('qualityVerdict').className = `verdict ${verdict}`;
  el('qualityVerdictDesc').textContent = t(`verdictDesc${cap}`);
  el('qualityEmpty').classList.add('hidden');
  el('qualityResults').classList.remove('hidden');
  el('qAvailability').textContent = quality.online ? t('available') : t('unavailable');
  el('qLatency').textContent = quality.latencyMs == null ? '—' : `${formatMs(quality.latencyMs)} ${t('ms')}`;
  el('qJitter').textContent = quality.jitterMs == null ? '—' : `${formatMs(quality.jitterMs)} ${t('ms')}`;
  el('qLoss').textContent = quality.packetLossPct == null ? '—' : `${formatPct(quality.packetLossPct)}%`;
  const sig = signalQuality(quality.rssiDbm);
  el('qSignal').textContent = quality.rssiDbm == null
    ? t(sig.key) : `${t(sig.key)} (${Math.round(quality.rssiDbm)} dBm)`;
  el('qTransport').textContent = transportLabel(quality.transport);
  el('qSsid').textContent = quality.ssid || '—';
  el('qBand').textContent = quality.band || '—';
}
async function runQuality() {
  if (!isNative()) { toast(t('errorUnavailable')); return; }
  el('btnRunQuality').disabled = true;
  el('qualityProgress').classList.remove('hidden');
  el('qualityVerdict').textContent = t('qualityRunning');
  try {
    quality = await callNative('qualityCheck', {}, 60000);
    renderQuality();
  } catch (err) { errorToast(err); renderQuality(); }
  el('qualityProgress').classList.add('hidden');
  el('btnRunQuality').disabled = false;
}

// ---------- history ----------
async function loadHistory() {
  renderHistory();
  if (!isNative()) return;
  const now = Date.now();
  const { fromMs, toMs } = rangeForPreset(historyFilter, now);
  const search = el('historySearch').value.trim();
  try {
    const outages = await loadOutages(fromMs, toMs, search);
    // Client-side filter as a safety net for search semantics.
    historyOutages = filterOutages(outages, { fromMs, toMs, search, nowMs: now });
    renderHistory();
  } catch (err) { errorToast(err); }
}
function renderHistory() {
  document.querySelectorAll('[data-history-filter]').forEach((b) =>
    b.classList.toggle('on', b.getAttribute('data-history-filter') === historyFilter));
  const now = Date.now();
  el('historyEmpty').classList.toggle('hidden', historyOutages.length > 0 || !isNative());
  el('historyList').innerHTML = historyOutages.map((o) => {
    const ongoing = o.ongoing || o.endMs === null;
    return `
    <div class="history-item outage-item">
      <div class="outage-main">
        <strong>${esc(fmtDate(o.startMs))}</strong>
        <span class="pill ${ongoing ? 'red' : 'ok'}">${esc(ongoing ? t('ongoing') : t('recovered'))}</span>
        <small>${esc(t('outageDurationLabel'))}: ${esc(dur(outageDurationMs(o, now)))}</small>
        <small>${esc(t('startedAt'))} ${esc(fmtDate(o.startMs))}${ongoing ? '' : ` · ${esc(t('endedAt'))} ${esc(fmtDate(o.endMs))}`}</small>
        <small>${esc(t('transportLabel'))}: ${esc(transportLabel(o.transport))}</small>
      </div>
      <button type="button" class="del-btn" data-delete-outage="${esc(o.id)}" aria-label="${esc(t('delete'))}"><svg class="ic"><use href="#i-trash"/></svg></button>
    </div>`;
  }).join('');
  el('historyList').querySelectorAll('[data-delete-outage]').forEach((b) =>
    b.addEventListener('click', async () => {
      if (!(await confirmDialog(t('deleteOutageConfirm')))) return;
      try {
        await callNative('deleteOutage', { id: idValue(b.getAttribute('data-delete-outage')) }, 30000);
        toast(t('toastDeleted'));
        await loadHistory(); refreshDashboard();
      } catch (err) { errorToast(err); }
    }));
}
async function clearHistoryFlow() {
  if (!isNative()) { toast(t('errorUnavailable')); return; }
  if (!(await confirmDialog(t('clearHistoryConfirm')))) return;
  try {
    await callNative('clearHistory', {}, 30000);
    historyOutages = []; todayOutages = []; statsOutages = []; recentOutages = [];
    toast(t('toastCleared'));
    renderHistory(); renderStats(); refreshDashboard();
  } catch (err) { errorToast(err); }
}
async function exportFlow(format) {
  if (!isNative()) { toast(t('errorUnavailable')); return; }
  try {
    const data = await callNative('exportData', { format }, 60000);
    toast(t('exportDone', { file: data?.fileName || format.toUpperCase() }));
  } catch { toast(t('exportFailed')); }
}

// ---------- provider ----------
async function loadProvider() {
  renderProvider();
  if (!isNative()) return;
  try {
    const [provData] = await Promise.all([
      callNative('getProvider', {}, 30000),
      speedTests.length ? Promise.resolve() : loadSpeedHistory(),
    ]);
    provider = provData?.provider || null;
    fillProviderForm();
    renderProvider();
  } catch { /* keep last */ }
}
function fillProviderForm() {
  el('provName').value = provider?.name || '';
  el('provSpeed').value = provider?.subscribedMbps ?? '';
  el('provPrice').value = provider?.priceMonthly ?? '';
  el('provCurrency').value = provider?.currency || 'MAD';
  el('provType').value = provider?.type || 'fiber';
  el('btnDeleteProvider').classList.toggle('hidden', !provider);
}
function renderProvider() {
  el('btnDeleteProvider').classList.toggle('hidden', !provider);
  const cmp = providerComparison(provider, speedTests);
  el('noProviderMsg').classList.toggle('hidden', !!provider);
  if (!provider) { el('provCompareBody').innerHTML = ''; return; }
  const row = (labelKey, value, pct) => `
    <div><dt>${esc(t(labelKey))}</dt><dd>${value === null ? '—'
      : `${esc(formatMbps(value))} ${esc(t('mbps'))}${pct === null ? ''
        : ` · ${esc(t('percentOfAdvertised', { pct: formatPct(pct, 0) }))}`}`}</dd></div>`;
  el('provCompareBody').innerHTML = `<dl class="kv">
    <div><dt>${esc(t('providerName'))}</dt><dd>${esc(provider.name || '—')}</dd></div>
    <div><dt>${esc(t('subscribedSpeed'))}</dt><dd>${esc(formatMbps(cmp.subscribedMbps))} ${esc(t('mbps'))}</dd></div>
    ${provider.priceMonthly != null
      ? `<div><dt>${esc(t('priceMonthly'))}</dt><dd>${esc(provider.priceMonthly)} ${esc(provider.currency || '')}</dd></div>` : ''}
    ${row('measuredLatest', cmp.latest, cmp.latestPct)}
    ${row('measuredAvg', cmp.avg, cmp.avgPct)}
    ${row('measuredBest', cmp.best, cmp.bestPct)}
  </dl>`;
}
async function saveProviderFlow(event) {
  event.preventDefault();
  if (!isNative()) { toast(t('errorUnavailable')); return; }
  const name = el('provName').value.trim();
  const subscribedMbps = Number(el('provSpeed').value);
  if (!name || !Number.isFinite(subscribedMbps) || subscribedMbps <= 0) {
    toast(t('fillProviderFields')); return;
  }
  const priceRaw = el('provPrice').value;
  const next = {
    name, subscribedMbps,
    priceMonthly: priceRaw === '' ? null : Number(priceRaw),
    currency: el('provCurrency').value,
    type: el('provType').value,
  };
  try {
    await callNative('saveProvider', { provider: next }, 30000);
    provider = next;
    toast(t('providerSaved'));
    fillProviderForm(); renderProvider();
  } catch (err) { errorToast(err); }
}
async function deleteProviderFlow() {
  if (!(await confirmDialog(t('deleteProviderConfirm')))) return;
  try {
    await callNative('deleteProvider', {}, 30000);
    provider = null;
    toast(t('providerDeleted'));
    fillProviderForm(); renderProvider();
  } catch (err) { errorToast(err); }
}

// ---------- reports ----------
function renderReportIncludes() {
  document.querySelectorAll('[data-report-period]').forEach((b) =>
    b.classList.toggle('on', b.getAttribute('data-report-period') === reportPeriod));
  el('reportIncludesList').innerHTML = t('reportIncludes').split('|')
    .map((item) => `<li>${esc(item)}</li>`).join('');
}
async function generateReport() {
  if (!isNative()) { toast(t('errorUnavailable')); return; }
  const btn = el('btnGeneratePdf');
  btn.disabled = true;
  el('reportStatus').textContent = t('generatingReport');
  try {
    const { fromMs, toMs } = rangeForPreset(reportPeriod, Date.now());
    const data = await callNative('generatePdfReport', { fromMs, toMs, lang }, 120000);
    el('reportStatus').textContent = t('reportDone', { file: data?.fileName || 'PDF' });
    pendingInterstitial = true;
  } catch {
    el('reportStatus').textContent = t('reportFailed');
  }
  btn.disabled = false;
}

// ---------- assistant ----------
const GUIDES = [
  'guideDisconnected', 'guideHighPing', 'guideFrequent',
  'guideSlow', 'guideWifiNoInternet', 'guideDns',
];
function renderAssistant() {
  const head = statusHeadline();
  el('assistantStatus').textContent = head.title;
  el('assistantSub').textContent = status
    ? `${transportLabel(status.transport)}${status.ssid ? ` · ${status.ssid}` : ''} · ${status.monitoring ? t('monitoringOn') : t('monitoringOff')}`
    : head.sub;
  el('assistantDot').className = `status-dot ${head.dot}`;
  el('assistantList').innerHTML = GUIDES.map((key) => `
    <div class="list-item acc">
      <button type="button" class="acc-head" data-guide="${key}">
        <svg class="ic blue"><use href="#i-help"/></svg><span>${esc(t(key))}</span>
        <svg class="ic chev"><use href="#i-chevron"/></svg>
      </button>
      <div class="acc-body"><ol>${t(`${key}Steps`).split('|')
        .map((step) => `<li>${esc(step)}</li>`).join('')}</ol></div>
    </div>`).join('');
  el('assistantList').querySelectorAll('[data-guide]').forEach((headBtn) =>
    headBtn.addEventListener('click', () =>
      headBtn.closest('.acc')?.classList.toggle('open')));
}

// ---------- settings ----------
function renderSettings() {
  el('setAlertDisconnect').checked = !!settings.alertDisconnect;
  el('setAlertRecovery').checked = !!settings.alertRecovery;
  el('setAlertLong').checked = !!settings.alertLong;
  el('setDailySummary').checked = !!settings.dailySummary;
  el('setWeeklySummary').checked = !!settings.weeklySummary;
  el('longThresholdInput').value = settings.longThresholdMin ?? 10;
  renderIntervalOptions();
  el('aboutVersion').textContent = appInfo
    ? `${appInfo.versionName} (${appInfo.versionCode})` : '—';
}
async function saveSettings() {
  settings.language = lang;
  if (!isNative()) return;
  try {
    await callNative('saveSettings', { settings }, 15000);
    toast(t('settingsSaved'));
  } catch (err) { errorToast(err); }
}
async function loadSettings() {
  if (!isNative()) { renderSettings(); return; }
  try {
    const data = await callNative('getSettings', {}, 15000);
    if (data?.settings) {
      settings = { ...settings, ...data.settings };
      // A language chosen on this device wins; otherwise adopt native's.
      if (!hadLocalLang && isSupportedLang(settings.language) && settings.language !== lang) {
        setLang(settings.language, false);
      } else if (settings.language !== lang) {
        settings.language = lang;
        callNative('saveSettings', { settings }, 15000).catch(() => {});
      }
    }
  } catch { /* keep defaults */ }
  try { appInfo = await callNative('appInfo', {}, 15000); } catch { appInfo = null; }
  renderSettings(); renderPremium();
}
async function requestPermission(kind) {
  if (!isNative()) { toast(t('errorUnavailable')); return; }
  try {
    const data = await callNative('requestPermissions', { kind }, 30000);
    toast(data?.granted ? t('permissionGranted') : t('permissionDenied'));
    if (kind === 'wifi') refreshStatus();
  } catch (err) { errorToast(err); }
}

// ---------- premium / privacy ----------
function renderPremium() {
  el('premiumBenefitsList').innerHTML = t('premiumBenefits').split('|')
    .map((item) => `<li>${esc(item)}</li>`).join('');
  el('premiumActiveBanner').classList.toggle('hidden', !settings.premium);
}
function renderPrivacy() {
  el('privacyBody').innerHTML = t('privacyBody').split('|')
    .map((para) => `<p>${esc(para)}</p>`).join('');
}

// ---------- onboarding ----------
let obStep = 1;
function showObStep(step) {
  obStep = step;
  [1, 2, 3, 4].forEach((n) =>
    el(`obStep${n}`).classList.toggle('hidden', n !== step));
  el('obDots').querySelectorAll('i').forEach((dot, i) =>
    dot.classList.toggle('on', i === step - 1));
}
function finishOnboarding() {
  store.setOnboarded();
  el('onboarding').classList.add('hidden');
}

// ---------- events ----------
function bindEvents() {
  document.querySelectorAll('.tab').forEach((tab) =>
    tab.addEventListener('click', () => navigate(tab.getAttribute('data-tab'))));
  document.querySelectorAll('[data-back-to]').forEach((b) =>
    b.addEventListener('click', () => navigate(b.getAttribute('data-back-to'))));

  el('btnHeaderPremium').addEventListener('click', () => navigate('premium'));
  el('btnDashRefresh').addEventListener('click', refreshDashboard);
  el('btnMonitorToggle').addEventListener('click', toggleMonitoring);
  el('btnDashStats').addEventListener('click', () => navigate('stats'));
  el('btnDashSpeed').addEventListener('click', () => navigate('speed'));
  el('btnDashHistory').addEventListener('click', () => navigate('history'));
  el('btnDashQuality').addEventListener('click', () => navigate('quality'));

  document.querySelectorAll('[data-stats-period]').forEach((b) =>
    b.addEventListener('click', () => {
      statsPeriod = b.getAttribute('data-stats-period'); loadStats();
    }));

  el('btnSpeedStart').addEventListener('click', runSpeedTest);
  el('btnSpeedCancel').addEventListener('click', () => {
    callNative('cancelSpeedTest', {}, 10000).catch(() => {});
  });
  el('btnClearSpeed').addEventListener('click', async () => {
    if (!(await confirmDialog(t('clearSpeedConfirm')))) return;
    try {
      await callNative('clearSpeedHistory', {}, 30000);
      speedTests = []; toast(t('toastCleared'));
      renderSpeedHistory(); renderProvider();
    } catch (err) { errorToast(err); }
  });

  el('btnRunQuality').addEventListener('click', runQuality);

  document.querySelectorAll('[data-history-filter]').forEach((b) =>
    b.addEventListener('click', () => {
      historyFilter = b.getAttribute('data-history-filter'); loadHistory();
    }));
  el('historySearch').addEventListener('input', () => {
    clearTimeout(searchTimer);
    searchTimer = setTimeout(loadHistory, 350);
  });
  el('btnExportJson').addEventListener('click', () => exportFlow('json'));
  el('btnExportCsv').addEventListener('click', () => exportFlow('csv'));
  el('btnClearHistory').addEventListener('click', clearHistoryFlow);

  el('providerForm').addEventListener('submit', saveProviderFlow);
  el('btnDeleteProvider').addEventListener('click', deleteProviderFlow);

  document.querySelectorAll('[data-report-period]').forEach((b) =>
    b.addEventListener('click', () => {
      reportPeriod = b.getAttribute('data-report-period'); renderReportIncludes();
    }));
  el('btnGeneratePdf').addEventListener('click', generateReport);

  el('btnMoreStats').addEventListener('click', () => navigate('stats'));
  el('btnMoreQuality').addEventListener('click', () => navigate('quality'));
  el('btnMoreProvider').addEventListener('click', () => navigate('provider'));
  el('btnMoreReports').addEventListener('click', () => navigate('reports'));
  el('btnMoreAssistant').addEventListener('click', () => navigate('assistant'));
  el('btnMorePremium').addEventListener('click', () => navigate('premium'));
  el('btnMoreSettings').addEventListener('click', () => navigate('settings'));
  el('btnMorePrivacy').addEventListener('click', () => navigate('privacy'));

  const toggleBind = (id, key) => el(id).addEventListener('change', (e) => {
    settings[key] = e.target.checked; saveSettings();
  });
  toggleBind('setAlertDisconnect', 'alertDisconnect');
  toggleBind('setAlertRecovery', 'alertRecovery');
  toggleBind('setAlertLong', 'alertLong');
  toggleBind('setDailySummary', 'dailySummary');
  toggleBind('setWeeklySummary', 'weeklySummary');
  el('longThresholdInput').addEventListener('change', (e) => {
    const value = Math.max(1, Math.round(Number(e.target.value) || 10));
    settings.longThresholdMin = value;
    e.target.value = value;
    saveSettings();
  });
  el('btnPermNotifications').addEventListener('click', () => requestPermission('notifications'));
  el('btnPermWifi').addEventListener('click', () => requestPermission('wifi'));
  el('btnWifiSettings').addEventListener('click', () => {
    if (!isNative()) { toast(t('errorUnavailable')); return; }
    callNative('openWifiSettings', {}, 10000).catch(errorToast);
  });
  el('btnAppSettings').addEventListener('click', () => {
    if (!isNative()) { toast(t('errorUnavailable')); return; }
    callNative('openAppSettings', {}, 10000).catch(errorToast);
  });
  el('btnSettingsExportJson').addEventListener('click', () => exportFlow('json'));
  el('btnSettingsExportCsv').addEventListener('click', () => exportFlow('csv'));
  el('btnSettingsClear').addEventListener('click', clearHistoryFlow);
  el('btnSettingsPrivacy').addEventListener('click', () => navigate('privacy'));

  el('btnPremium').addEventListener('click', () => toast(t('premiumNote')));

  el('btnConfirmYes').addEventListener('click', () => closeConfirm(true));
  el('btnConfirmNo').addEventListener('click', () => closeConfirm(false));

  el('btnObNext1').addEventListener('click', () => showObStep(2));
  el('btnObNext2').addEventListener('click', () => showObStep(3));
  el('btnObNext3').addEventListener('click', () => showObStep(4));
  el('btnObSkip').addEventListener('click', finishOnboarding);
  el('btnObLater').addEventListener('click', finishOnboarding);
  el('btnObStart').addEventListener('click', async () => {
    finishOnboarding();
    if (isNative() && !status?.monitoring) await toggleMonitoring();
    else if (!isNative()) toast(t('errorUnavailable'));
  });

  window.matchMedia('(prefers-color-scheme: dark)')
    .addEventListener('change', () => { if (theme === 'system') applyTheme(); });

  onNativeEvent((event) => {
    if (event.type === 'status') {
      status = { ...(status || {}), ...event };
      delete status.type;
      renderDashboard(); renderAssistant();
    } else if (event.type === 'speed') {
      onSpeedEvent(event);
    }
  });
}

// ---------- init ----------
applyTheme();
bindEvents();
applyI18n();
setGauge(0);
LIMITATIONS.forEach((id) => el(id).classList.toggle('hidden', isNative()));
if (!store.isOnboarded()) {
  el('onboarding').classList.remove('hidden');
  showObStep(1);
}
loadSettings();
refreshDashboard();
