import defaultsDeep from 'lodash/defaultsDeep.js';
import isEqual from 'lodash/isEqual.js';

const clone = value => JSON.parse(JSON.stringify(value));
const placeholders = {
  worldInfoBefore: 'World Info (before) - 角色定义之前', personaDescription: 'Persona Description - 玩家描述',
  charDescription: 'Char Description - 角色描述', charPersonality: 'Char Personality - 角色性格',
  scenario: 'Scenario - 情景', worldInfoAfter: 'World Info (after) - 角色定义之后',
  dialogueExamples: 'Chat Examples - 对话示例', chatHistory: 'Chat History - 聊天记录',
};
const isPresetSystemPrompt = prompt => ['main', 'nsfw', 'jailbreak', 'enhanceDefinitions'].includes(prompt.id);
const isPresetPlaceholderPrompt = prompt => Object.hasOwn(placeholders, prompt.id);
const isPresetNormalPrompt = prompt => !isPresetSystemPrompt(prompt) && !isPresetPlaceholderPrompt(prompt);

function defaultPreset() {
  return {
    settings: {
      max_context: 2000000, max_completion_tokens: 300, reply_count: 1, should_stream: false,
      temperature: 1, frequency_penalty: 0, presence_penalty: 0, repetition_penalty: 1,
      top_p: 1, min_p: 0, top_k: 0, top_a: 0, seed: -1, squash_system_messages: false,
      reasoning_effort: 'auto', request_thoughts: false, request_images: false, enable_function_calling: false,
      enable_web_search: false, allow_sending_images: 'disabled', allow_sending_videos: false,
      character_name_prefix: 'none', wrap_user_messages_in_quotes: false,
    },
    prompts: Object.entries(placeholders).map(([id, name]) => ({ id, name, enabled: true, position: { type: 'relative' }, role: 'system' })),
    prompts_unused: [], extensions: { tavern_helper: { scripts: [], variables: {} } },
  };
}

// Send only changed sections. In particular, a prompt toggle must never re-enable native sampler controls.
function difference(old, next) {
  if (!next?.settings || !Array.isArray(next.prompts) || !Array.isArray(next.prompts_unused) || !next.extensions)
    throw new Error('Invalid preset');
  const patch = {};
  const settings = Object.entries(next.settings).filter(([key, value]) => old?.settings[key] !== value);
  if (settings.length) patch.settings = Object.fromEntries(settings);
  if (!isEqual(old?.prompts, next.prompts) || !isEqual(old?.prompts_unused, next.prompts_unused)) {
    patch.prompts = next.prompts;
    patch.prompts_unused = next.prompts_unused;
  }
  const extensions = next.extensions, helper = extensions.tavern_helper;
  if (Object.keys(extensions).some(key => !['tavern_helper', 'regex_scripts'].includes(key)) ||
      Object.keys(helper ?? {}).some(key => !['variables', 'scripts'].includes(key))) throw new Error('Unsupported preset extension');
  const previous = old?.extensions;
  if (!isEqual(previous?.regex_scripts ?? [], extensions.regex_scripts ?? [])) patch.regex_scripts = extensions.regex_scripts ?? [];
  if (!isEqual(previous?.tavern_helper.variables ?? {}, helper?.variables ?? {})) patch.variables = helper?.variables ?? {};
  if (helper?.scripts && !isEqual(previous?.tavern_helper.scripts ?? [], helper.scripts)) patch.scripts = helper.scripts;
  return patch;
}

export function createPresets(session, enqueue, notify) {
  const references = new WeakMap();
  const library = () => {
    if (!session.state.presetLibrary) throw new Error('Unsupported preset library');
    return session.state.presetLibrary;
  };
  const idFor = (name, lib = library()) => name === 'in_use' ? lib.activeId :
    Object.keys(lib.items).find(id => lib.items[id].name === name);
  function target(name) {
    const lib = library(), id = idFor(name, lib);
    if (!id) throw new Error('Preset does not exist: ' + name);
    return { version: lib.version, activeId: lib.activeId, id };
  }
  function getPreset(name) {
    const ref = target(name);
    const copy = clone(library().items[ref.id].preset);
    references.set(copy, ref);
    return copy;
  }
  const report = error => notify('error', error.message);
  function write(ref, operation, details, project) {
    if (ref.version !== library().version) throw new Error('Preset library changed during update');
    return enqueue('preset.write', { ...ref, operation, ...details }, project && (state => {
      const lib = state.presetLibrary;
      if (lib.version !== ref.version) return;
      project(lib);
      lib.version++;
    }));
  }
  function loadPreset(name) {
    if (name === 'in_use' || !idFor(name)) return false;
    const ref = target(name);
    if (ref.id !== ref.activeId) write(ref, 'load', {}, lib => { lib.activeId = ref.id; }).catch(report);
    return true;
  }
  async function replace(name, next, options = {}, ref = target(name)) {
    if (!['debounced', 'immediate', 'none'].includes(options.render ?? 'debounced')) throw new Error('Invalid preset render mode');
    const previous = references.get(next);
    if (previous && (previous.version !== ref.version || (name === 'in_use' && previous.id !== ref.id)))
      throw new Error('Stale preset');
    if (ref.version !== library().version) throw new Error('Preset library changed during update');
    const patch = difference(library().items[ref.id].preset, next);
    if (!Object.keys(patch).length) return;
    const saved = await write(ref, 'replace', { patch });
    references.set(next, { version: saved.version, activeId: saved.activeId, id: saved.id });
  }
  async function createPreset(name, preset = defaultPreset()) {
    if (idFor(name)) return false;
    const { version, activeId } = library();
    const source = references.get(preset);
    if (source && source.version !== version) throw new Error('Stale preset');
    const old = source && library().items[source.id].preset;
    await write({ version, activeId }, 'create', { name, sourceId: source?.id, patch: difference(old, preset) });
    return true;
  }
  async function updatePresetWith(name, updater, options) {
    const ref = target(name);
    const next = await updater(getPreset(name));
    await replace(name, next, options, ref);
    return next;
  }
  function setPreset(name, partial, options) {
    return updatePresetWith(name, old => ({
      settings: defaultsDeep({}, partial.settings, old.settings),
      prompts: partial.prompts ?? old.prompts,
      prompts_unused: partial.prompts_unused ?? old.prompts_unused,
      extensions: defaultsDeep({}, partial.extensions, old.extensions),
    }), options);
  }
  function getScriptTrees(options) {
    if (options?.type !== 'preset') throw new Error('Unsupported script scope');
    return clone(library().items[library().activeId].preset.extensions.tavern_helper.scripts);
  }
  function changeHelper(key, value, ref = target('in_use')) {
    if (ref.version !== library().version) throw new Error('Preset library changed during update');
    const next = clone(value);
    const old = library().items[ref.id].preset.extensions.tavern_helper[key];
    if (isEqual(next, old)) return Promise.resolve();
    return write(ref, 'replace', { patch: { [key]: next } }, lib => {
      lib.items[ref.id].preset.extensions.tavern_helper[key] = clone(next);
    });
  }
  function updateHelper(key, updater) {
    const ref = target('in_use');
    const result = updater(clone(library().items[ref.id].preset.extensions.tavern_helper[key]));
    if (result && typeof result.then === 'function') return result.then(async next => {
      await changeHelper(key, next, ref);
      return next;
    });
    changeHelper(key, result, ref).catch(report);
    return result;
  }
  return {
    default_preset: defaultPreset(), isPresetSystemPrompt, isPresetPlaceholderPrompt, isPresetNormalPrompt,
    getPresetNames: () => ['in_use', ...Object.values(library().items).map(item => item.name)],
    getLoadedPresetName: () => library().items[library().activeId].name,
    getPreset, loadPreset, createPreset, updatePresetWith, setPreset,
    replacePreset: (name, preset, options) => replace(name, preset, options),
    async createOrReplacePreset(name, preset = defaultPreset(), options) {
      if (!idFor(name)) return createPreset(name, preset);
      await replace(name, preset, options);
      return false;
    },
    async deletePreset(name) {
      if (name === 'in_use' || !idFor(name) || library().items[idFor(name)].builtIn) return false;
      await write(target(name), 'delete', {});
      return true;
    },
    async renamePreset(name, newName) {
      if (name === 'in_use' || !idFor(name) || idFor(newName)) return false;
      await write(target(name), 'rename', { name: newName });
      return true;
    },
    getScriptTrees,
    replaceScriptTrees(trees, options) {
      getScriptTrees(options);
      changeHelper('scripts', trees).catch(report);
    },
    updateScriptTreesWith(updater, options) {
      getScriptTrees(options);
      return updateHelper('scripts', updater);
    },
    replaceVariables: data => { changeHelper('variables', data).catch(report); },
    updateVariablesWith: updater => updateHelper('variables', updater),
  };
}
