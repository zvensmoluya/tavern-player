import test from 'node:test';
import assert from 'node:assert/strict';
import { createHost } from '../src/host.mjs';
import { createSession } from '../src/session.mjs';

function environment() {
  const initial = { revision: 'r', messages: [], chatVariables: {}, characterRegexes: [{ id: 'character' }] };
  const template = createHost({ initial, actor: {} }).api.default_preset;
  const preset = structuredClone(template);
  preset.extensions.regex_scripts = [{ id: 'rule', enabled: false }];
  preset.extensions.tavern_helper.scripts = [{ id: 's', enabled: false }];
  initial.presetLibrary = { version: 1, activeId: 'a', items: {
    a: { name: 'A', preset }, b: { name: 'B', preset: template, builtIn: true },
  } };
  const session = createSession(initial), calls = [], errors = [];
  const request = async (method, args) => {
    assert.equal(method, 'preset.write');
    calls.push(args);
    const { version, operation, id = 'new', name, patch, activeId } = args;
    const old = session.state.presetLibrary.items[id];
    const receipt = { id, version: version + 1, activeId };
    if (operation === 'load') receipt.activeId = id;
    else if (operation === 'delete') receipt.activeId = activeId === id ? 'b' : activeId;
    else {
      const item = structuredClone(old ?? { preset: template });
      if (name) item.name = name;
      if (patch) {
        for (const [key, value] of Object.entries(patch)) {
          if (key === 'settings') Object.assign(item.preset.settings, value);
          else if (key === 'regex_scripts') item.preset.extensions.regex_scripts = value;
          else if (key === 'scripts' || key === 'variables') item.preset.extensions.tavern_helper[key] = value;
          else item.preset[key] = value;
        }
      }
      receipt.item = item;
    }
    return { value: receipt };
  };
  function host(send = request) {
    return createHost({ initial, actor: {}, session, request: send, notify: (_, message) => errors.push(message) });
  }
  return { ...host(), host, calls, errors, session };
}

test('named and in_use saves share a single durable write, reads and defaults are isolated', async () => {
  const { api, calls, host } = environment();
  assert.deepEqual(api.getPresetNames(), ['in_use', 'A', 'B']);
  assert.equal(api.getLoadedPresetName(), 'A');
  assert.throws(() => api.getPreset('missing'));
  assert.equal(api.isPresetPlaceholderPrompt(api.default_preset.prompts[0]), true);
  assert.equal(api.isPresetSystemPrompt({ id: 'nsfw' }), true);
  assert.equal(api.isPresetNormalPrompt({ id: 'custom' }), true);
  const next = api.getPreset('in_use');
  next.prompts[0].enabled = false;
  assert.equal(api.getPreset('A').prompts[0].enabled, true);
  await api.replacePreset('A', next);
  await api.replacePreset('in_use', next, { render: 'debounced' });
  assert.equal(calls.length, 1);
  assert.deepEqual(Object.keys(calls[0].patch), ['prompts', 'prompts_unused']);
  assert.equal(host().api.getPreset('in_use').prompts[0].enabled, false);
  assert.equal(api.getPreset('B').prompts[0].enabled, true);
  const updated = await api.setPreset('A', { settings: { temperature: 0.5 } });
  assert.equal(updated.prompts[0].enabled, false);
  assert.deepEqual(calls[1].patch, { settings: { temperature: 0.5 } });
});

test('library operations preserve identity and synchronous selection is visible before receipt', async () => {
  const { api, flush } = environment();
  assert.equal(await api.createPreset('A'), false);
  assert.equal(await api.createPreset('C'), true);
  assert.equal(await api.createOrReplacePreset('C'), false);
  assert.equal(api.getLoadedPresetName(), 'A');
  assert.equal(api.loadPreset('missing'), false);
  assert.equal(api.loadPreset('C'), true);
  assert.equal(api.getLoadedPresetName(), 'C');
  await flush();
  assert.equal(await api.renamePreset('C', 'B'), false);
  assert.equal(await api.renamePreset('C', 'D'), true);
  assert.equal(api.getLoadedPresetName(), 'D');
  assert.equal(await api.deletePreset('D'), true);
  assert.equal(api.getLoadedPresetName(), 'B');
  assert.equal(await api.deletePreset('B'), false);
});

test('selection deltas and retiring idle frames reuse local items without sharing committed state', () => {
  const { session, api, host } = environment();
  const before = session.state.presetLibrary, retiring = host();
  const selection = { version: 2, activeId: 'b' };
  session.receiveDelta({ presetSelection: selection, changes: { draft: 'next' } });
  selection.activeId = 'a';
  retiring.dispose();
  assert.equal(session.state.presetLibrary.items, before.items);
  assert.equal(before.activeId, 'a');
  assert.equal(api.getLoadedPresetName(), 'B');
  assert.equal(session.state.draft, 'next');
  session.receiveDelta({ presetSelection: { version: 1, activeId: 'a' } });
  assert.equal(api.getLoadedPresetName(), 'B');
  session.state.presetLibrary.items.b.name = 'uncommitted';
  session.stop(new Error('rollback'));
  assert.equal(session.state.presetLibrary.items.b.name, 'B');
  assert.equal(session.state.presetLibrary.activeId, 'b');
});

test('a native selection supersedes pending writes and older receipts without losing committed items', async () => {
  const { session, api, flush, calls } = environment();
  api.loadPreset('B');
  assert.equal(api.getLoadedPresetName(), 'B');
  session.receiveDelta({ presetSelection: { version: 3, activeId: 'a' } });
  assert.equal(api.getLoadedPresetName(), 'A');
  await flush();
  assert.equal(calls.length, 1);
  assert.equal(session.state.presetLibrary.version, 3);
  assert.equal(api.getLoadedPresetName(), 'A');
  assert.deepEqual(api.getPresetNames(), ['in_use', 'A', 'B']);
});

test('preset regex, nested scripts and variables use the same repository and keep character scope separate', async () => {
  const { api, calls, flush } = environment(), type = { type: 'preset' };
  const rules = await api.updateTavernRegexesWith(async values => {
    values[0].enabled = true;
    return values;
  }, type);
  assert.equal(rules[0].enabled, true);
  assert.deepEqual(api.getTavernRegexes({ ...type, name: 'in_use' }), rules);
  assert.equal(api.getTavernRegexes({ type: 'character' })[0].id, 'character');
  api.updateScriptTreesWith(trees => { trees[0].enabled = true; return trees; }, type);
  assert.equal(api.getScriptTrees(type)[0].enabled, true);
  api.replaceVariables({ flag: 'saved' }, type);
  assert.equal(api.getVariables(type).flag, 'saved');
  assert.equal(api.getAllVariables().flag, undefined);
  await flush();
  assert.equal(api.getPreset('A').extensions.tavern_helper.variables.flag, 'saved');
  assert.deepEqual(calls.map(call => call.version), [1, 2, 3]);
  assert.throws(() => api.getScriptTrees({ type: 'global' }));
});

test('updates cannot cross an intervening selection or overwrite a newer edit', async () => {
  const { api, calls, host, flush } = environment();
  const stale = api.getPreset('in_use');
  const update = api.updatePresetWith('in_use', async preset => {
    host().api.loadPreset('B');
    return preset;
  });
  await assert.rejects(update, /changed/);
  await flush();
  await assert.rejects(api.replacePreset('in_use', stale), /Stale/);
  assert.equal(calls.length, 1);
  assert.equal(api.getLoadedPresetName(), 'B');
});

test('failed saves reject, roll back synchronous writes and leave the console usable', async () => {
  const { host, api, errors, flush } = environment();
  const bad = host(async () => { throw new Error('conflict'); }).api;
  bad.loadPreset('B');
  const dependent = api.setPreset('in_use', { settings: { temperature: 0.9 } });
  await assert.rejects(dependent, /failed|changed/);
  await flush();
  assert.equal(api.getLoadedPresetName(), 'A');
  assert.deepEqual(errors, ['conflict']);
  await assert.rejects(bad.setPreset('A', { settings: { temperature: 0.3 } }), /conflict/);
  await api.setPreset('A', { settings: { temperature: 0.1 } });
  assert.equal(api.getPreset('A').settings.temperature, 0.1);
});
