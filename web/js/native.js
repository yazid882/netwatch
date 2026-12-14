// Native bridge wrapper — exact contract with the Android side.
// Kotlin: window.NetWatchNative.call(action, paramsJsonString, callbackId)
// Replies: window.__nwCallback(callbackId, jsonString)
//   json = {ok:true, data:...} | {ok:false, error:"CODE", message:"..."}
// Events:  window.__nwEvent(jsonString)
//   e.g. {type:"status", ...status} | {type:"speed", phase, progress, currentMbps}
//
// When the bridge is absent (desktop preview) callNative rejects with
// {code:'unavailable'} — it never fakes data. The UI shows an honest
// "open in the Android app" state for native-only actions.

const pending = new Map();
const listeners = new Set();
let seq = 0;

export function isNative() {
  return typeof window !== 'undefined'
    && !!window.NetWatchNative
    && typeof window.NetWatchNative.call === 'function';
}

function parseMaybe(value) {
  if (typeof value === 'string') {
    try { return JSON.parse(value); } catch { return { raw: value }; }
  }
  return value;
}

if (typeof window !== 'undefined') {
  window.__nwCallback = (callbackId, jsonString) => {
    const entry = pending.get(String(callbackId));
    if (!entry) return;
    pending.delete(String(callbackId));
    clearTimeout(entry.timer);
    const payload = parseMaybe(jsonString);
    if (payload && payload.ok === false) {
      const err = new Error(payload.message || payload.error || 'Native error');
      err.code = payload.error || 'native_error';
      entry.reject(err);
    } else if (payload && payload.ok === true) {
      entry.resolve(payload.data ?? {});
    } else {
      // Tolerate a bare data object without the ok envelope.
      entry.resolve(payload ?? {});
    }
  };
  window.__nwEvent = (payload) => {
    const event = parseMaybe(payload);
    if (!event || typeof event !== 'object') return;
    listeners.forEach((fn) => { try { fn(event); } catch { /* listener error */ } });
  };
}

/** Subscribe to unsolicited native events. Returns unsubscribe fn. */
export function onNativeEvent(fn) {
  listeners.add(fn);
  return () => listeners.delete(fn);
}

/**
 * callNative(action, params, timeoutMs) -> Promise<data>
 * Rejects with {code:'unavailable'} when the bridge is absent,
 * {code:'timeout'} after timeoutMs (default 30s; pass 0 to disable),
 * or the native error code from {ok:false, error, message}.
 */
export function callNative(action, params = {}, timeoutMs = 30000) {
  if (!isNative()) {
    const err = new Error('Native bridge unavailable');
    err.code = 'unavailable';
    return Promise.reject(err);
  }
  const callbackId = `nw-${Date.now()}-${++seq}`;
  return new Promise((resolve, reject) => {
    let timer = null;
    if (timeoutMs > 0) {
      timer = setTimeout(() => {
        pending.delete(callbackId);
        const err = new Error(`Native call timed out: ${action}`);
        err.code = 'timeout';
        reject(err);
      }, timeoutMs);
    }
    pending.set(callbackId, { resolve, reject, timer });
    try {
      window.NetWatchNative.call(action, JSON.stringify(params ?? {}), callbackId);
    } catch (e) {
      pending.delete(callbackId);
      if (timer) clearTimeout(timer);
      const err = new Error(e?.message || 'Native call failed');
      err.code = 'native_error';
      reject(err);
    }
  });
}
