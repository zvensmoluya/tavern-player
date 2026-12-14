import { createSession } from './session.mjs';
import { createPresets } from './presets.mjs';
import mergeWith from 'lodash/mergeWith.js';
import unset from 'lodash/unset.js';

const clone = value => value === undefined ? undefined : JSON.parse(JSON.stringify(value));
const object = value => {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error('Expected an object');
  return value;
};
const only = (value, keys) => { object(value); if (Object.keys(value).some(key => !keys.includes(key))) throw new Error('Unsupported argument'); };

export const tavernEvents = Object.freeze({
  APP_READY: 'app_ready',
  CHAT_CHANGED: 'chat_id_changed', MESSAGE_SENT: 'message_sent', MESSAGE_RECEIVED: 'message_received', MESSAGE_UPDATED: 'message_updated',
  MESSAGE_SWIPED: 'message_swiped', USER_MESSAGE_RENDERED: 'user_message_rendered',
  CHARACTER_MESSAGE_RENDERED: 'character_message_rendered', GENERATION_STARTED: 'generation_started',
  GENERATION_ENDED: 'generation_ended', GENERATION_STOPPED: 'generation_stopped',
});
export const mvuEvents = Object.freeze({ VARIABLE_UPDATE_ENDED: 'mag_variable_update_ended' });
// This release queues ST notifications, then looks up the tail instead of the supplied floor.
// Player can commit a user floor and its answer before the queue drains. Let its existing
// history reconciliation read the writable selection once, including both floors.
export const settledHistoryEvent = 'player_history_settled';
const era146Events = Object.freeze({ ...tavernEvents, MESSAGE_SENT: undefined,
  // APP_READY already initializes this instance. A second startup reconciliation
  // from CHAT_CHANGED could outlive its first writeDone and run in the next turn.
  CHAT_CHANGED: undefined, MESSAGE_RECEIVED: settledHistoryEvent, MESSAGE_SWIPED: undefined, GENERATION_STARTED: undefined });
export const iframeEvents = Object.freeze({
  MESSAGE_IFRAME_RENDER_STARTED: 'message_iframe_render_started', MESSAGE_IFRAME_RENDER_ENDED: 'message_iframe_render_ended',
  GENERATION_STARTED: 'js_generation_started', GENERATION_ENDED: 'js_generation_ended',
  STREAM_TOKEN_RECEIVED_FULLY: 'js_stream_token_received_fully', STREAM_TOKEN_RECEIVED_INCREMENTALLY: 'js_stream_token_received_incrementally',
});

/** A synchronous view plus an ordered durable command queue. No bridge call blocks JavaScript. */
export function createHost({ initial, actor, request, notify = () => {}, displayMessage, session = createSession(initial) }) {
  const owner = session.attach(notify, actor);
  const scriptSource = [initial.program, initial.presetProgram].flatMap(p => p?.sources ?? []).find(s => s.id === actor.scriptId);
  const scriptId = scriptSource?.declaredId ?? actor.scriptId;
  const era146 = Boolean(actor.scriptId && actor.scriptId === initial.era146ScriptId);
  let displayed;
  let scriptButtons = clone(scriptSource?.buttons ?? actor.buttons ?? []);
  const receive = next => session.receive(next);
  const enqueue = (method, args, project) => session.enqueue(owner, request, method, args, project);
  const flush = () => session.flush(owner);
  const presets = createPresets(session, enqueue, notify);
  function index(value) {
    if (value === undefined) {
      const owned = session.state.messages.find(m => m.turnId === actor.turnId);
      return owned?.message_id ?? session.state.messages.length - 1;
    }
    if (value === 'latest') return session.state.messages.length - 1;
    const n = Number(value);
    if (!Number.isInteger(n)) throw new Error('Message index must be an integer');
    return n < 0 ? session.state.messages.length + n : n;
  }
  function variableTarget(options = {}) {
    only(options, ['type', 'message_id', 'script_id']);
    const type = options.type ?? 'chat';
    if (!['chat', 'message', 'script', 'character', 'preset'].includes(type)) throw new Error('Unsupported variable scope: ' + type);
    if (type === 'script') {
      if (!actor.scriptId || (options.script_id !== undefined && options.script_id !== scriptId)) throw new Error('Unavailable script scope');
      return { type, key: actor.scriptId };
    }
    if (type === 'message') {
      const message_id = index(options.message_id ?? 'latest');
      if (!session.state.messages[message_id]) throw new Error('Message does not exist');
      return { type, message_id };
    }
    if (options.message_id !== undefined || options.script_id !== undefined) throw new Error('Invalid scope arguments');
    return { type };
  }
  function readVariables(target, source = session.state) {
    if (target.type === 'character') return source.characterVariables ?? source.program?.variables ?? {};
    if (target.type === 'preset') {
      const lib = source.presetLibrary;
      if (!lib) throw new Error('Unsupported preset library');
      return lib.items[lib.activeId].preset.extensions.tavern_helper.variables;
    }
    if (target.type === 'chat') return source.chatVariables;
    if (target.type === 'script') return source.scriptVariables[target.key] ?? scriptSource?.data ?? {};
    return source.messages[target.message_id].data;
  }
  function getAllVariables() {
    // This profile has no application-wide variable store. Character defaults remain
    // part of the captured program; message data is the selected candidate's view.
    const layers = [session.state.globalVariables ?? {}, session.state.characterVariables ?? session.state.program?.variables ?? {}];
    if (!actor.turnId && actor.scriptId) layers.push(readVariables({ type: 'script', key: actor.scriptId }));
    layers.push(session.state.chatVariables);
    if (actor.turnId) {
      const current = session.state.messages.findIndex(message => message.turnId === actor.turnId);
      if (current < 0) throw new Error('Message context no longer exists');
      layers.push(...session.state.messages.slice(0, current + 1).map(message => message.data));
    }
    // Upstream uses shallow assign (including replacement of whole nested objects).
    return clone(Object.fromEntries(layers.flatMap(layer => Object.entries(layer ?? {}))));
  }
  function writeVariables(source, target, data) {
    if (target.type === 'character') source.characterVariables = clone(data);
    else if (target.type === 'chat') source.chatVariables = clone(data);
    else if (target.type === 'script') source.scriptVariables[target.key] = clone(data);
    else {
      const message = source.messages[target.message_id];
      message.data = clone(data); message.swipes_data[message.swipe_id] = clone(data);
      if (target.message_id === source.messages.length - 1 && source.mvu) source.mvu = clone(data);
    }
  }
  function getVariables(options) {
    const target = variableTarget(options);
    if (target.type === 'message' && (options?.message_id === undefined || options.message_id === 'latest')) {
      let latest = session.state.messages.length - 1;
      while (latest >= 0 && session.state.messages[latest].is_hidden) latest--;
      if (latest < 0) return {};
      target.message_id = latest;
    }
    return clone(readVariables(target));
  }
  function replaceVariables(data, options) {
    object(data); data = clone(data); const target = variableTarget(options);
    if (target.type === 'preset') return presets.replaceVariables(data);
    const args = { type: target.type, data: clone(data) };
    if (target.type === 'message') args.message_id = target.message_id;
    // Upstream's synchronous return is retained; failures surface through the stopped runtime.
    enqueue('variables.replace', args, current => writeVariables(current, target, data)).catch(() => {});
  }
  function updateVariablesWith(updater, options) {
    if (typeof updater !== 'function') throw new Error('Updater must be a function');
    if (options?.type === 'preset') {
      variableTarget(options);
      return presets.updateVariablesWith(updater);
    }
    const commit = next => { replaceVariables(next, options); return next; };
    const next = updater(getVariables(options));
    return next && typeof next.then === 'function' ? next.then(commit) : commit(next);
  }
  const replaceArrays = (_previous, next) => Array.isArray(next) ? next : undefined;
  function insertOrAssignVariables(data, options) {
    object(data);
    return updateVariablesWith(previous => mergeWith(previous, clone(data), replaceArrays), options);
  }
  function insertVariables(data, options) {
    object(data);
    return updateVariablesWith(previous => mergeWith({}, clone(data), previous, replaceArrays), options);
  }
  function deleteVariable(path, options) {
    if (typeof path !== 'string') throw new Error('Variable path must be a string');
    let delete_occurred = false;
    const variables = updateVariablesWith(previous => { delete_occurred = unset(previous, path); return previous; }, options);
    return { variables, delete_occurred };
  }
  function getChatMessages(range, options = {}) {
    only(options, ['role', 'hide_state', 'include_swipes']);
    const role = options.role ?? 'all', hidden = options.hide_state ?? 'all';
    if (!['all', 'user', 'assistant', 'system'].includes(role) || !['all', 'hidden', 'unhidden'].includes(hidden)) throw new Error('Invalid message filter');
    if (options.include_swipes !== undefined && typeof options.include_swipes !== 'boolean') throw new Error('Invalid include_swipes');
    let start, end;
    const expanded = String(range).replaceAll('{{lastMessageId}}', String(session.state.messages.length - 1));
    if (!session.state.messages.length) return [];
    const clamp = value => Math.max(0, Math.min(session.state.messages.length - 1, index(value)));
    const pair = expanded.match(/^(-?\d+)-(-?\d+)$/);
    if (pair) [start, end] = [clamp(pair[1]), clamp(pair[2])].sort((a, b) => a - b);
    else if (/^-?\d+$/.test(expanded)) start = end = clamp(expanded);
    else return [];
    return session.state.messages.filter(m => m.message_id >= start && m.message_id <= end &&
      (role === 'all' || m.role === role) && (hidden === 'all' || m.is_hidden === (hidden === 'hidden'))).map(m => {
      const common = { message_id: m.message_id, name: m.name, role: m.role, is_hidden: m.is_hidden };
      return clone(options.include_swipes ? { ...common, swipe_id: m.swipe_id, swipes: m.swipes, swipes_data: m.swipes_data, swipes_info: m.swipes_info }
        : { ...common, message: m.message, data: m.data, extra: m.extra, swipe_id: m.swipe_id, swipes: m.swipes, swipes_data: m.swipes_data });
    });
  }
  async function setChatMessages(messages, options = {}) {
    only(options, ['refresh']);
    if (!Array.isArray(messages)) throw new Error('Messages must be an array');
    return enqueue('messages.set', { messages, refresh: options.refresh ?? 'affected' });
  }
  const on = (name, fn, once = false) => session.on(owner, name, fn, once);
  const remove = (name, fn) => session.remove(owner, name, fn);
  const dispatch = (name, args) => session.emit(name, args);
  const initialize = (name, value) => session.initialize(owner, name, value);
  const waitGlobalInitialized = name => session.wait(owner, name);
  function worldbook(name) {
    const value = session.state.worldbooks.find(book => book.name === name);
    if (!value) throw new Error('World book does not exist');
    return value;
  }
  // World books are conversation-scoped here: the snapshot owns the nested entry shape, and the
  // legacy flat shape is only read back through the bridge call that produced it.
  const nestedEntries = book => clone(worldbook(book).entries ?? []);
  async function flatEntries(book) { return clone(await enqueue('worldbook.entries.read', { book })); }
  function entryArray(value, label = 'Entries') {
    if (!Array.isArray(value)) throw new Error(label + ' must be an array');
    return value;
  }
  /** `setLorebookEntries` patches entries, so every patch has to name the uid it targets. */
  function entryPatches(value) {
    entryArray(value);
    for (const entry of value) {
      object(entry);
      if (!Number.isInteger(entry.uid)) throw new Error('Entry uid must be an integer');
    }
    return value;
  }
  /** This profile has no world book editor: legal render modes are accepted and ignored. */
  function renderOption(options) {
    if (options === undefined) return;
    only(options, ['render']);
    if (options.render !== undefined && !['debounced', 'immediate', 'none'].includes(options.render))
      throw new Error('Invalid render option: ' + options.render);
  }
  /** Only books that participate in composition are bound; the first enabled one is the primary. */
  function charWorldbooks(character_name) {
    // Upstream defaults a missing name to the current character.
    const scope = character_name ?? 'current';
    if (scope !== 'current') throw new Error('Unavailable character scope: ' + scope);
    const enabled = session.state.worldbooks.filter(book => book.enabled).map(book => book.name);
    return { primary: enabled[0] ?? null, additional: enabled.slice(1) };
  }
  function getCharLorebooks(options) {
    // The legacy signature takes an options object; callers here also pass the scope name directly.
    if (typeof options === 'string') return charWorldbooks(options);
    if (options === undefined) return charWorldbooks('current');
    object(options); only(options, ['name', 'type']);
    // Upstream declares a `type` filter but only ever reads `name`.
    return charWorldbooks(options.name ?? 'current');
  }
  async function rebindCharWorldbooks(character_name, char_worldbooks) {
    if (character_name !== 'current') throw new Error('Unavailable character scope: ' + character_name);
    object(char_worldbooks);
    const primary = char_worldbooks.primary ?? null, additional = char_worldbooks.additional ?? [];
    if (primary !== null && typeof primary !== 'string') throw new Error('World book name must be a string or null');
    if (!Array.isArray(additional) || additional.some(name => typeof name !== 'string'))
      throw new Error('Additional world books must be an array of names');
    return enqueue('worldbook.books.rebind', { primary, additional });
  }
  const getCharWorldbookNames = charWorldbooks;
  const getWorldbookNames = () => session.state.worldbooks.map(book => book.name);
  const getGlobalWorldbookNames = () => [];
  // Reading an empty scope is honest; acknowledging a global rebind this profile cannot perform is not.
  const rebindGlobalWorldbooks = () => {
    throw new Error('Unsupported host capability: rebindGlobalWorldbooks: world books are conversation-scoped');
  };
  const getWorldbook = async name => nestedEntries(name).map(({ player_entry_id, comment, ...entry }) => entry);
  async function createOrReplaceWorldbook(name, entries, options) {
    renderOption(options);
    if (entries !== undefined) entryArray(entries);
    const created = !session.state.worldbooks.some(book => book.name === name);
    await enqueue('worldbook.books.create', entries === undefined ? { name } : { name, entries });
    return created;
  }
  const createWorldbook = (name, entries) => createOrReplaceWorldbook(name, entries);
  async function deleteWorldbook(name) {
    const existed = session.state.worldbooks.some(book => book.name === name);
    await enqueue('worldbook.books.delete', { name });
    return existed;
  }
  async function replaceWorldbook(name, entries, options) {
    renderOption(options); entryArray(entries);
    await enqueue('worldbook.entries.replace', { book: worldbook(name).name, entries });
  }
  async function updateWorldbookWith(name, updater, options) {
    if (typeof updater !== 'function') throw new Error('Updater must be a function');
    renderOption(options);
    const book = worldbook(name).name;
    const updated = await updater(clone(worldbook(book).entries ?? []));
    entryArray(updated, 'Updater result');
    await enqueue('worldbook.entries.replace', { book, entries: updated });
    return nestedEntries(book);
  }
  async function createWorldbookEntries(name, new_entries, options) {
    renderOption(options); entryArray(new_entries);
    const book = worldbook(name).name;
    const known = new Set(nestedEntries(book).map(entry => entry.uid));
    await enqueue('worldbook.entries.create', { book, entries: new_entries });
    const worldbook_entries = nestedEntries(book);
    return { worldbook: worldbook_entries, new_entries: worldbook_entries.filter(entry => !known.has(entry.uid)) };
  }
  async function deleteWorldbookEntries(name, predicate, options) {
    renderOption(options);
    if (typeof predicate !== 'function') throw new Error('Predicate must be a function');
    const book = worldbook(name).name;
    const deleted_entries = nestedEntries(book).filter(entry => predicate(clone(entry)));
    await enqueue('worldbook.entries.delete', { book, uids: deleted_entries.map(entry => entry.uid) });
    return { worldbook: nestedEntries(book), deleted_entries };
  }
  const setWorldbookEnabled = async (name, enabled) => enqueue('worldbook.activation', { book: worldbook(name).name, enabled });
  const setWorldbookEntryEnabled = async (name, uid, enabled) => enqueue('worldbook.activation', { book: worldbook(name).name, entry: String(uid), enabled });
  const getLorebookEntries = async name => flatEntries(worldbook(name).name);
  async function replaceLorebookEntries(name, entries) {
    entryArray(entries);
    await enqueue('worldbook.entries.replace', { book: worldbook(name).name, entries });
  }
  async function setLorebookEntries(name, entries) {
    entryPatches(entries);
    const book = worldbook(name).name;
    await enqueue('worldbook.entries.update', { book, entries });
    return flatEntries(book);
  }
  async function createLorebookEntries(name, entries) {
    entryArray(entries);
    const book = worldbook(name).name;
    const known = new Set(nestedEntries(book).map(entry => entry.uid));
    await enqueue('worldbook.entries.create', { book, entries });
    const current = await flatEntries(book);
    return { entries: current, new_uids: current.filter(entry => !known.has(entry.uid)).map(entry => entry.uid) };
  }
  async function deleteLorebookEntries(name, uids) {
    entryArray(uids, 'Entry uids');
    if (uids.some(uid => !Number.isInteger(uid))) throw new Error('Entry uids must be integers');
    const book = worldbook(name).name;
    const known = new Set(nestedEntries(book).map(entry => entry.uid));
    await enqueue('worldbook.entries.delete', { book, uids });
    return { entries: await flatEntries(book), delete_occurred: uids.some(uid => known.has(uid)) };
  }
  async function updateLorebookEntriesWith(name, updater) {
    if (typeof updater !== 'function') throw new Error('Updater must be a function');
    const book = worldbook(name).name;
    const updated = await updater(await flatEntries(book));
    entryArray(updated, 'Updater result');
    await enqueue('worldbook.entries.replace', { book, entries: updated });
    return flatEntries(book);
  }
  function regexScope(options = {}) {
    only(options, ['type', 'name', 'scope', 'enable_state']);
    const scope = options.type ?? options.scope ?? 'all';
    if (!['all', 'enabled', 'disabled'].includes(options.enable_state ?? 'all')) throw new Error('Invalid regex enabled filter');
    if (scope === 'preset') return false;
    if (!['character', 'all'].includes(scope)) throw new Error('Unsupported regex scope: ' + scope);
    if (options.name !== undefined && options.name !== 'current') throw new Error('Unavailable character regex asset');
    return options.type === undefined;
  }
  function getTavernRegexes(options) {
    const legacy = regexScope(options);
    const rules = (options?.type ?? options?.scope) === 'preset'
      ? presets.getPreset(options.name ?? 'in_use').extensions.regex_scripts : clone(session.state.characterRegexes ?? []);
    return rules.filter(rule => !options?.enable_state || options.enable_state === 'all' || rule.enabled === (options.enable_state === 'enabled'))
      .map(rule => legacy ? { ...rule, scope: 'character' } : rule);
  }
  async function replaceTavernRegexes(regexes, options) {
    regexScope(options);
    if (!Array.isArray(regexes)) throw new Error('Regexes must be an array');
    if ((options?.type ?? options?.scope) === 'preset') {
      await presets.updatePresetWith(options.name ?? 'in_use', preset => {
        preset.extensions.regex_scripts = regexes;
        return preset;
      });
      return;
    }
    if (regexes.some(rule => rule.scope && rule.scope !== 'character')) throw new Error('Unsupported regex scope');
    await enqueue('regex.replace', { regexes });
  }
  async function updateTavernRegexesWith(updater, options) {
    if (typeof updater !== 'function') throw new Error('Updater must be a function');
    if ((options?.type ?? options?.scope) === 'preset') {
      const saved = await presets.updatePresetWith(options.name ?? 'in_use', async preset => {
        preset.extensions.regex_scripts = await updater(preset.extensions.regex_scripts);
        if (!Array.isArray(preset.extensions.regex_scripts)) throw new Error('Regexes must be an array');
        return preset;
      });
      return saved.extensions.regex_scripts;
    }
    const regexes = await updater(getTavernRegexes(options));
    await replaceTavernRegexes(regexes, options);
    return regexes;
  }
  const unsupported = name => () => { throw new Error('Unsupported host capability: ' + name); };
  function stopGeneration(id) {
    if (id !== undefined && typeof id !== 'string') throw new Error('Generation ID must be a string');
    if (!session.state.generating || (id !== undefined && (session.state.generation?.id !== id || session.state.generation?.status !== 'running'))) return false;
    request('generation.stop', id === undefined ? {} : { id }, session.revision).catch(error => notify('error', error.message));
    return true;
  }
  const api = {
    default_preset: presets.default_preset,
    isPresetSystemPrompt: presets.isPresetSystemPrompt, isPresetPlaceholderPrompt: presets.isPresetPlaceholderPrompt,
    isPresetNormalPrompt: presets.isPresetNormalPrompt,
    getPresetNames: presets.getPresetNames, getLoadedPresetName: presets.getLoadedPresetName,
    getPreset: presets.getPreset, loadPreset: presets.loadPreset,
    createPreset: presets.createPreset, createOrReplacePreset: presets.createOrReplacePreset,
    deletePreset: presets.deletePreset, renamePreset: presets.renamePreset,
    replacePreset: presets.replacePreset, updatePresetWith: presets.updatePresetWith, setPreset: presets.setPreset,
    getScriptTrees: presets.getScriptTrees, replaceScriptTrees: presets.replaceScriptTrees,
    updateScriptTreesWith: presets.updateScriptTreesWith,
    SillyTavern: Object.freeze({
      get name1() { return session.state.userName; },
      get name2() { return session.state.characterName; },
    }),
    // Match the helper's wrapper contract: report failures and rethrow them, never
    // turn a failed initializer into a successful result. Duck typing is needed
    // because author promises are created in a different iframe realm.
    errorCatched: fn => (...args) => {
      const onError = error => {
        notify('error', String(error?.stack || error?.message || error));
        throw error;
      };
      try {
        const result = fn(...args);
        return result != null && (typeof result === 'object' || typeof result === 'function') && typeof result.then === 'function'
          ? result.then(undefined, onError) : result;
      } catch (error) { return onError(error); }
    },
    getVariables, getAllVariables, replaceVariables, updateVariablesWith,
    insertOrAssignVariables, insertVariables, deleteVariable,
    getTavernRegexes, replaceTavernRegexes, updateTavernRegexesWith,
    isCharacterTavernRegexesEnabled: () => true,
    getChatMessages, setChatMessages,
    createChatMessages: async (messages, options = {}) => {
      only(options, ['insert_at', 'insert_before', 'refresh']);
      return enqueue('messages.create', { messages, insert_before: options.insert_at ?? options.insert_before ?? 'end', refresh: options.refresh ?? 'affected' });
    },
    deleteChatMessages: async (message_ids, options = {}) => {
      only(options, ['refresh']);
      return enqueue('messages.delete', { message_ids, refresh: options.refresh ?? 'affected' });
    },
    rotateChatMessages: async (begin, middle, end, options = {}) => {
      only(options, ['refresh']);
      return enqueue('messages.rotate', { begin, middle, end, refresh: options.refresh ?? 'affected' });
    },
    getCurrentMessageId: () => { if (!actor.turnId) throw new Error('Not a message context'); return index(); }, getLastMessageId: () => session.state.messages.length - 1,
    getScriptId: () => { if (!actor.scriptId) throw new Error('Not a script context'); return scriptId; },
    getButtonEvent: name => 'player_button:' + actor.scriptId + ':' + name,
    replaceScriptButtons: buttons => { if (!actor.scriptId) throw new Error('Not a script context'); if (!Array.isArray(buttons)) throw new Error('Buttons must be an array'); scriptButtons = clone(buttons); notify('buttons', scriptButtons); },
    appendInexistentScriptButtons: buttons => {
      if (!actor.scriptId) throw new Error('Not a script context');
      if (!Array.isArray(buttons)) throw new Error('Buttons must be an array');
      const names = new Set(scriptButtons.map(button => button.name));
      const additions = buttons.filter(button => !names.has(button.name));
      if (additions.length) api.replaceScriptButtons([...scriptButtons, ...additions]);
      return clone(scriptButtons);
    },
    getScriptButtons: () => clone(scriptButtons),
    eventOn: (name, fn) => on(name, fn), eventOnce: (name, fn) => on(name, fn, true),
    eventMakeFirst: (name, fn) => session.on(owner, name, fn, false, 'first'),
    eventMakeLast: (name, fn) => session.on(owner, name, fn, false, 'last'),
    eventClearEvent: name => session.remove(owner, name),
    eventClearListener: fn => session.clear(owner, fn),
    eventRemoveListener: remove, eventClearAll: () => session.clear(owner),
    eventEmit: async (name, ...args) => {
      if (!era146 || name !== 'era:writeDone') return session.emit(name, args);
      const detail = args[0], message = session.state.messages[detail?.message_id];
      if (!message || message !== session.state.messages.at(-1)) return session.emit(name, args);
      const view = displayMessage(message);
      displayed = { id: message.message_id, view };
      try {
        await session.emit(name, args);
        // This command shares the ordered queue with the framework's chat writes.
        // Its acknowledgement covers both the variables and this candidate's display.
        await enqueue('era.settled', { variant: message.variantId, mk: detail.mk, changes: view.changes() });
      } finally { if (displayed?.view === view) displayed = null; }
    },
    eventEmitAndWait: (name, ...args) => session.emitSync(name, args),
    eventOnButton: (name, fn) => on('player_button:' + actor.scriptId + ':' + name, fn),
    initializeGlobal: initialize, waitGlobalInitialized,
    tavern_events: era146 ? era146Events : tavernEvents, iframe_events: iframeEvents,
    getWorldbookNames, getGlobalWorldbookNames, rebindGlobalWorldbooks, getCharWorldbookNames, rebindCharWorldbooks, getCharLorebooks,
    getWorldbook, createWorldbook, createOrReplaceWorldbook, deleteWorldbook, replaceWorldbook, updateWorldbookWith,
    createWorldbookEntries, deleteWorldbookEntries, setWorldbookEnabled, setWorldbookEntryEnabled,
    getLorebookEntries, replaceLorebookEntries, setLorebookEntries, createLorebookEntries, deleteLorebookEntries,
    updateLorebookEntriesWith,
    generate: async (options = {}) => { await flush(); return enqueue('generation.generate', options); },
    generateRaw: async (options = {}) => { await flush(); return enqueue('generation.raw', options); },
    stopAllGeneration: () => stopGeneration(),
    stopGenerationById: stopGeneration,
    toastr: Object.fromEntries(['info', 'success', 'warning', 'error'].map(level => [level, message => notify(level, String(message))])),
    getPlayerCapabilities: () => ({ profile: 'player-web-1', scopes: ['chat', 'message', 'script'], nativeUi: false }),
    getTavernHelperVersion: unsupported('getTavernHelperVersion: Player implements a profile, not a complete extension version'),
    getTavernVersion: unsupported('getTavernVersion'),
  };
  api.Mvu = {
    events: mvuEvents,
    getMvuData: (options = { type: 'message', message_id: 'latest' }) => {
      const data = getVariables(options);
      if (!data.stat_data || !('schema' in data)) throw new Error('MVU is not initialized for this candidate');
      return data;
    },
    replaceMvuData: async (data, options = { type: 'message', message_id: 'latest' }) => {
      data = clone(data);
      const target = variableTarget(options);
      if (target.type !== 'message') throw new Error('MVU requires a message scope');
      return enqueue('mvu.replace', { data, message_id: target.message_id }, current => writeVariables(current, target, data));
    },
    isValidMvuData: data => !!data && typeof data.stat_data === 'object' && 'schema' in data,
  };
  if (era146) api.retrieveDisplayedMessage = id => displayed?.id === id ? displayed.view.element :
    displayMessage(session.state.messages[id]).element;
  for (const name of ['triggerSlash', 'executeSlashCommands',
    'registerMvuSchema', 'setWorldbook', 'injectPrompts', 'replaceAllVariables']) api[name] = unsupported(name);
  // Retained function references must not operate after their owner is destroyed.
  for (const [name, fn] of Object.entries(api)) if (typeof fn === 'function')
    api[name] = (...args) => { if (!owner.active) throw new Error('Runtime disposed'); return fn(...args); };
  for (const [name, fn] of Object.entries(api.Mvu)) if (typeof fn === 'function')
    api.Mvu[name] = (...args) => { if (!owner.active) throw new Error('Runtime disposed'); return fn(...args); };
  return { api, receive, dispatch, flush, enqueue, get state() { return clone(session.state); },
    install: target => session.install(owner, target), observe: callback => session.observe(owner, callback),
    onDispose: callback => { owner.onDispose = callback; },
    onStop: callback => { owner.onStop = callback; },
    dispose: () => session.dispose(owner) };
}
