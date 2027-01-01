import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { chromium } from 'playwright-core';

const root = 'https://player.invalid', origin = 'https://card.test', epoch = 'render';
const message = (display, index, extra = {}) => ({ id: 'm' + index, turnId: 't' + index, variantId: 'v' + index, message_id: index,
  name: 'Actor', role: 'assistant', status: 'COMPLETE', message: display, display, data: {}, extra: {},
  swipes: [display], swipes_data: [{}], swipes_info: [{}], swipe_id: 0, is_hidden: false, reasoning: [], ...extra });

// Host stand-in: the shell only reaches native through PlayerBridge, answered here by a binding.
async function open(browser, viewport, displays, options = {}) {
  const page = await browser.newPage({ viewport });
  const frames = new Map(), created = []; let serial = 0, snapshot;
  const build = list => ({ conversationId: 'c', revision: 'r0', chatVariables: {}, scriptVariables: {}, draft: '', mvu: null,
    worldbooks: [], program: { sources: [] }, presetProgram: { sources: [] }, presetHash: 'preset', messages: list });
  snapshot = build(displays);
  const flags = { busy: false, running: false };
  await page.exposeBinding('_testPost', async (_, raw) => {
    const req = JSON.parse(raw); let result = null;
    if (req.method === 'ready') await page.evaluate(data => Player.receive(data), { type: 'snapshot', epoch, snapshot, flags });
    else if (req.method === 'frame.create') {
      const token = String(++serial);
      const target = snapshot.messages.find(value => value.id === req.args.messageId);
      created.push({ token, kind: req.args.kind });
      frames.set(token, { html: req.args.html, kind: req.args.kind, actor: { id: token, turnId: target?.turnId, variantId: target?.variantId },
        snapshot: req.args.kind === 'session' ? snapshot : undefined, epoch, rootOrigin: root, viewportHeight: 700 });
      result = { token, url: origin + '/frame/' + token };
    } else if (req.method === 'frame.dispose') frames.delete(req.args.token);
    else throw new Error('Unexpected request ' + req.method);
    await page.evaluate(data => Player.receive(data), { type: 'result', id: req.id, result });
  });
  await page.addInitScript(() => { if (location.origin === 'https://player.invalid') window.PlayerBridge = { postMessage: raw => window._testPost(raw) }; });
  await page.route('**/*', async route => {
    const url = new URL(route.request().url());
    let body, type;
    if (url.pathname.startsWith('/frame/')) {
      const config = frames.get(url.pathname.split('/').at(-1));
      if (!config) { await route.fulfill({ status: 404, body: '' }); return; }
      await options.beforeFrame?.(config);
      body = (await readFile('build/app-assets/web/parent.html', 'utf8')).replace('__PLAYER_CONFIGURATION__', () => JSON.stringify(config).replaceAll('<', '\\u003c'));
      type = 'text/html';
    } else {
      const name = url.pathname.split('/').at(-1);
      body = await readFile('build/app-assets/web/' + name);
      type = name.endsWith('.html') ? 'text/html' : name.endsWith('.css') ? 'text/css' : 'application/javascript';
    }
    await route.fulfill({ status: 200, contentType: type, body });
  });
  await page.goto(root + '/web/index.html');
  return { page, created,
    messages: () => snapshot.messages,
    set: async (list, turnGuidance) => {
      snapshot = build(list);
      await page.evaluate(data => Player.receive(data), { type: 'snapshot', epoch, snapshot, flags, turnGuidance });
    } };
}

// The author page runs inside parent.html, so it is the nested frame reached through its own DOM.
async function authorFrame(page, selector) {
  for (let i = 0; i < 200; i++) {
    for (const candidate of page.frames()) {
      if (candidate.url() !== 'about:srcdoc') continue;
      try { if (await candidate.locator(selector).count()) return candidate; } catch {}
    }
    await new Promise(resolve => setTimeout(resolve, 20));
  }
  throw new Error('Author frame with ' + selector + ' not found');
}
// Addresses the newest page frame through its own parent URL, so a rebuilt page can never be
// confused with the frame it replaced.
async function rebuilt(page, created) {
  const token = created.filter(item => item.kind === 'page').at(-1)?.token;
  for (let i = 0; i < 200; i++) {
    const parent = page.frames().find(candidate => candidate.url() === origin + '/frame/' + token);
    for (const child of parent?.childFrames() ?? []) {
      try { if (child.url() === 'about:srcdoc' && await child.locator('#slot').count()) return child; } catch {}
    }
    await new Promise(resolve => setTimeout(resolve, 20));
  }
  throw new Error('Rebuilt author frame not found for token ' + token);
}
const pages = created => created.filter(item => item.kind === 'page').length;
const wait = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));

test('turn guidance remains private, literal and expandable across later replies', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const user = message('Look outside.', 0, { role: 'user' });
    const { page, created, set } = await open(browser, { width: 420, height: 700 }, [user]);
    await page.waitForSelector('article');
    const session = page.frame({ name: 'player_author_session' });
    await session.evaluate(() => {
      window.received = [];
      window.addEventListener('message', event => window.received.push(event.data));
    });
    const hint = 'Private direction\n**Quietly** <img src="not-an-image"> {{user}}';
    await set([user], { m0: hint });
    const first = page.locator('article').first();
    const summary = first.locator('.turn-guidance > summary');
    await summary.waitFor();
    assert.equal(await summary.textContent(), '本轮提示');
    assert.equal(await first.locator('.message-segment').innerText(), 'Look outside.');
    assert.equal(await first.locator('.message-edit').count(), 1);
    assert.equal(await first.locator('.turn-guidance > div').isVisible(), false);
    await summary.click();
    assert.equal(await first.locator('.turn-guidance > div').innerText(), hint);
    assert.equal(await first.locator('.turn-guidance img, .turn-guidance strong').count(), 0);

    const reply = message('It is raining.', 1, { status: 'STREAMING' });
    const second = message('Open the door.', 2, { role: 'user' });
    const delta = updates => page.evaluate(data => Player.receive(data), {
      type: 'delta', epoch, changes: {}, flags: { busy: false, running: false }, messages: [], ...updates,
    });
    await delta({ messages: [reply], order: ['t0', 't1'], flags: { busy: true, running: true } });
    await page.waitForSelector('article .status');
    assert.equal(await first.locator('.turn-guidance > div').isVisible(), true);
    await delta({ messages: [{ ...reply, status: 'COMPLETE' }, second], order: ['t0', 't1', 't2'],
      turnGuidance: { m0: hint, m2: 'Private continuation' } });
    const last = page.locator('article').nth(2);
    assert.equal(await last.locator('.message-segment').innerText(), second.display);
    await last.locator('summary').click();
    assert.equal(await last.locator('.turn-guidance > div').innerText(), 'Private continuation');
    assert.equal(await first.locator('.turn-guidance > div').isVisible(), true);
    await summary.click();
    assert.equal(await first.locator('.turn-guidance > div').isVisible(), false);
    assert.equal(created.length, 1);
    await session.waitForFunction(() => window.received.some(p => p.type === 'delta' && p.order?.length === 3));
    assert.doesNotMatch(await session.evaluate(() => JSON.stringify(window.received)), /Private|turnGuidance/);

    await delta({ turnGuidance: {} });
    await page.waitForSelector('article .turn-guidance', { state: 'detached' });
  } finally { await browser.close(); }
});

test('tail deltas keep earlier history and publish swipe, completion and settled events in order', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const history = Array.from({ length: 200 }, (_, i) => message('row ' + i, i));
    const { page } = await open(browser, { width: 420, height: 700 }, history);
    await page.waitForFunction(() => document.querySelectorAll('article').length === 50);
    const session = page.frame({ name: 'player_author_session' });
    await session.evaluate(() => {
      window.before = PlayerAuthorSession.state.messages;
      window.events = [];
      addEventListener('message', ({ data }) => {
        if (data.type === 'event') events.push(data);
      });
    });
    const candidate = (text, status) => message(text, 199, { variantId: 'second', status, swipe_id: 1,
      swipes: ['row 199', text], swipes_data: [{}, {}], swipes_info: [{}, {}] });
    await page.evaluate(({ epoch, updates }) => {
      for (const [index, row] of updates.entries()) {
        const running = Boolean(row);
        Player.receive({ type: 'delta', epoch, flags: { busy: running, running }, messages: row ? [row] : [],
          changes: { revision: 'r' + (index + 1), generating: running, ...(row?.status === 'COMPLETE' ? { mvu: { score: 4 } } : {}) } });
      }
    }, { epoch, updates: [candidate('A', 'STREAMING'), candidate('AB', 'STREAMING'), candidate('ABC', 'COMPLETE'), null] });
    await session.waitForFunction(() => events.some(event => event.name === 'generation_ended'), null, { polling: 100 });
    assert.deepEqual(await session.evaluate(() => {
      const view = PlayerAuthorSession.state;
      return {
        old: before.at(-1).message, current: view.messages.at(-1).message, all: view.messages.length,
        events: events.filter(event => ['message_swiped', 'message_updated', 'mag_variable_update_ended',
          'player_history_settled', 'message_received', 'generation_ended'].includes(event.name)).map(event => event.name),
      };
    }), { old: 'row 199', current: 'ABC', all: 200, events: ['message_swiped', 'message_updated',
      'mag_variable_update_ended', 'player_history_settled', 'message_received', 'generation_ended'] });
    assert.equal(await page.locator('article').last().locator('.message-segment').innerText(), 'ABC');
  } finally { await browser.close(); }
});

test('history restart deltas remove the old suffix before adding a new reply', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const initial = ['opening', 'old question', 'old answer', 'later question', 'later answer']
      .map((text, index) => message(text, index, { role: index % 2 ? 'user' : 'assistant' }));
    const { page } = await open(browser, { width: 420, height: 700 }, initial);
    await page.waitForFunction(() => document.querySelectorAll('#messages article').length === 5);
    const edited = message('edited question', 1, { role: 'user' });
    const reply = message('new answer', 5);
    await page.evaluate(({ edited, reply, epoch }) => {
      Player.receive({ type: 'delta', epoch, changes: { revision: 'r1' }, messages: [edited],
        order: ['t0', 't1'], flags: { busy: true, running: true } });
      Player.receive({ type: 'delta', epoch, changes: { revision: 'r2' }, messages: [reply],
        order: ['t0', 't1', 't5'], flags: { busy: false, running: false } });
    }, { edited, reply, epoch });
    await page.waitForFunction(() => document.querySelectorAll('#messages article').length === 3 &&
      document.getElementById('messages').textContent.includes('new answer'));
    const text = await page.locator('#messages').innerText();
    assert.match(text, /edited question/);
    assert.doesNotMatch(text, /old question|old answer|later question|later answer/);
    assert.equal((text.match(/new answer/g) ?? []).length, 1);
  } finally { await browser.close(); }
});

const tall = 'Filler\n\n<div style="height:900px">filler block</div>';
const rich = extra => `Intro ${extra}\n\n<div id="tall" style="height:520px">tall</div>`;
const fence = prose => prose + '\n\n```html\n<body><input id="field"><div id="hit">hit</div>' +
  '<script>window.boots=(window.boots||0)+1;window.stamp=Math.random();</script></body>\n```';

// Samples geometry from the observer, the scroll listener and every animation frame. A reader who
// loses the document height between two frames is only visible in this trace.
async function watch(page) {
  await page.evaluate(() => {
    window.__trace = [];
    const record = () => window.__trace.push({ h: document.documentElement.scrollHeight, y: Math.round(window.scrollY) });
    new MutationObserver(record).observe(document.getElementById('messages'),
      { childList: true, subtree: true, characterData: true, attributes: true, attributeFilter: ['style'] });
    window.addEventListener('scroll', record, { passive: true });
    const tick = () => { record(); window.__raf = requestAnimationFrame(tick); };
    tick();
  });
}
const drain = page => page.evaluate(() => { const trace = window.__trace; window.__trace = []; return trace; });
const geometry = page => page.evaluate(() => ({ h: document.documentElement.scrollHeight, y: Math.round(window.scrollY) }));
const lowest = (values, start) => values.reduce((low, value) => Math.min(low, value), start);

test('a mixed display projection mounts both pages after completion and retires them on preset change', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const raw = '<scene>Morning</scene>\n<story>Walk</story>\n<action>Garden</action>';
    const display = ['<div id="time">Morning</div>', '```', '<head><title>Story</title></head><p id="story">Walk</p>', '```',
      '> ```html', '> <body><button id="option">Garden</button><script>window.literal="$&"</script></body>', '> ```',
      '', 'After the options.'].join('\n');
    const update = (display, status) => message(raw, 0, { display, status });
    const { page, created, set } = await open(browser, { width: 420, height: 700 }, [update(display, 'STREAMING')]);
    await page.waitForFunction(() => document.querySelectorAll('article .runtime-loading').length === 2);
    assert.equal(pages(created), 0);
    await set([update(display, 'COMPLETE')]);
    assert.equal(await (await authorFrame(page, '#time')).locator('#time').innerText(), 'Morning');
    assert.equal(await (await authorFrame(page, '#story')).locator('#story').innerText(), 'Walk');
    assert.equal(await (await authorFrame(page, '#option')).evaluate(() => window.literal), '$&');
    assert.equal(pages(created), 2);
    assert.match(await page.locator('article').innerText(), /After the options/);
    await set([update('Walk to the garden.', 'COMPLETE')]);
    await page.waitForFunction(() => document.querySelectorAll('article iframe').length === 1);
    const remaining = await authorFrame(page, 'p');
    await remaining.waitForFunction(() => document.body.textContent.includes('Walk to the garden.'));
  } finally { await browser.close(); }
});

test('streaming rich updates keep the document height and a bottom reader in place', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const { page, messages, set } = await open(browser, { width: 420, height: 700 }, [message(tall, 0), message(rich('start'), 1)]);
    await page.waitForFunction(() => { const items = [...document.querySelectorAll('article iframe:not(.frame-pending)')];
      return items.length === 2 && items.every(item => parseFloat(item.style.height) > 100); });
    await page.evaluate(() => { window.scrollTo(0, document.documentElement.scrollHeight); window.dispatchEvent(new Event('scroll')); });
    assert.equal(await page.evaluate(() => document.getElementById('bottom').hidden), true);
    await wait(150);
    await watch(page);
    for (let i = 0; i < 8; i++) {
      const before = await geometry(page); await drain(page);
      const list = messages();
      await set([list[0], { ...list[1], display: rich('t' + i), message: rich('t' + i) }]);
      await wait(200);
      const trace = await drain(page), after = await geometry(page);
      assert.ok(lowest(trace.map(item => item.h), before.h) >= before.h - 40,
        `update ${i} dropped the document height: ${before.h} -> ${lowest(trace.map(item => item.h), before.h)}`);
      assert.ok(lowest(trace.map(item => item.y), before.y) >= before.y - 40,
        `update ${i} pulled the bottom reader up: ${before.y} -> ${lowest(trace.map(item => item.y), before.y)}`);
      assert.ok(after.y >= before.y - 40, `update ${i} left the bottom reader at ${after.y} (was ${before.y})`);
      assert.equal(await page.evaluate(() => document.getElementById('bottom').hidden), true);
    }
    // A reader 200px above the bottom keeps both the position and the return-to-latest control.
    const away = await page.evaluate(() => { window.scrollTo(0, document.documentElement.scrollHeight - window.innerHeight - 200);
      window.dispatchEvent(new Event('scroll')); return { y: Math.round(window.scrollY), hidden: document.getElementById('bottom').hidden }; });
    assert.equal(away.hidden, false);
    await wait(150);
    const list = messages();
    await set([list[0], { ...list[1], display: rich('away'), message: rich('away') }]);
    await wait(300);
    const after = await page.evaluate(() => ({ y: Math.round(window.scrollY), hidden: document.getElementById('bottom').hidden }));
    assert.ok(Math.abs(after.y - away.y) <= 4, `a history reader moved from ${away.y} to ${after.y}`);
    assert.equal(after.hidden, false);
  } finally { await browser.close(); }
});

test('prose and reasoning updates keep the mounted author page, its input and its listeners', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const { page, created, messages, set } = await open(browser, { width: 420, height: 700 }, [message(fence('Prose A'), 0)]);
    let frame = await authorFrame(page, '#field');
    await frame.locator('#field').fill('unsaved text');
    const before = await frame.evaluate(() => {
      window.marker = Math.random(); window.clicks = 0;
      document.getElementById('hit').addEventListener('click', () => { window.clicks++; });
      document.getElementById('hit').click();
      return { stamp: window.stamp, marker: window.marker, clicks: window.clicks, value: document.getElementById('field').value };
    });
    assert.equal(before.clicks, 1);
    const state = async () => {
      const live = await authorFrame(page, '#field');
      return live.evaluate(() => { const before = window.clicks; document.getElementById('hit').click();
        return { survived: window.clicks === before + 1, stamp: window.stamp, marker: window.marker,
          value: document.getElementById('field').value, boots: window.boots }; });
    };
    const kept = { stamp: before.stamp, marker: before.marker, value: before.value, boots: 1, survived: true };
    // Prose-only change: the fenced page source is identical, so its DOM, input and listeners stay.
    let list = messages();
    await set([{ ...list[0], display: fence('Prose B'), message: fence('Prose B') }]);
    await wait(300);
    assert.deepEqual(await state(), kept);
    // Reasoning-only change: the thought block is rewritten, the page is untouched.
    list = messages();
    await set([{ ...list[0], reasoning: ['thought one'] }]);
    await wait(300);
    assert.deepEqual(await state(), kept);
    // A repeated snapshot is a no-op for the page as well.
    await set(messages());
    await wait(300);
    assert.deepEqual(await state(), kept);
    assert.equal(pages(created), 1);
    assert.equal(await page.locator('article details div').textContent(), 'thought one');
  } finally { await browser.close(); }
});

test('only the trusted shell shows the model while a reply streams', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const reply = message('A', 0, { status: 'STREAMING' });
    const { page } = await open(browser, { width: 360, height: 700 }, [reply]);
    const status = page.locator('article .status');
    assert.equal(await status.textContent(), '正在生成…');
    const session = page.frame({ name: 'player_author_session' });
    await session.evaluate(() => {
      window.received = [];
      window.addEventListener('message', event => window.received.push(event.data));
    });
    const model = 'Sample <img src="not-an-image"> ' + 'X'.repeat(100);
    const update = messages => page.evaluate(data => Player.receive(data), {
      type: 'delta', epoch, changes: {}, messages, flags: { busy: true, running: true, streamingModelName: model },
    });
    await update([]);
    await status.locator('.streaming-model').waitFor();
    assert.equal(await status.textContent(), '正在生成… · ' + model);
    assert.equal(await status.locator('img').count(), 0);
    assert.equal(await status.evaluate(el => el.scrollWidth > el.clientWidth && getComputedStyle(el).textOverflow === 'ellipsis'), true);
    await update([{ ...reply, status: 'CANCELLED' }]);
    await page.waitForFunction(() => document.querySelector('article .status')?.textContent === '已停止');
    await update([{ ...reply, status: 'COMPLETE' }]);
    await status.waitFor({ state: 'detached' });
    await session.waitForFunction(() => window.received.some(p => p.type === 'delta' && p.messages[0]?.status === 'COMPLETE'));
    assert.doesNotMatch(await session.evaluate(() => JSON.stringify(window.received)), /streamingModelName|Sample/);
  } finally { await browser.close(); }
});

test('status text and the page placeholder follow the message status independently', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const { page, created, messages, set } = await open(browser, { width: 420, height: 700 },
      [message(fence('Waiting'), 0, { status: 'STREAMING' })]);
    await page.waitForFunction(() => document.querySelector('article .status')?.textContent === '正在生成…');
    assert.deepEqual(await page.evaluate(() => { const row = document.querySelector('article');
      row.querySelector('.status').dataset.probe = 'kept'; row.querySelector('.runtime-loading').dataset.probe = 'kept';
      return { status: row.querySelector('.status').textContent, waiting: row.querySelector('.runtime-loading').textContent,
        frames: row.querySelectorAll('iframe').length }; }),
      { status: '正在生成…', waiting: '回复完成后显示交互界面', frames: 0 });
    const expected = { CANCELLED: ['已停止', '已停止生成，交互界面未装载'], INTERRUPTED: ['生成已中断', '生成已中断，交互界面未装载'],
      ERROR: ['生成失败', '生成失败，交互界面未装载'],
      PARTIAL: ['已达到模型输出上限', '回复不完整，交互界面未装载'] };
    for (const [status, [label, waiting]] of Object.entries(expected)) {
      const list = messages();
      await set([{ ...list[0], status, replyNotice: status === 'PARTIAL' ? '已达到模型输出上限' : undefined }]);
      await wait(200);
      assert.deepEqual(await page.evaluate(() => { const row = document.querySelector('article');
        return { status: row.querySelector('.status').textContent, waiting: row.querySelector('.runtime-loading').textContent,
          statusKept: row.querySelector('.status').dataset.probe, waitingKept: row.querySelector('.runtime-loading').dataset.probe,
          frames: row.querySelectorAll('iframe').length }; }),
        { status: label, waiting, statusKept: 'kept', waitingKept: 'kept', frames: 0 });
    }
    const list = messages();
    await set([{ ...list[0], status: 'COMPLETE' }]);
    await page.waitForFunction(() => document.querySelector('article iframe:not(.frame-pending)')?.style.height);
    assert.deepEqual(await page.evaluate(() => { const row = document.querySelector('article');
      return { status: row.querySelector('.status'), loading: row.querySelector('.runtime-loading'), frames: row.querySelectorAll('iframe').length,
        name: row.querySelector('header span').textContent }; }),
      { status: null, loading: null, frames: 1, name: 'Actor' });
    assert.equal(pages(created), 1);
  } finally { await browser.close(); }
});

test('a candidate or page source change rebuilds the mounted author page', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const page1 = 'Doc One\n\n```html\n<body><p id="slot">one</p><script>window.stamp=Math.random();</script></body>\n```';
    const page2 = 'Doc Two\n\n```html\n<body><p id="slot">two</p><script>window.stamp=Math.random();</script></body>\n```';
    const { page, created, messages, set } = await open(browser, { width: 420, height: 700 }, [message(page1, 0)]);
    let frame = await authorFrame(page, '#slot');
    await frame.waitForFunction(() => document.getElementById('slot').textContent === 'one');
    const first = await frame.evaluate(() => window.stamp);
    assert.equal(pages(created), 1);
    // A new candidate invalidates the mounted page even though its rendered source is identical.
    let list = messages();
    await set([{ ...list[0], variantId: 'v0-2' }]);
    frame = await rebuilt(page, created);
    await frame.waitForFunction(() => document.getElementById('slot').textContent === 'one');
    await frame.waitForFunction(stamp => typeof window.stamp === 'number' && window.stamp !== stamp, first);
    assert.equal(pages(created), 2);
    // A changed fenced source rebuilds the page as well.
    list = messages();
    await set([{ ...list[0], variantId: 'v0-3', display: page2, message: page2 }]);
    frame = await rebuilt(page, created);
    await frame.waitForFunction(() => document.getElementById('slot').textContent === 'two');
    assert.equal(pages(created), 3);
    assert.equal(await page.locator('article iframe').count(), 1);
    assert.equal(await page.locator('article .runtime-loading').count(), 0);
    assert.equal(await page.locator('article .status').count(), 0);
  } finally { await browser.close(); }
});

// 普通 Markdown 含表格、图片或内联 HTML 时整段正文落在 static 帧，帧内改用与主壳同一份排版基线；
// 作者自己的样式在文档里更靠后，仍然覆盖基线。
test('a static frame keeps the shell prose baseline while author styles still win', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const prose = 'Ordinary paragraph.\n\n| Name | Value |\n| --- | --- |\n| Alpha | 1 |\n| Beta | 2 |';
    // 段首的 <style> 会被整文档解析提升进 <head>，只序列化 body 会整块丢掉；内容中间的则留在 body。
    // 两个位置都必须生效，并且都压过基线（基线里没有 !important）。
    const styled = '<style>#lead-quote{border-left-width:7px;border-left-style:solid}</style>\n\n' +
      'Author paragraph.\n\n' +
      '<div id="tint" style="color:rgb(1, 2, 3);font-size:30px">Author styled text</div>\n\n' +
      '<style>#inner-quote{border-left-width:9px;border-left-style:solid}</style>\n\n' +
      '<blockquote id="lead-quote">Lead style block</blockquote>\n\n' +
      '<blockquote id="inner-quote">Inner style block</blockquote>\n\n' +
      '<blockquote id="quote" style="border-left:0">Author blockquote</blockquote>\n\n' +
      '<blockquote id="baseline-quote">Baseline blockquote</blockquote>';
    const authorPage = 'Doc\n\n```html\n<body><p id="author-page">Author page</p></body>\n```';
    const { page } = await open(browser, { width: 420, height: 700 }, [message(prose, 0), message(styled, 1), message(authorPage, 2)]);
    const sampled = frame => frame.evaluate(() => {
      const body = getComputedStyle(document.body), cell = document.querySelector('td');
      return { fontFamily: body.fontFamily, lineHeight: body.lineHeight, fontSize: body.fontSize,
        border: cell ? [getComputedStyle(cell).borderTopWidth, getComputedStyle(cell).borderTopStyle].join(' ') : null,
        scripts: document.querySelectorAll('script').length, host: typeof getVariables };
    });
    const proseFrame = await authorFrame(page, 'td');
    for (let i = 0; i < 100 && !(await sampled(proseFrame)).border?.startsWith('1px'); i++) await wait(20);
    const frame = await sampled(proseFrame);
    const shell = await page.evaluate(() => { const body = getComputedStyle(document.querySelector('article .message-segment'));
      return { fontFamily: body.fontFamily, lineHeight: body.lineHeight, fontSize: body.fontSize }; });
    assert.match(frame.fontFamily, /\bserif\b/);
    assert.equal(frame.fontFamily, shell.fontFamily);
    assert.equal(frame.lineHeight, shell.lineHeight);
    assert.equal(frame.fontSize, shell.fontSize);
    assert.equal(frame.border, '1px solid');
    assert.equal(frame.scripts, 1); // 基线只多一个 <link>：static 帧仍然没有第二个脚本，也没有宿主接口。
    assert.equal(frame.host, 'undefined');
    const styledFrame = await authorFrame(page, '#tint');
    assert.deepEqual(await styledFrame.evaluate(() => {
      const computed = id => getComputedStyle(document.getElementById(id));
      return { color: computed('tint').color, fontSize: computed('tint').fontSize,
        quote: computed('quote').borderLeftWidth, baseline: computed('baseline-quote').borderLeftWidth,
        lead: computed('lead-quote').borderLeftWidth, inner: computed('inner-quote').borderLeftWidth };
    }), { color: 'rgb(1, 2, 3)', fontSize: '30px', quote: '0px', baseline: '3px', lead: '7px', inner: '9px' });
    // page 帧是作者自己的页面：只拿作者样式，不拿主壳的正文排版基线。
    const pageFrame = await authorFrame(page, '#author-page');
    assert.equal(await pageFrame.locator('link[href$="message.css"]').count(), 0);
  } finally { await browser.close(); }
});

test('inline CSS on ordinary tags renders in the static frame while literal examples stay in the shell', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const styled = '<p style="color:rgb(12,34,56)">Story</p>\n\n<h2 STYLE="font-size:27px">Choices</h2>';
    const literal = 'Example: `<p style="color:red">Text</p>`';
    const { page, created } = await open(browser, { width: 420, height: 700 }, [message(styled, 0), message(literal, 1)]);
    const frame = await authorFrame(page, 'h2');
    assert.deepEqual(await frame.evaluate(() => [
      getComputedStyle(document.querySelector('p')).color, getComputedStyle(document.querySelector('h2')).fontSize,
      typeof getVariables,
    ]), ['rgb(12, 34, 56)', '27px', 'undefined']);
    assert.equal(created.filter(item => item.kind === 'static').length, 1);
    assert.equal(await page.locator('article').nth(1).locator('code').textContent(), '<p style="color:red">Text</p>');
  } finally { await browser.close(); }
});

test('plain streaming preserves prefix nodes and selection while extending the tail text node', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const source = suffix => 'A paragraph already being read.\n\nThe reply grows: ' + suffix;
    const { page, set } = await open(browser, { width: 420, height: 700 }, [message(source('start'), 0, { status: 'STREAMING' })]);
    await page.waitForFunction(() => document.querySelectorAll('article .message-segment p').length === 2);
    await page.evaluate(() => {
      const [first, last] = document.querySelectorAll('article .message-segment p');
      window.__nodes = { first, last, text: last.firstChild, removed: 0 };
      new MutationObserver(records => { for (const record of records) window.__nodes.removed += record.removedNodes.length; })
        .observe(first.parentNode, { childList: true, subtree: true });
      const range = document.createRange(); range.setStart(first.firstChild, 2); range.setEnd(first.firstChild, 11);
      window.getSelection().removeAllRanges(); window.getSelection().addRange(range);
    });
    for (let i = 1; i <= 12; i++) {
      await set([message(source('start' + ' more'.repeat(i)), 0, { status: 'STREAMING' })]);
      await page.waitForFunction(text => document.querySelector('article .message-segment')?.textContent.includes(text), 'start' + ' more'.repeat(i));
    }
    assert.deepEqual(await page.evaluate(() => {
      const [first, last] = document.querySelectorAll('article .message-segment p');
      return { first: first === window.__nodes.first, last: last === window.__nodes.last,
        text: last.firstChild === window.__nodes.text, removed: window.__nodes.removed, selection: String(window.getSelection()) };
    }), { first: true, last: true, text: true, removed: 0, selection: 'paragraph' });
    await set([message('Edited **answer**.', 0)]);
    await page.waitForFunction(() => document.querySelector('article strong')?.textContent === 'answer');
    assert.equal(await page.locator('article .message-segment p').count(), 1);
  } finally { await browser.close(); }
});

test('rich streaming retains one document, form state and images, and only applies complete CSS', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const source = suffix => '<div id="panel"><p id="stable-prefix">Already visible</p><input id="field" value="default">' +
      '<details id="fold"><summary>More</summary>Details</details>' +
      '<img id="picture" src="data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7">' +
      '<p id="tail">' + suffix + '</p></div>';
    const { page, created, set } = await open(browser, { width: 420, height: 700 }, [message(source('Start'), 0, { status: 'STREAMING' })]);
    const frame = await authorFrame(page, '#field');
    await page.waitForFunction(() => document.querySelector('article iframe:not(.frame-pending)'));
    await frame.locator('#field').fill('unsaved text');
    await frame.evaluate(() => {
      document.getElementById('field').setSelectionRange(2, 7);
      document.getElementById('fold').open = true;
      window.__kept = ['stable-prefix', 'field', 'fold', 'picture', 'tail'].map(id => document.getElementById(id));
      window.__imageLoads = 0; document.getElementById('picture').addEventListener('load', () => window.__imageLoads++);
    });
    for (let i = 1; i <= 12; i++) {
      await set([message(source('Start' + ' more'.repeat(i)), 0, { status: 'STREAMING' })]);
      await frame.waitForFunction(text => document.getElementById('tail')?.textContent === text, 'Start' + ' more'.repeat(i));
    }
    const content = source('Final');
    await set([message(content + '<style>#tail{color:rgb(1,2,3)', 0, { status: 'STREAMING' })]);
    await frame.waitForFunction(() => document.getElementById('tail').textContent === 'Final');
    assert.notEqual(await frame.locator('#tail').evaluate(node => getComputedStyle(node).color), 'rgb(1, 2, 3)');
    await set([message(content + '<style>#tail{color:rgb(1,2,3)}</style>', 0)]);
    await frame.waitForFunction(() => getComputedStyle(document.getElementById('tail')).color === 'rgb(1, 2, 3)');
    assert.deepEqual(await frame.evaluate(() => ({ same: window.__kept.every(node => document.getElementById(node.id) === node),
      input: document.getElementById('field').value, focused: document.activeElement.id,
      selection: [document.getElementById('field').selectionStart, document.getElementById('field').selectionEnd],
      open: document.getElementById('fold').open, imageLoads: window.__imageLoads, host: typeof getVariables })),
    { same: true, input: 'unsaved text', focused: 'field', selection: [2, 7], open: true, imageLoads: 0, host: 'undefined' });
    assert.equal(created.filter(item => item.kind === 'static').length, 1);
    // New candidates own fresh form state even if they reuse the same source.
    const priorUrl = await page.locator('article iframe').getAttribute('src');
    await set([message(content, 0, { variantId: 'v0-new' })]);
    await page.waitForFunction(prior => {
      const frame = document.querySelector('article iframe:not(.frame-pending)');
      return frame && frame.getAttribute('src') !== prior;
    }, priorUrl);
    const replacement = await authorFrame(page, '#field');
    assert.equal(await replacement.locator('#field').inputValue(), 'default');
    assert.equal(created.filter(item => item.kind === 'static').length, 2);
  } finally { await browser.close(); }
});

test('HTML stays buffered until complete and the placeholder survives slow page preparation', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  let release; const gate = new Promise(resolve => { release = resolve; });
  try {
    const source = 'Intro\n\n```html\n<head><style>#ready{color:rgb(1,2,3)}</style></head><body>' +
      '<p id="ready">Page ready</p><script>window.boots=(window.boots||0)+1;window.renderEvents=[];' +
      'eventOn(iframe_events.MESSAGE_IFRAME_RENDER_ENDED,()=>window.renderEvents.push("iframe"));' +
      'eventOn(tavern_events.CHARACTER_MESSAGE_RENDERED,()=>window.renderEvents.push("message"));</script></body>\n```';
    const { page, created, set } = await open(browser, { width: 420, height: 700 },
      [message(source.slice(0, source.indexOf('<body>')), 0, { status: 'STREAMING' })],
      { beforeFrame: config => config.kind === 'page' ? gate : undefined });
    await page.waitForFunction(() => document.querySelector('article .runtime-loading'));
    assert.doesNotMatch(await page.locator('article').innerText(), /<head>|<style>|color:|```/);
    await set([message(source, 0, { status: 'STREAMING' })]);
    assert.equal(pages(created), 0);
    await page.locator('article .runtime-loading').evaluate(node => { node.dataset.probe = 'kept'; });
    await set([message(source, 0)]);
    await page.waitForFunction(() => document.querySelector('article iframe.frame-pending'));
    assert.equal(await page.locator('article .runtime-loading').getAttribute('data-probe'), 'kept');
    assert.equal(await page.locator('article iframe').isVisible(), false);
    // Waiting for page assets does not block later message rendering.
    await set([message(source, 0), message('Next reply is streaming', 1, { status: 'STREAMING' })]);
    await page.waitForFunction(() => document.querySelectorAll('article')[1]?.textContent.includes('Next reply is streaming'));
    release();
    await page.waitForFunction(() => document.querySelector('article iframe:not(.frame-pending)'));
    const frame = await authorFrame(page, '#ready');
    assert.equal(await frame.evaluate(() => window.boots), 1);
    await frame.waitForFunction(() => window.renderEvents.length === 2);
    assert.deepEqual(await frame.evaluate(() => window.renderEvents), ['iframe', 'message']);
    assert.equal(await frame.locator('#ready').evaluate(node => getComputedStyle(node).color), 'rgb(1, 2, 3)');
    assert.equal(await page.locator('article .runtime-loading').count(), 0);
    assert.equal(pages(created), 1);
  } finally { release(); await browser.close(); }
});

test('a streaming static segment becomes readable even when each acknowledgement lags behind', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const preview = text => message(text, 0, { status: 'STREAMING' });
    const { page, set, created } = await open(browser, { width: 420, height: 700 }, [preview('Before')]);
    await page.waitForSelector('article');
    await page.evaluate(() => {
      window.delayed = [];
      window.addEventListener('message', function hold(event) {
        if (event.data?.type !== 'static-applied') return;
        event.stopImmediatePropagation();
        window.delayed.push(event);
        if (window.delayed.length === 2) window.removeEventListener('message', hold, true);
      }, true);
    });
    await set([preview('<div id="story">First</div>')]);
    await page.waitForFunction(() => window.delayed.length === 1);
    await set([preview('<div id="story">First, second</div>')]);
    await page.waitForFunction(() => window.delayed.length === 2);
    await page.evaluate(() => window.dispatchEvent(window.delayed[0]));
    await page.waitForSelector('article iframe:not(.frame-pending)', { timeout: 3000 });
    const frame = await authorFrame(page, '#story');
    assert.equal(await frame.locator('#story').innerText(), 'First, second');
    assert.equal(pages(created), 0);
  } finally { await browser.close(); }
});

test('text remains visible during promotion and a slow static frame receives the latest preview', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  let release; const gate = new Promise(resolve => { release = resolve; });
  try {
    const { page, created, set } = await open(browser, { width: 420, height: 700 }, [message('Visible prose', 0, { status: 'STREAMING' })],
      { beforeFrame: config => config.kind === 'static' ? gate : undefined });
    await page.waitForFunction(() => document.querySelector('article')?.textContent.includes('Visible prose'));
    await set([message('Visible prose\n\n<div id="value">Old</div>', 0, { status: 'STREAMING' })]);
    await page.waitForFunction(() => document.querySelector('article iframe.frame-pending'));
    assert.match(await page.locator('article').innerText(), /Visible prose/);
    for (let i = 0; i < 8; i++) await set([message('Visible prose\n\n<div id="value">Revision ' + i + '</div>', 0, { status: 'STREAMING' })]);
    release();
    const frame = await authorFrame(page, '#value');
    await frame.waitForFunction(() => document.getElementById('value').textContent === 'Revision 7');
    await page.waitForFunction(() => document.querySelector('article iframe:not(.frame-pending)'));
    assert.equal(created.filter(item => item.kind === 'static').length, 1);
    // Static patches still sanitize active markup and do not create author host capabilities.
    await set([message('<div id="value">Safe</div><script>window.unwanted=1</script><img onerror="window.unwanted=2" src="bad">', 0)]);
    await frame.waitForFunction(() => document.getElementById('value').textContent === 'Safe');
    assert.deepEqual(await frame.evaluate(() => ({ unwanted: window.unwanted ?? null,
      handler: document.querySelector('img').getAttribute('onerror'), host: typeof getVariables })),
    { unwanted: null, handler: null, host: 'undefined' });
  } finally { release(); await browser.close(); }
});
