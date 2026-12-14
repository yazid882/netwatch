// localStorage persistence: language + theme + onboarding flag only.
// All monitoring data (outages, speed tests, provider, settings) lives on
// the native side; nothing is seeded or faked here.
const KEYS = {
  lang: 'nw_lang', theme: 'nw_theme', onboarded: 'nw_onboarded',
};
const memory = new Map();

function storage() {
  try {
    if (typeof localStorage !== 'undefined') return localStorage;
  } catch { /* blocked */ }
  return null;
}
function get(key) {
  const s = storage();
  if (s) { try { return s.getItem(key); } catch { return memory.get(key) ?? null; } }
  return memory.get(key) ?? null;
}
function set(key, value) {
  memory.set(key, value);
  const s = storage();
  if (s) { try { s.setItem(key, value); } catch { /* quota/blocked: memory only */ } }
}

export function getLang() { return get(KEYS.lang); }
export function setLang(v) { set(KEYS.lang, v); }
export function getTheme() { return get(KEYS.theme) || 'system'; }
export function setTheme(v) { set(KEYS.theme, v); }
export function isOnboarded() { return get(KEYS.onboarded) === '1'; }
export function setOnboarded() { set(KEYS.onboarded, '1'); }
