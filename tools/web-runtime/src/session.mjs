import get from 'lodash/get.js';
import has from 'lodash/has.js';
import set from 'lodash/set.js';
import unset from 'lodash/unset.js';
import toPath from 'lodash/toPath.js';

const clone = value => JSON.parse(JSON.stringify(value));

export function isTailDelta(history, delta) {
  return !delta.order && delta.messages?.length === 1 && history.length > 0 &&
    delta.messages[0].turnId === history.at(-1).turnId;
}

// Publish a new array, preserving both the old view and the identities of unchanged rows.
// The coordinator clones each new payload separately for its committed and optimistic views.
export function applyMessageDelta(history, delta, copy = message => message) {
  if (!delta.messages?.length && !delta.order) return history;
  if (isTailDelta(history, delta)) {
    const next = history.slice();
    next[next.length - 1] = copy(delta.messages[0]);
    return next;
  }
  const messages = new Map(history.map(message => [message.turnId, message]));
  for (const message of delta.messages ?? []) messages.set(message.turnId, copy(message));
  return (delta.order ?? history.map(message => message.turnId)).map(id => {
    if (!messages.has(id)) throw new Error('Missing message in author delta');
    return messages.get(id);
  });
}

// A selection packet shares the receiver's own items. Shell, committed state and optimistic
// state each keep their separate copy, and a late packet cannot undo a newer write receipt.
export function applyPresetSelection(library, changes, selection) {
  if (!selection || changes.presetLibrary) return changes;
  if (!library) throw new Error('Missing initial preset library');
  const { version, activeId } = selection;
  if (version <= library.version) return changes;
  if (!Object.hasOwn(library.items, activeId)) throw new Error('Unknown preset selection');
  return { ...changes, presetLibrary: { ...library, version, activeId } };
}

/** One author session: live objects and callbacks never pass through JSON or the native bridge. */
export function createSession(initial) {
  let base = clone(initial), state = clone(initial), failed = null, queue = Promise.resolve();
  let appReadyArgs, candidates;
  const pending = [], owners = new Set(), listeners = new Map(), globals = {}, globalOwners = new Map(), waiters = [];
  // A page can retire itself by selecting a different swipe. Keep the receipt in the
  // conversation's realm until the native operation has returned its committed revision.
  const receipts = new Map();
  const check = owner => { if (failed) throw failed; if (owner && !owner.active) throw new Error('Runtime disposed'); };
  function changed() {
    for (const owner of owners) {
      try { owner.changed?.(state); } catch (error) { owner.notify('error', error.message); }
    }
  }
  function rebuild() { state = clone(base); for (const item of pending) if (item.owner.active) item.project?.(state); changed(); }
  function receive(next) {
    const previous = base.presetLibrary;
    base = clone(next);
    if (previous && previous.version > base.presetLibrary?.version) base.presetLibrary = previous;
    accept(() => rebuild());
  }
  // The shell already knows which messages changed. Keep unchanged historical payloads local
  // instead of serializing and cloning them again on every draft or streaming notification.
  function receiveDelta(delta) {
    function apply(current) {
      const changes = applyPresetSelection(current.presetLibrary, clone(delta.changes ?? {}), delta.presetSelection);
      if (changes.presetLibrary?.version < base.presetLibrary?.version) delete changes.presetLibrary;
      return { ...current, ...changes, messages: applyMessageDelta(current.messages, delta, clone) };
    }
    const nextBase = apply(base), nextState = pending.length ? null : apply(state);
    base = nextBase;
    accept(() => {
      if (nextState && !pending.length) { state = nextState; changed(); } else rebuild();
    }, delta);
  }
  function accept(update, delta) {
    // Invalidate a retired candidate before replaying optimistic writes onto the new one.
    if (!delta || delta.order || delta.messages?.length) {
      if (!delta || delta.order) candidates = null;
      else if (candidates) for (const message of delta.messages) {
        if (candidates.has(message.turnId)) candidates.set(message.turnId, message.variantId);
      }
      for (const owner of [...owners]) if (owner.actor.variantId) {
        candidates ??= new Map(base.messages.map(message => [message.turnId, message.variantId]));
        if (candidates.get(owner.actor.turnId) !== owner.actor.variantId) dispose(owner);
      }
    }
    update();
    for (const waiter of [...waiters]) if (has(globals, waiter.name) || (waiter.name === 'Mvu' && state.mvu)) {
      waiters.splice(waiters.indexOf(waiter), 1); bind(waiter.owner, waiter.name); waiter.resolve();
    }
  }
  function bind(owner, name) {
    if (!has(globals, name)) return;
    const path = toPath(name), key = path.pop();
    for (const installed of owner.targets) {
      let target = installed;
      for (const segment of path) {
        if (!target[segment] || typeof target[segment] !== 'object') target[segment] = {};
        target = target[segment];
      }
      Object.defineProperty(target, key, { configurable: true, get: () => get(globals, name), set: value => initialize(owner, name, value) });
    }
  }
  function initialize(owner, name, value) {
    check(owner);
    if (typeof name !== 'string' || !name.length) throw new Error('Invalid global name');
    set(globals, name, value); globalOwners.set(name, owner);
    for (const target of owners) bind(target, name);
    for (const waiter of [...waiters]) if (waiter.name === name) {
      waiters.splice(waiters.indexOf(waiter), 1); waiter.resolve();
    }
    emit('global_' + name + '_initialized', []).catch(error => owner.notify('error', error.message));
  }
  function remove(owner, name, fn) {
    listeners.set(name, (listeners.get(name) ?? []).filter(item => item.owner !== owner || (fn && item.fn !== fn)));
  }
  function on(owner, name, fn, once = false, position) {
    check(owner);
    if (name === undefined && typeof fn === 'function') {
      console.debug('Cannot listen to an undefined Tavern event');
      return { stop() {} };
    }
    if (typeof name !== 'string' || typeof fn !== 'function') throw new Error('Invalid event listener');
    const list = listeners.get(name) ?? [];
    let item = list.find(value => value.owner === owner && value.fn === fn);
    if (!item) item = { owner, fn, once };
    else if (!position) return { stop: () => remove(owner, name, fn) };
    const next = list.filter(value => value !== item);
    position === 'first' ? next.unshift(item) : next.push(item); listeners.set(name, next);
    if (name === 'app_ready' && appReadyArgs && ready(name, item)) {
      try { item.fn(...appReadyArgs)?.catch?.(error => owner.notify('error', error.message)); }
      catch (error) { owner.notify('error', error.message); }
    }
    return { stop: () => remove(owner, name, fn) };
  }
  function ready(name, item) {
    if (!item.owner.active || !(listeners.get(name) ?? []).includes(item)) return false;
    if (item.once) remove(item.owner, name, item.fn);
    return true;
  }
  async function emit(name, args) {
    check();
    if (name === 'app_ready') appReadyArgs = args;
    for (const item of [...(listeners.get(name) ?? [])]) if (ready(name, item)) {
      try {
        const result = item.fn(...args);
        if (item.once) result?.catch?.(error => item.owner.notify('error', error.message));
        else await Promise.race([result, item.owner.closed]);
      } catch (error) { item.owner.notify('error', error.message); }
    }
  }
  function emitSync(name, args) {
    check();
    if (name === 'app_ready') appReadyArgs = args;
    for (const item of [...(listeners.get(name) ?? [])]) if (ready(name, item)) {
      try {
        const result = item.fn(...args);
        if (result?.then) result.catch(error => item.owner.notify('error', error.message));
      } catch (error) { item.owner.notify('error', error.message); }
    }
  }
  function dispose(owner) {
    if (!owner.active) return;
    owner.active = false;
    owner.cancelEvents();
    owner.onDispose?.(); owner.onDispose = null; owner.onStop = null;
    for (const name of listeners.keys()) remove(owner, name);
    for (const [name, provider] of globalOwners) if (provider === owner) { unset(globals, name); globalOwners.delete(name); }
    for (const waiter of [...waiters]) if (waiter.owner === owner) { waiters.splice(waiters.indexOf(waiter), 1); waiter.reject(new Error('Runtime disposed')); }
    owners.delete(owner); owner.targets.clear(); owner.changed = null;
    // Retiring a preset can close many frames. Only discarded writes need a rollback.
    const pendingCount = pending.length;
    for (let index = pending.length - 1; index >= 0; index--) if (pending[index].owner === owner) pending.splice(index, 1);
    if (pending.length !== pendingCount) rebuild();
  }
  function stop(error) {
    if (failed) return;
    failed = error instanceof Error ? error : new Error(String(error)); pending.length = 0; state = clone(base);
    for (const receipt of receipts.values()) receipt.reject(failed);
    receipts.clear();
    listeners.clear();
    for (const waiter of waiters.splice(0)) waiter.reject(failed);
    changed();
    for (const owner of owners) {
      owner.cancelEvents();
      owner.onStop?.(failed);
      owner.notify('error', '宿主操作未完成，当前程序已停止：' + failed.message);
    }
  }
  const session = {
    get state() { return state; }, get revision() { return base.revision; }, receive, receiveDelta, emit, emitSync, stop,
    attach(notify = () => {}, actor = {}) {
      check();
      let cancelEvents;
      const closed = new Promise(resolve => { cancelEvents = resolve; });
      const owner = { id: actor.id, actor, active: true, notify, targets: new Set(), changed: null, closed, cancelEvents };
      owners.add(owner); return owner;
    },
    request(token, id, send) {
      return new Promise((resolve, reject) => {
        const key = token + ':' + id;
        receipts.set(key, { token, id, resolve, reject });
        try { send(); } catch (error) { receipts.delete(key); reject(error); }
      });
    },
    completeRequest({ token, id, result, error }) {
      const key = token + ':' + id, receipt = receipts.get(key);
      if (!receipt) return;
      receipts.delete(key);
      if (error) receipt.reject(new Error(error)); else receipt.resolve(result);
    },
    disposeFrame(id, accepted = []) {
      for (const [key, receipt] of receipts) if (receipt.token === id && !accepted.includes(receipt.id)) {
        receipts.delete(key); receipt.reject(new Error('Runtime disposed'));
      }
      for (const owner of [...owners]) if (owner.id === id) dispose(owner);
    },
    destroy() { for (const owner of [...owners]) dispose(owner); stop(new Error('Session disposed')); },
    install(owner, target) { check(owner); owner.targets.add(target); for (const name of globalOwners.keys()) bind(owner, name); },
    observe(owner, callback) { check(owner); owner.changed = callback; callback(state); },
    initialize, on, remove, dispose,
    clear(owner, fn) { for (const name of listeners.keys()) remove(owner, name, fn); },
    wait(owner, name) {
      check(owner);
      if (has(globals, name) || (name === 'Mvu' && state.mvu)) { bind(owner, name); return Promise.resolve(); }
      return new Promise((resolve, reject) => waiters.push({ owner, name, resolve, reject }));
    },
    enqueue(owner, request, method, args, project) {
      try { check(owner); } catch (error) { return Promise.reject(error); }
      args = clone(args);
      const item = { owner, project, method }; pending.push(item); project?.(state); changed();
      const run = queue.then(async () => {
        check(owner);
        try {
          if (item.invalid) throw new Error('Previous preset write failed, read the preset again');
          const result = await request(method, args, base.revision);
          const index = pending.indexOf(item); if (index >= 0) pending.splice(index, 1);
          // Native library notifications and the write receipt may arrive in either order.
          if (method === 'preset.write' && !result?.snapshot) {
            const lib = base.presetLibrary, saved = result.value;
            if (saved.version > lib.version) {
              if (saved.item) lib.items[saved.id] = saved.item;
              if (args.operation === 'delete') delete lib.items[saved.id];
              lib.activeId = saved.activeId;
              lib.version = saved.version;
            }
          }
          if (result?.snapshot) receive({ ...base, ...result.snapshot }); else rebuild();
          return result?.value;
        } catch (error) {
          // A queued edit can have observed a synchronous selection or switch that never committed.
          // Its predicted version may even match an unrelated native edit. Never replay it there.
          if (method === 'preset.write') {
            for (const next of pending) if (next.method === method && next !== item) {
              next.invalid = true;
              next.project = null;
            }
          }
          if (owner.active && method !== 'preset.write') stop(error);
          else { const index = pending.indexOf(item); if (index >= 0) pending.splice(index, 1); rebuild(); }
          throw error;
        }
      });
      queue = run.catch(() => {}); return run;
    },
    async flush(owner) { await queue; check(owner); },
    check,
  };
  return session;
}
