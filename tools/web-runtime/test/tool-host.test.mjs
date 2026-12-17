import test from 'node:test';
import assert from 'node:assert/strict';
import { createContext, runInContext } from 'node:vm';
import { fileURLToPath } from 'node:url';
import { build } from 'esbuild';

// Run the IIFE in a fresh realm without Node or DOM globals, just as a tool invocation does.
const bundle = (await build({ entryPoints: [fileURLToPath(new URL('../src/tool-host.mjs', import.meta.url))],
  bundle: true, format: 'iife', globalName: 'PlayerToolHost', target: 'es2020', write: false })).outputFiles[0].text;
const snapshot = () => ({
  conversationId: 'dialog', userName: 'Guest', characterName: 'Guide', character: { description: 'Shopkeeper' },
  chatVariables: { score: 2 }, scriptVariables: {}, chatMetadata: { scene: 'shop' },
  messages: [{ message_id: 0, turnId: 'floor', variantId: 'first', name: 'Guide', role: 'assistant', message: 'Hi',
    is_hidden: false, data: { color: 'red' }, extra: {}, swipe_id: 0, swipes: ['Hi'], swipes_data: [{ color: 'red' }] }],
  worldbooks: [{ name: 'Book', enabled: true, entries: [{ uid: 42, content: 'Start' }] }],
  presetLibrary: { version: 1, activeId: 'one', items: { one: { name: 'Active', preset: {
    prompts: [{ id: 'chatHistory' }], extensions: { tavern_helper: { scripts: [], variables: { volume: 1 } } },
  } } } },
});

function environment(reply = () => { throw new Error('Unexpected native call'); }, initial = snapshot()) {
  const calls = [];
  const context = createContext({ __playerToolRequest(method, wire) {
    assert.equal(typeof method, 'string');
    assert.equal(typeof wire, 'string');
    const args = JSON.parse(wire);
    calls.push([method, args]);
    return JSON.stringify(reply(method, args));
  } });
  const run = source => runInContext(source, context);
  run('delete Object.hasOwn; delete globalThis.console');
  run(bundle);
  const control = run('PlayerToolHost.install(' + JSON.stringify(initial) + ', {})');
  return { control, run, calls };
}

test('helper and ST aliases expose only a read-only context for the current snapshot', () => {
  const { run, control } = environment();
  assert.equal(run('window === globalThis && TavernHelper.getChatMessages === getChatMessages'), true);
  assert.equal(run('typeof __playerToolRequest + typeof process + typeof fetch + typeof document'), 'undefined'.repeat(4));
  assert.equal(run('const ctx = SillyTavern.getContext(); ctx.name1 + ctx.name2'), 'GuestGuide');
  assert.equal(run('ctx.getCurrentChatId()'), 'dialog');
  assert.equal(run('ctx.characters[ctx.characterId].description'), 'Shopkeeper');
  assert.equal(run('_.get(ctx.chat[0], "variables[0].color")'), 'red');
  assert.equal(run('ctx.chatMetadata.scene'), 'shop');
  assert.throws(() => run('"use strict"; ctx.chat[0].mes = "spoof"'), /read only|readonly/i);
  assert.equal(run('getChatMessages("0-{{lastMessageId}}")[0].message'), 'Hi');
  const next = snapshot();
  next.messages[0] = { ...next.messages[0], role: 'system', is_hidden: true, message: 'Secret' };
  control.receive(next);
  assert.equal(run('ctx.chat[0].is_system && ctx.chat[0].extra.type === "narrator" && ctx.chat[0].mes'), 'Secret');
});

test('variable writes commit before synchronous macros, flush includes async updater writes', async () => {
  let score = 2;
  const { run, calls, control } = environment((method, args) => {
    if (method === 'macros.substitute') return { value: args.text.replace('{{score}}', String(score)) };
    score = args.data.score;
    return { snapshot: { chatVariables: args.data } };
  });
  assert.equal(run('replaceVariables({score:3})'), undefined);
  assert.equal(run('substitudeMacros("Score {{score}}")'), 'Score 3');
  run('updateVariablesWith(async values => { await Promise.resolve(); return {score:values.score+1}; })');
  await control.flush();
  assert.equal(run('SillyTavern.getContext().substituteParams("{{score}}")'), '4');
  assert.equal(run('SillyTavern.chatMetadata.variables.score'), 4);
  assert.deepEqual(calls, [
    ['variables.replace', { type: 'chat', data: { score: 3 } }], ['macros.substitute', { text: 'Score {{score}}' }],
    ['variables.replace', { type: 'chat', data: { score: 4 } }], ['macros.substitute', { text: '{{score}}' }],
  ]);
});

test('message edits and both world book shapes read back committed data', async () => {
  const state = snapshot();
  const { run, control, calls } = environment((method, args) => {
    if (method === 'messages.set') {
      state.messages[0].message = args.messages[0].message;
      return { snapshot: { messages: state.messages } };
    }
    if (method === 'worldbook.entries.read') return { value: state.worldbooks[0].entries };
    state.worldbooks[0].entries = args.entries;
    return { snapshot: { worldbooks: state.worldbooks } };
  });
  await run('setChatMessages([{message_id:0,message:"Updated"}])');
  assert.equal(run('SillyTavern.chat[0].mes'), 'Updated');
  await run('updateWorldbookWith("Book", async entries => [{...entries[0], content:getChatMessages(-1)[0].message}])');
  await control.flush();
  assert.equal((await run('getWorldbook("Book")'))[0].content, 'Updated');
  assert.equal((await run('getLorebookEntries("Book")'))[0].content, 'Updated');
  assert.deepEqual(calls.map(([method]) => method), ['messages.set', 'worldbook.entries.replace', 'worldbook.entries.read']);
});

test('presets stay read-only, unavailable capabilities cannot silently succeed', () => {
  const { run } = environment();
  assert.equal(run('getLoadedPresetName()'), 'Active');
  assert.equal(run('isPresetPlaceholderPrompt(getPreset("in_use").prompts[0])'), true);
  assert.equal(run('getVariables({type:"preset"}).volume'), 1);
  for (const call of ['generate({})', 'triggerSlash("/command")', 'loadPreset("Active")',
    'replaceVariables({volume:1},{type:"preset"})', 'replaceScriptButtons([])', 'eventOn("chat", () => {})']) {
    assert.throws(() => run(call), /Unsupported tool host/);
  }
  assert.throws(() => run('getVariables({type:"script", script_id:"other"})'), /Unavailable script scope/);
  const missing = snapshot();
  delete missing.presetLibrary;
  assert.throws(() => environment(undefined, missing).run('getPresetNames()'), /Unsupported preset library/);
});

test('native failures and missing write receipts stop the session and surface at flush', async () => {
  const denied = environment(() => ({ error: 'Not authorized' }));
  assert.throws(() => denied.run('replaceVariables({})'), /Not authorized/);
  await assert.rejects(denied.control.flush(), /Not authorized/);
  const incomplete = environment(() => ({ value: null }));
  await assert.rejects(incomplete.run('setChatMessages([])'), /Missing snapshot/);
  await assert.rejects(incomplete.control.flush(), /Missing snapshot/);
});
