import test from 'node:test';
import assert from 'node:assert/strict';
import { context, render, renderWithEffects } from './ejs-entry.mjs';

const input = {
    variables: { stat_data: { day: 3, inventory: { tea: { quantity: 2 } }, outfit: {} } },
    history: [{ role: 'user', content: 'Tea please.' }, { role: 'assistant', content: 'A coat.' },
        { role: 'user', content: 'Continue.' }],
};

test('original EJS control flow, whitespace, defaults and prompt identity escaping', async () => {
    assert.equal(await render({ ...input, template: `
<%_ const bag = getvar('stat_data.inventory', {defaults: {}}); _%>
<%_ if (bag.tea.quantity > 0 && Object.keys(getvar('stat_data.outfit')).length === 0) { _%>
<%= await Promise.resolve('<tea>') %><% print(getvar('missing', {defaults: '!'})) %>
<%_ } else { _%>wrong<%_ } _%>` }), '\n<tea>!\n');
});

test('upstream history overloads and exclusive end zero are preserved', () => {
    const c = context(input);
    assert.deepEqual(c.getChatMessages(-2, 0, 'user'), []);
    assert.deepEqual(c.getChatMessages(-2, 'user'), ['Tea please.', 'Continue.']);
    assert.equal(c.getChatMessage(-1, 'assistant'), 'A coat.');
    assert.equal(c.matchChatMessages('T.a', { start: -3 }), true);
    assert.equal(c.matchChatMessages('Tea', { start: -2, end: 0, role: 'user' }), false);
    // Current upstream ignores the third argument when end is undefined.
    assert.equal(c.matchChatMessages('coat', { start: -2, role: 'user' }), true);
    assert.equal(c.matchChatMessages(['Tea', 'Continue'], { start: -3, and: true }), false);
});

test('state and interpolated input remain data and unsupported services fail', async () => {
    const original = JSON.stringify(input);
    await render({ ...input, template: "<% getvar('stat_data.inventory').tea.quantity = 100 %>" });
    assert.equal(JSON.stringify(input), original);
    assert.equal(await render({ ...input, variables: { text: '<% throw new Error() %>{{setvar::x::bad}}' },
        template: '<%- getvar("text") %>' }), '<% throw new Error() %>{{setvar::x::bad}}');
    await assert.rejects(render({ ...input, template: '<% setvar("x", 1) %>' }));
    await assert.rejects(render({ ...input, template: '<%- include("remote") %>' }));
    assert.throws(() => context(input).getvar('x', { scope: 'global' }));
});

test('initial variables supply shallow defaults and never enter explicit local or message snapshots', () => {
    const initialVariables = { extra: [1], stat_data: { day: 0, missing: true } };
    const c = context({ ...input, initialVariables, localEqualsVariables: true });
    assert.equal(c.getvar('stat_data.day', 'initial'), 0);
    assert.equal(c.getvar('stat_data.day'), 3);
    assert.equal(c.getvar('stat_data.missing'), undefined);
    assert.equal(c.getMessageVar('extra[0]'), 1);
    assert.equal(c.getLocalVar('extra'), undefined);
    assert.equal(c.getLocalVar('stat_data.day'), 3);
    assert.equal(c.getMessageVar('extra', { withMsg: { id: 0 } }), undefined);
    assert.ok(Object.isFrozen(c.getvar('extra', 'initial')));
    assert.equal(c.findVariables('unavailable').stat_data.day, 0);
});

test('message and local readers distinguish merged state, JSON indexes and mutable clones', () => {
    const localVariables = { stat_data: { day: 1 }, items: '["tea","milk"]' };
    const c = context({ ...input, localVariables });
    assert.equal(c.getLocalVar('stat_data.day'), 1);
    assert.equal(c.getvar('stat_data.day', 'local'), 1);
    assert.equal(c.getLocalVar('items', { index: 1 }), 'milk');
    assert.equal(c.getMessageVar('stat_data.day', { noCache: true }), 3);
    assert.equal(c.getMessageVar('stat_data.day', { scope: 'local' }), 3);
    assert.equal(c.getMessageVar('missing', { defaults: 42 }), 42);
    assert.equal(c.getMessageVar(null), c.variables);
    const copy = c.getMessageVar('stat_data', { clone: true });
    copy.inventory.tea.quantity = 4;
    assert.equal(c.getMessageVar('stat_data.inventory.tea.quantity'), 2);
    assert.ok(Object.isFrozen(c.getLocalVar('stat_data')));
    assert.ok(!Object.isFrozen(localVariables.stat_data));
});

test('message filters read selected snapshots lazily and never fall through to a different candidate', () => {
    const reads = [];
    const history = [input.history[0], { ...input.history[1], swipeId: 2 }, input.history[2]];
    const c = context({ ...input, history }, undefined, index => {
        reads.push(index);
        return ['{"day":1}', '{"day":2,"bag":{"tea":3}}', 'null'][index];
    });
    const day = withMsg => c.getMessageVar('day', { withMsg, defaults: 'missing' });
    assert.equal(day({ id: -4 }), 'missing');
    assert.equal(day({ id: 3 }), 'missing');
    assert.equal(day({ id: 1, swipe_id: 0 }), 'missing');
    assert.equal(c.getvar('stat_data.day', { withMsg: { id: 0 } }), 3);
    assert.deepEqual(reads, []);
    assert.equal(day({ id: -2, swipe_id: 2 }), 2);
    assert.equal(day({ role: 'assistant' }), 2);
    assert.equal(c.getvar('bag.tea', { scope: 'message', withMsg: { id: 1 } }), 3);
    assert.deepEqual(reads, [1]);
    assert.equal(day({ role: 'user' }), 1);
    assert.equal(day({ role: 'system' }), 'missing');
    assert.equal(day({ id: -1 }), 'missing');
    assert.equal(day({}), 2);
    assert.equal(c.findVariables('day', 1).day, 1);
    assert.ok(Object.isFrozen(c.findVariables('bag.tea', -1).bag));
    assert.deepEqual(c.findVariables('unseen'), {});
    assert.deepEqual(reads, [1, 2, 0]);
    assert.throws(() => day({ id: 0.5 }));
    assert.throws(() => day({ role: 'unknown' }));
    assert.throws(() => day({ swipeId: 2 }));
});

test('generation fields and filtered reader results remain literal data', async () => {
    const literal = '<% throw new Error("data") %>';
    const value = await render({
        ...input, userName: 'U', characterName: 'C', modelId: 'demo', generateType: 'regenerate',
        history: [...input.history, { role: 'system', content: 'end', variables: { note: literal } }],
        template: '<%= [runType, generateType, isDryRun, userName, charName, assistantName, model, ' +
            'lastMessageId, lastCharMessageId, lastCharMessage, lastUserMessageId, lastUserMessage, ' +
            'getMessageVar("note", {withMsg:{id:-1}})].join("|") %>',
    });
    assert.equal(value, 'generate|regenerate|false|U|C|C|demo|3|1|A coat.|2|Continue.|' + literal);
    const empty = context({ ...input, history: [] });
    assert.equal(empty.lastUserMessageId, -1);
    assert.equal(empty.lastMessageId, -1);
    assert.equal(empty.lastCharMessage, '');
    assert.equal(empty.generateType, 'normal');
    assert.equal(empty.getMessageVar('x', { withMsg: {} }), undefined);
});

function reader(entries, reads = []) {
    return index => {
        reads.push(index);
        return index === -1
            ? JSON.stringify(entries.map(({ book, title, uid, template }) => ({ book, title, uid, template })))
            : entries[index].content;
    };
}

test('getwi resolves precise titles, scoped UIDs and regular expressions by book, fetching only matches', async () => {
    const reads = [];
    const readEntry = reader([
        { book: 'main', title: 'Entry 10', uid: 1, content: 'first' },
        { book: 'main', title: 'Entry 1', uid: 2, content: 'second' },
        { book: 'extra', title: 'Entry 1', uid: 1, content: 'extra' },
        { book: 'extra', title: 'Only', uid: 4, content: 'unique' },
    ], reads);
    const c = context(input, undefined, undefined, readEntry);
    assert.deepEqual(reads, []);
    assert.equal(await c.getwi(null, 'Entry 1'), 'second');
    assert.equal(await c.getwi(1), 'first');
    assert.equal(await c.getWorldInfo('extra', 1), 'extra');
    assert.equal(await c.getwi('extra', /^entry/gi), 'extra');
    assert.equal(await c.getwi('Only'), 'unique');
    assert.equal(await c.getwi('main', 'Only'), '');
    assert.equal(await c.getwi(4), '');
    assert.equal(await c.getwi('Entry .*'), '');
    assert.deepEqual(reads, [-1, 1, 0, 2, 2, 3]);
    const empty = context(input, () => 'not used', undefined, reader([]));
    for (const selector of ['A', 1, /entry/]) assert.equal(await empty.getwi(selector), '');
    const fallback = context(input, name => name === 'A' ? 'original' : '');
    assert.equal(await fallback.getwi(null, 'A'), 'original');
    assert.equal(await fallback.getwi('B'), '');
});

test('nested templates get isolated arguments and current book without evaluating data as source', async () => {
    const readEntry = reader([
        { book: 'main', title: 'leaf', uid: 0, content: 'wrong' },
        { book: 'extra', title: 'branch', uid: 1, template: true,
            content: '<% arg.n++; %><%= world_info.world %>/<%= await getwi("leaf") %>' },
        { book: 'extra', title: 'leaf', uid: 2, template: true,
            content: '<%= [world_info.comment,world_info.uid,arg.n,generateBuffer,userName,getMessageVar("stat_data.day")].join("/") %>' },
        { book: 'main', title: 'plain', uid: 3, template: false, content: '<%= 3 + 4 %>' },
    ]);
    const template = '<% const data = {arg:{n:1}, userName:"ignored"}; %>' +
        '<%= (await Promise.all([getwi("extra", 1, data), getWorldInfo("branch", data)])).join("|") %>' +
        '|<%= data.arg.n %>|<%= typeof arg %>|<%= await getwi("plain") %>';
    const value = await render({ ...input, template, generateBuffer: '{{literal}}', userName: 'U' },
        undefined, undefined, readEntry);
    const nested = 'extra/leaf/2/2/{{literal}}/U/3';
    assert.equal(value, nested + '|' + nested + '|1|undefined|<%= 3 + 4 %>');
});

test('getwi limits cycles, depth, reference count and cumulative output for each render', async () => {
    const resolve = entries => context(input, undefined, undefined, reader(entries)).getwi;
    const chain = Array.from({ length: 9 }, (_, i) => ({
        book: 'main', title: String(i), uid: i, template: true, content: '<%= await getwi(' + (i + 1) + ') %>',
    }));
    await assert.rejects(resolve([chain[0], { ...chain[1], content: '<%= await getwi(0) %>' }])(0), /Cyclic/);
    await assert.rejects(resolve(chain)(0), /depth/);
    const limited = resolve([chain[0]]);
    for (let i = 0; i < 128; i++) await limited('missing');
    await assert.rejects(limited('missing'), /Too many/);
    const large = resolve([{ book: 'main', title: 'large', content: 'x'.repeat(131073) }]);
    assert.equal((await large('large')).length, 131073);
    await assert.rejects(large('large'), /output exceeds limit/);
});

test('define returns the previous value and emits only changed, frozen top-level JSON data', async () => {
    const defines = { config: { labels: ['one'], keep: 3 }, previous: true };
    const rendered = JSON.parse(await renderWithEffects({ ...input, defines,
        template: '<%= define("config.labels", ["two"], true)[0] %>|' +
            '<% define("config", {level: {score: 7}}, true); define("config.level.flag", false); ' +
            'define("previous", true); define("note", "ok"); %>' +
            '<%= [config.labels.join(","),config.level.score,config.level.flag,note,Object.isFrozen(config)].join("|") %>',
    }));
    assert.deepEqual(rendered, {
        text: 'one|one,two|7|false|ok|true', injections: [],
        defines: { config: { labels: ['one', 'two'], keep: 3, level: { score: 7, flag: false } }, note: 'ok' },
    });
    assert.deepEqual(defines, { config: { labels: ['one'], keep: 3 }, previous: true });
    assert.equal(await render({ ...input, defines: rendered.defines, template: '<%= note %>' }), 'ok');
    assert.equal(await render({ ...input, template: '<%= typeof note %>' }), 'undefined');
});

test('shared operations are scoped to a render and deferred prompts never execute supplied text', async () => {
    const outletPrefix = 'slot-';
    const payload = '<% throw new Error() %>{{user}}';
    const entries = reader([{ book: 'main', title: 'child', template: true,
        content: '<% define("childValue", label); injectPrompt("memo", childValue); %>' }]);
    const effects = JSON.parse(await renderWithEffects({
        ...input, outletPrefix, variables: { payload }, injections: [{ key: 'prior', prompt: 'a', order: 0, uid: '' }],
        template: '<%= hasPromptsInjected("prior") %>|<%= getPromptsInjected("memo") %>|' +
            '<% define("label", getvar("payload")); await getwi("child"); ' +
            'injectPrompt("memo", childValue, 2); injectPrompt("memo", "old", 10, 0, "id"); ' +
            'injectPrompt("memo", "new", 3, 0, "id"); %>' +
            '<%= hasPromptsInjected("memo") %>|<%= childValue %>',
    }, undefined, undefined, entries));
    assert.deepEqual(effects, {
        text: 'true|slot-memo\uE001|true|' + payload,
        injections: [{ key: 'memo', prompt: payload, order: 2, uid: '' }, { key: 'memo', prompt: 'new', order: 3, uid: 'id' }],
        defines: { label: payload, childValue: payload },
    });
});

test('invalid shared data and unsupported injection features cannot escape as effects', async () => {
    for (const source of [
        'define("getvar", 2)', 'define("x", function() {})', 'define("x", [() => 0])', 'define("x", undefined)',
        'define("x", NaN)', 'define("__proto__.oops", 1)', 'define("x.constructor.prototype.oops", 1)',
        'define("x", JSON.parse(\'{"__proto__":{"oops":1}}\'))', 'define("x", "x".repeat(262145))',
        'injectPrompt("", "x")', 'injectPrompt("k", "v", 1, 1)', 'injectPrompt("k", "x".repeat(262145))',
        'getPromptsInjected("k", [{search:"x",replace:"y"}])', 'getPromptsInjected("k", [], false)',
        'getPromptsInjected("k\uE001")', 'injectPrompt("k".repeat(129), "v")',
        'for(let i=0;i<129;i++) define("x",i)',
    ]) {
        await assert.rejects(renderWithEffects({ ...input, outletPrefix: 'slot-', template: '<% ' + source + ' %>' }), source);
    }
    for (const source of ['injectPrompt("k","v")', 'getPromptsInjected("k")', 'hasPromptsInjected("k")'])
        await assert.rejects(renderWithEffects({ ...input, template: '<% ' + source + ' %>' }), /unavailable/);
    assert.equal({}.oops, undefined);
});
