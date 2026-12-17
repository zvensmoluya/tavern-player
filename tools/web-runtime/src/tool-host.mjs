import lodash from 'lodash';
import { createHost } from './host.mjs';
import { createSession } from './session.mjs';

const { stringify, parse } = JSON;
const clone = value => parse(stringify(value));
const unsupported = name => () => { throw new Error('Unsupported tool host capability: ' + name); };

// Keep the helper's data transformations, but expose no browser, script lifecycle or asset mutations.
const allowed = new Set([
  'errorCatched', 'getScriptId', 'getCurrentMessageId', 'getLastMessageId',
  'getVariables', 'getAllVariables', 'replaceVariables', 'updateVariablesWith',
  'insertVariables', 'insertOrAssignVariables', 'deleteVariable',
  'getChatMessages', 'setChatMessages', 'createChatMessages', 'deleteChatMessages', 'rotateChatMessages',
  'getWorldbookNames', 'getCharWorldbookNames', 'getCharLorebooks', 'rebindCharWorldbooks',
  'getWorldbook', 'createWorldbook', 'createOrReplaceWorldbook', 'deleteWorldbook', 'replaceWorldbook',
  'updateWorldbookWith', 'createWorldbookEntries', 'deleteWorldbookEntries',
  'setWorldbookEnabled', 'setWorldbookEntryEnabled', 'getLorebookEntries', 'replaceLorebookEntries',
  'setLorebookEntries', 'createLorebookEntries', 'deleteLorebookEntries', 'updateLorebookEntriesWith',
  'getTavernRegexes', 'getPresetNames', 'getLoadedPresetName', 'getPreset', 'getScriptTrees',
  'isPresetSystemPrompt', 'isPresetPlaceholderPrompt', 'isPresetNormalPrompt',
]);
const variableWriters = new Set([
  'replaceVariables', 'updateVariablesWith', 'insertVariables', 'insertOrAssignVariables', 'deleteVariable',
]);

function readonly(value) {
  if (!value || typeof value !== 'object') return value;
  for (const child of Object.values(value)) readonly(child);
  return Object.freeze(value);
}

function sillyTavern(session, substituteParams) {
  let source, chat;
  const context = {
    get name1() { return session.state.userName; },
    get name2() { return session.state.characterName; },
    get chatId() { return session.state.conversationId; },
    getCurrentChatId: () => session.state.conversationId,
    characterId: '0',
    get characters() {
      const state = session.state;
      return readonly([{ ...clone(state.character ?? {}), name: state.characterName, chat: state.conversationId }]);
    },
    get chatMetadata() {
      const state = session.state;
      return readonly(clone({ ...state.chatMetadata, variables: state.chatVariables }));
    },
    get chat() {
      const messages = session.state.messages;
      if (source !== messages) {
        // ST is_system means hidden. A visible system message is a narrator.
        chat = readonly(messages.map(m => ({
          name: m.name, mes: m.message, is_user: m.role === 'user', is_system: !!m.is_hidden,
          extra: m.role === 'system' ? { ...m.extra, type: 'narrator' } : m.extra ?? {},
          swipe_id: m.swipe_id, swipes: m.swipes, swipe_info: m.swipes_info, variables: m.swipes_data,
        })));
        source = messages;
      }
      return chat;
    },
    substituteParams, substituteParamsExtended: substituteParams,
    getContext: () => context,
  };
  return Object.freeze(context);
}

export function install(initial, actor = {}) {
  const bridge = globalThis.__playerToolRequest;
  if (typeof bridge !== 'function') throw new Error('Missing tool bridge');
  if (!Reflect.deleteProperty(globalThis, '__playerToolRequest') &&
      !Reflect.set(globalThis, '__playerToolRequest', undefined)) throw new Error('Cannot hide tool bridge');
  Object.hasOwn ??= (object, key) => Object.prototype.hasOwnProperty.call(object, key);
  globalThis.console ??= { debug() {}, log() {}, info() {}, warn() {}, error() {} };
  const session = createSession(initial);

  // QuickJS has a synchronous, per-invocation bridge. Commit before returning even from
  // replaceVariables(), so a synchronous macro immediately afterwards sees the same data.
  function request(method, args) {
    session.check();
    try {
      const wire = stringify(args);
      if (typeof method !== 'string' || typeof wire !== 'string') throw new Error('Invalid tool request');
      const receipt = parse(bridge(method, wire));
      if (receipt.error != null) throw new Error(String(receipt.error));
      if (receipt.snapshot) session.receive({ ...session.state, ...receipt.snapshot });
      else if (method !== 'macros.substitute' && method !== 'worldbook.entries.read')
        throw new Error('Missing snapshot after ' + method);
      return receipt.value;
    } catch (error) {
      session.stop(error);
      throw error;
    }
  }
  session.enqueue = (owner, _, method, args) => {
    session.check(owner);
    if (method === 'preset.write') unsupported(method)();
    return Promise.resolve(request(method, args));
  };
  const host = createHost({ initial, actor: clone(actor), session, request });
  function substituteParams(text, ...options) {
    if (typeof text !== 'string' || options.some(value => value !== undefined))
      throw new Error('Only substituteParams(text) is supported');
    const value = request('macros.substitute', { text });
    if (typeof value !== 'string') throw new Error('Invalid macro response');
    return value;
  }
  // Some helpers await an author updater before issuing their first write. Include them in
  // flush even if the caller used the synchronous style and did not await the result.
  const pending = new Set();
  const track = (fn, name) => (...args) => {
    if (variableWriters.has(name) && args[1]?.type === 'preset') unsupported('preset.write')();
    const result = fn(...args);
    if (result && typeof result.then === 'function') {
      pending.add(result);
      result.then(() => pending.delete(result), error => { pending.delete(result); session.stop(error); });
    }
    return result;
  };
  const api = {};
  for (const [name, fn] of Object.entries(host.api)) {
    if (typeof fn === 'function') api[name] = allowed.has(name) ? track(fn, name) : unsupported(name);
  }
  api.Mvu = { ...host.api.Mvu, replaceMvuData: track(host.api.Mvu.replaceMvuData) };
  api.SillyTavern = sillyTavern(session, substituteParams);
  api.substitudeMacros = substituteParams; // Tavern Helper's public spelling
  api.substituteParams = substituteParams;
  Object.assign(globalThis, api, { window: globalThis, _: lodash, TavernHelper: api });
  return {
    receive: host.receive,
    async flush() {
      while (pending.size) await Promise.all([...pending]);
      await host.flush();
    },
  };
}
