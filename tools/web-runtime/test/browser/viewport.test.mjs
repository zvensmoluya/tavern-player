import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { chromium } from 'playwright-core';
import { localSample } from './local-sample.mjs';

const root = 'https://player.invalid', origin = 'https://card.test', epoch = 'viewport';
const card = body => 'Narrative\n\n```html\n' + body + '\n```';
const message = (display, index) => ({ id: 'm' + index, turnId: 't' + index, variantId: 'v' + index, message_id: index, name: 'Actor',
  role: 'assistant', status: 'COMPLETE', message: display, display, data: {}, extra: {}, swipes: [display], swipes_data: [{}], swipes_info: [{}], swipe_id: 0, is_hidden: false, reasoning: [] });

// Host stand-in: the shell only reaches native through PlayerBridge, answered here by a binding.
async function open(browser, viewport, displays, presetScripts = [], entryFlags = {}, panel) {
  const page = await browser.newPage({ viewport });
  const frames = new Map(); let serial = 0;
  let snapshot = { conversationId: 'c', revision: 'r0', chatVariables: {}, scriptVariables: {}, draft: '', mvu: null, worldbooks: [],
    program: { sources: [] }, presetProgram: { sources: presetScripts }, presetHash: 'preset',
    ...(panel && { floorScriptId: panel.id, presetId: 'p' }),
    messages: displays.map((item, i) => typeof item === 'string' ? message(item, i) : item) };
  const flags = { busy: false, running: false, ...entryFlags };
  await page.exposeBinding('_testPost', async (_, raw) => {
    const req = JSON.parse(raw); let result = null;
    if (req.method === 'ready') await page.evaluate(data => Player.receive(data), { type: 'snapshot', epoch, snapshot, flags });
    else if (req.method === 'ui.previous') result = true;
    else if (panel && req.method === 'host.floor.settings') {
      panel.updates.push(req.args); result = { value: null };
    }
    else if (req.method === 'frame.create') {
      const token = String(++serial);
      const message = snapshot.messages.find(value => value.id === req.args.messageId);
      const script = presetScripts.find(source => source.id === req.args.sourceId);
      frames.set(token, { html: script?.content ?? req.args.html, kind: req.args.kind, actor: { id: token, scriptId: script?.id, turnId: message?.turnId, variantId: message?.variantId }, snapshot, epoch, rootOrigin: root, viewportHeight: 700 });
      result = { token, url: origin + '/frame/' + token };
    } else if (req.method === 'frame.dispose') frames.delete(req.args.token);
    else throw new Error('Unexpected request ' + req.method);
    await page.evaluate(data => Player.receive(data), { type: 'result', id: req.id, result });
  });
  await page.addInitScript(() => { if (location.origin === 'https://player.invalid') window.PlayerBridge = { postMessage: raw => window._testPost(raw) }; });
  await page.route('**/*', async route => {
    const url = new URL(route.request().url());
    if (panel && ![root, origin].includes(url.origin)) return route.abort();
    let body, type;
    if (url.pathname.startsWith('/frame/')) {
      body = (await readFile('build/app-assets/web/parent.html', 'utf8')).replace('__PLAYER_CONFIGURATION__', () => JSON.stringify(frames.get(url.pathname.split('/').at(-1))).replaceAll('<', '\\u003c'));
      type = 'text/html';
    } else {
      const name = url.pathname.split('/').at(-1);
      body = await readFile('build/app-assets/web/' + name);
      type = name.endsWith('.html') ? 'text/html' : name.endsWith('.css') ? 'text/css' : 'application/javascript';
    }
    await route.fulfill({ status: 200, contentType: type, body });
  });
  await page.goto(root + '/web/index.html');
  return { page, frames, update: async (last, changes = {}) => {
    snapshot = { ...snapshot, revision: 'r' + (++serial), messages: [...snapshot.messages.slice(0, -1), last] };
    Object.assign(flags, changes);
    await page.evaluate(data => Player.receive(data), { type: 'delta', epoch, messages: [last], changes: {}, flags });
  }, push: async (...extra) => {
    snapshot = { ...snapshot, revision: 'r' + (++serial), messages: [...snapshot.messages, ...extra] };
    await page.evaluate(data => Player.receive(data), { type: 'snapshot', epoch, snapshot, flags });
  } };
}

test('the embedded output panel synchronizes settings when toggled', async t => {
  const sample = await localSample('efbf48b25b2f11a872f0f1254c57e2c1681428b98cc593b9afb30dc0c4888e45');
  if (!sample) return t.skip('Local preset unavailable');
  const { content, button } = sample.extensions.tavern_helper.scripts[0];
  const source = { id: 'preset:other', sha256: 'edited', enabled: true, content: '// Edited\n' + content, buttons: button.buttons };
  const panel = { id: source.id, updates: [] };
  const browser = await chromium.launch({ channel: 'msedge', headless: true, chromiumSandbox: true });
  try {
    const { page, frames } = await open(browser, { width: 390, height: 740 }, ['Hello'], [source], {}, panel);
    page.setDefaultTimeout(5000);
    async function waitForSetting(enabled) {
      for (let n = 0; n < 150 && panel.updates.at(-1)?.settings.toolTransport !== enabled; n++) await page.waitForTimeout(40);
      assert.equal(panel.updates.at(-1)?.settings.toolTransport, enabled);
    }
    await waitForSetting(false);
    await page.locator('#scripts button').click();
    const token = [...frames].find(([, config]) => config.kind === 'script')[0];
    const frame = page.frame({ url: origin + '/frame/' + token });
    await frame.evaluate(() => {
      const api = window.__unicodeFloorInterceptor__;
      api.saveSystemPromptSlot(1, 'Custom intro');
      api.setSystemPromptSlot(1);
      api.setTextLibraryPromptEnabled(true);
    });
    for (let n = 0; n < 150 && !panel.updates.at(-1)?.settings.textLibraryPromptEnabled; n++) await page.waitForTimeout(40);
    const textOnly = panel.updates.at(-1);
    assert.equal(textOnly.settings.toolTransport, false);
    assert.equal(textOnly.settings.textLibraryPromptEnabled, true);
    assert.equal(JSON.parse(textOnly.library).systemPromptSlots[0], 'Custom intro');
    await frame.locator('.ufi-switch').first().click();
    await waitForSetting(true);
    assert.equal(panel.updates.at(-1).presetId, 'p');
    assert.equal(panel.updates.at(-1).sha256, 'edited');
    await frame.locator('.ufi-switch').first().click();
    await waitForSetting(false);
  } finally { await browser.close(); }
});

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

test('a new chat holds the opening through delayed layout until the player speaks', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const portrait = 'data:image/svg+xml;base64,' + Buffer.from('<svg xmlns="http://www.w3.org/2000/svg" width="180" height="360"/>').toString('base64');
    const { page, push } = await open(browser, { width: 390, height: 660 },
      [card('<body><div id="opening-panel" style="height:24px">Opening line</div></body>')], [], { startAtOpening: true, openingCover: portrait });
    const author = await authorFrame(page, '#opening-panel');
    await page.waitForFunction(() => document.querySelector('#opening-cover img')?.naturalHeight === 360);
    const cover = page.locator('#opening-cover');
    assert.equal(await cover.evaluate(node => node.offsetHeight), 180);
    assert.equal(await cover.evaluate(node => node.offsetWidth), 390);
    assert.equal(await cover.locator('img').evaluate(image => getComputedStyle(image).objectFit), 'contain');
    assert.ok(await page.locator('article header').evaluate(node => node.getBoundingClientRect().bottom < innerHeight));
    await page.setViewportSize({ width: 390, height: 430 });
    const grow = async height => {
      await author.evaluate(h => { document.getElementById('opening-panel').style.height = h + 'px'; }, height);
      await page.waitForFunction(h => document.querySelector('article iframe')?.offsetHeight >= h, height);
      await page.evaluate(() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done))));
    };
    await grow(1200);
    assert.equal(await page.evaluate(() => scrollY), 0);
    assert.equal(await page.locator('#bottom').isVisible(), false);
    await page.evaluate(() => window.scrollBy(0, 160));
    await grow(1600);
    assert.equal(await page.evaluate(() => scrollY), 160);
    await push({ ...message('My reply', 1), role: 'user' });
    await page.waitForFunction(() => document.querySelector('article[data-role=user]') &&
      document.documentElement.scrollHeight - scrollY - innerHeight < 2);
    assert.ok(await cover.evaluate(node => node.getBoundingClientRect().bottom < 0));

    const { page: resumed } = await open(browser, { width: 390, height: 430 }, ['Earlier paragraph.\n\n'.repeat(90)]);
    await resumed.waitForFunction(() => scrollY > 0 && document.documentElement.scrollHeight - scrollY - innerHeight < 2);
    assert.equal(await resumed.locator('#opening-cover').isVisible(), false);
  } finally { await browser.close(); }
});

const phone = { width: 390, height: 660 };
const history = Array.from({ length: 12 }, (_, i) => 'Previous turn ' + i);
const long = 'A paragraph with a few lines of text. '.repeat(100);
const stream = (text, extra = {}) => ({ ...message(text, history.length), status: 'STREAMING', ...extra });
const settle = page => page.evaluate(() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done))));
const atEnd = () => !!document.querySelector('article') && Math.abs(document.documentElement.scrollHeight - scrollY - innerHeight) <= 1;
const atStart = () => Math.abs(document.querySelector('article:last-child').getBoundingClientRect().top - 12) <= 1;
const position = page => page.evaluate(() => scrollY);
async function waitForReply(page, word) {
  await page.waitForFunction(word => document.querySelector('article:last-child')?.textContent.includes(word), word);
  await settle(page);
}

test('new replies follow until the byline reaches the top and yield to reading in either direction', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const { page, push, update } = await open(browser, phone, history);
    await page.waitForFunction(atEnd);
    await push(stream('Short reply'));
    await waitForReply(page, 'Short reply');
    assert.ok(await page.evaluate(atEnd));
    await update(stream('First chunk ' + long));
    await waitForReply(page, 'First chunk');
    assert.ok(await page.evaluate(atStart));
    assert.ok(await page.locator('#bottom').isVisible());
    for (const height of [360, 660]) {
      await page.setViewportSize({ ...phone, height });
      await settle(page);
      assert.ok(await page.evaluate(atStart));
    }
    for (const distance of [180, -40]) {
      await page.evaluate(dy => scrollBy(0, dy), distance);
      const reading = await position(page);
      await update(stream('First chunk ' + long + ' Continued ' + distance));
      await waitForReply(page, 'Continued ' + distance);
      assert.equal(await position(page), reading);
    }
    const reading = await position(page);
    await update(stream('First chunk ' + long + ' Interrupted', { status: 'PARTIAL', replyNotice: 'Incomplete' }));
    await waitForReply(page, 'Incomplete');
    assert.equal(await position(page), reading);
  } finally { await browser.close(); }
});

test('one large reply, explicit bottom follow and changing candidates each have a distinct start', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const { page, push, update } = await open(browser, phone, history);
    await page.waitForFunction(atEnd);
    await push(stream('Instant ' + long, { status: 'COMPLETE' }));
    await waitForReply(page, 'Instant');
    assert.ok(await page.evaluate(atStart));
    await page.locator('#bottom').click();
    await update(stream('Regenerated ' + long, { variantId: 'second' }));
    await waitForReply(page, 'Regenerated');
    assert.ok(await page.evaluate(atStart));
    await page.locator('#bottom').click();
    await update(stream('Regenerated ' + long.repeat(2) + ' Ending', { variantId: 'second', status: 'COMPLETE' }));
    await waitForReply(page, 'Ending');
    assert.ok(await page.evaluate(atEnd));
    await update(stream('Alternate ' + long, { variantId: 'third', status: 'COMPLETE' }));
    await waitForReply(page, 'Alternate');
    assert.ok(await page.evaluate(atStart));
    await update(stream('Brief', { variantId: 'fourth', status: 'COMPLETE' }));
    await waitForReply(page, 'Brief');
    assert.ok(await page.evaluate(atEnd));
    await push({ ...message('Question', 13), role: 'user' }, message('Batched ' + long, 14));
    await waitForReply(page, 'Batched');
    assert.ok(await page.evaluate(atStart));
  } finally { await browser.close(); }
});

test('opening a fresh result is different from resuming history or visiting a branch', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    for (const [flags, check] of [
      [{}, atEnd],
      [{ replyEntry: 1 }, atStart],
      [{ replyEntry: 1, anchor: 't4' }, () => Math.abs(document.querySelectorAll('article')[4].getBoundingClientRect().top) <= 1],
    ]) {
      const { page } = await open(browser, phone, [...history, 'Result ' + long], [], flags);
      await waitForReply(page, 'Result');
      assert.ok(await page.evaluate(check), JSON.stringify(flags));
      await page.close();
    }
    const { page, push, update } = await open(browser, phone, history);
    await page.waitForFunction(atEnd);
    await page.evaluate(() => scrollBy(0, -150));
    await settle(page);
    const reading = await position(page);
    await push(stream('While reading ' + long));
    await waitForReply(page, 'While reading');
    assert.equal(await position(page), reading);
    await update(stream('From notification ' + long, { status: 'COMPLETE' }), { replyEntry: 2 });
    await waitForReply(page, 'From notification');
    assert.ok(await page.evaluate(atStart));
    await page.evaluate(() => scrollBy(0, 80));
    await settle(page);
    const resumed = await position(page);
    await update(stream('From notification ' + long + ' Refreshed', { status: 'COMPLETE' }));
    await waitForReply(page, 'Refreshed');
    assert.equal(await position(page), resumed);
  } finally { await browser.close(); }
});

test('rejoining a live reply holds its start through cancellation and late page layout', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const { page, push, update } = await open(browser, phone, [...history, stream('Live ' + long)]);
    await waitForReply(page, 'Live');
    assert.ok(await page.evaluate(atStart));
    await update(stream('Live ' + long + ' Stopped', { status: 'CANCELLED' }));
    await waitForReply(page, 'Stopped');
    assert.ok(await page.evaluate(atStart));
    const html = card('<body><div id="late" style="height:20px">Panel</div></body>');
    await push({ ...message(html, 13), status: 'STREAMING' });
    await page.waitForFunction(atEnd);
    await update(message(html, 13));
    const panel = await authorFrame(page, '#late');
    const grow = async height => {
      await panel.evaluate(h => { document.getElementById('late').style.height = h + 'px'; }, height);
      await page.waitForFunction(h => document.querySelector('article:last-child iframe:not(.frame-pending)')?.offsetHeight >= h, height);
      await settle(page);
    };
    await grow(1200);
    assert.ok(await page.evaluate(atStart));
    await page.evaluate(() => scrollBy(0, 200));
    await settle(page);
    const reading = await position(page);
    await grow(1900);
    assert.equal(await position(page), reading);
  } finally { await browser.close(); }
});

test('expanded reasoning and selection hold position, even near the bottom', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const { page, push, update } = await open(browser, phone, history);
    await page.waitForFunction(atEnd);
    await push(stream('', { reasoning: ['Thinking'] }));
    await waitForReply(page, 'Thinking');
    await page.locator('article details summary').click();
    const reading = await position(page);
    await update(stream('Answer', { reasoning: ['Thinking ' + long] }));
    await waitForReply(page, 'Answer');
    assert.equal(await position(page), reading);
    await page.locator('article details summary').click();
    await page.evaluate(() => scrollBy(0, -100));
    await page.locator('#bottom').click();
    await page.evaluate(() => window.getSelection().selectAllChildren(document.querySelector('article:last-child p')));
    const selected = await position(page);
    await update(stream('Answer continued ' + long, { reasoning: ['Thinking ' + long] }));
    await waitForReply(page, 'Answer continued');
    assert.equal(await position(page), selected);
    await page.evaluate(() => {
      getSelection().removeAllRanges();
      scrollTo(0, document.documentElement.scrollHeight - innerHeight - 25);
    });
    await settle(page);
    const near = await position(page);
    await update(stream('Answer continued ' + long + ' Last', { reasoning: ['Thinking ' + long] }));
    await waitForReply(page, 'Last');
    assert.equal(await position(page), near);
    assert.ok(await page.locator('#bottom').isVisible());
  } finally { await browser.close(); }
});

test('choosing another candidate near the end starts it at the byline', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const { page, update } = await open(browser, phone, [...history, stream('Current ' + long,
      { status: 'COMPLETE', swipe_id: 1, swipes: ['Previous', 'Current'] })], [], { variantNavigationAvailable: true });
    await page.waitForFunction(atEnd);
    await page.evaluate(() => scrollBy(0, -12));
    await settle(page);
    await page.getByRole('button', { name: '上一条' }).click();
    await update(stream('Other ' + long, { status: 'COMPLETE', variantId: 'other' }));
    await waitForReply(page, 'Other');
    assert.ok(await page.evaluate(atStart));
  } finally { await browser.close(); }
});

test('collapsed streaming reasoning lets the reader leave the bottom in small steps', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const { page, push } = await open(browser, { width: 420, height: 700 },
      Array.from({ length: 15 }, (_, i) => `History ${i}\n\nA previous conversation paragraph.`));
    await push({ ...message('', 15), status: 'STREAMING', reasoning: ['Thinking'] });
    await page.waitForFunction(() => document.querySelectorAll('article').length === 16 &&
      document.documentElement.scrollHeight - window.scrollY - window.innerHeight < 1);
    assert.equal(await page.locator('article details').evaluate(node => node.open), false);
    const initial = await page.evaluate(() => window.scrollY);
    const update = async index => {
      await page.evaluate(index => Player.receive({ type: 'delta', epoch: 'viewport', changes: {}, flags: { busy: true, running: true },
        messages: [{ ...window.__streamMessage, reasoning: ['Thinking '.repeat(index)] }] }), index);
    };
    await page.evaluate(value => { window.__streamMessage = value; },
      { ...message('', 15), status: 'STREAMING', reasoning: ['Thinking'] });
    await page.mouse.move(200, 350);
    await page.mouse.wheel(0, -20);
    await page.waitForFunction(initial => window.scrollY < initial, initial);
    const reading = await page.evaluate(() => window.scrollY);
    assert.ok(initial - reading < 80);
    for (let i = 2; i <= 6; i++) {
      await update(i);
      await page.waitForFunction(i => document.querySelector('article details div')?.textContent === 'Thinking '.repeat(i), i);
      await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
      assert.equal(await page.evaluate(() => window.scrollY), reading);
    }
    assert.equal(await page.locator('#bottom').isVisible(), true);
    await page.locator('#bottom').click();
    await page.waitForFunction(() => document.documentElement.scrollHeight - window.scrollY - window.innerHeight < 1);
  } finally { await browser.close(); }
});

test('resize notifications do not alter layout while real script errors remain visible', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const { page } = await open(browser, { width: 420, height: 700 },
      [card('<body><div id="panel" style="height:200px"></div></body>')]);
    const frame = await authorFrame(page, '#panel');
    await page.waitForFunction(() => document.querySelector('article iframe:not(.frame-pending)')?.style.height === '200px');
    const parent = page.frames().find(f => f.url().startsWith(origin + '/frame/') && f.name() !== 'player_author_session');
    const warnings = [];
    page.on('console', message => { if (message.type() === 'warning') warnings.push(message.text()); });
    await frame.evaluate(() => {
      for (const message of ['ResizeObserver loop completed with undelivered notifications.', 'ResizeObserver loop limit exceeded']) {
        window.dispatchEvent(new ErrorEvent('error', { message, cancelable: true }));
      }
    });
    assert.equal(await parent.locator('#error').textContent(), '');
    assert.equal(await page.locator('#notice').textContent(), '');
    assert.equal(warnings.length, 2);
    // Trigger the browser's actual loop protection, not just a synthetic ErrorEvent.
    await frame.evaluate(() => new Promise(resolve => {
      const panel = document.getElementById('panel');
      const observer = new ResizeObserver(() => { panel.style.width = (panel.offsetWidth + 1) + 'px'; });
      const onError = event => {
        if (event.message !== 'ResizeObserver loop completed with undelivered notifications.') return;
        observer.disconnect(); window.removeEventListener('error', onError); resolve();
      };
      window.addEventListener('error', onError);
      observer.observe(panel);
    }));
    assert.equal(await parent.locator('#error').textContent(), '');
    assert.equal(await page.locator('#notice').textContent(), '');
    for (const height of [600, 120]) {
      await frame.evaluate(height => { document.getElementById('panel').style.height = height + 'px'; }, height);
      await page.waitForFunction(height => document.querySelector('article iframe')?.style.height === height + 'px', height);
    }
    // A same-height viewport refresh must not write or report unchanged dimensions.
    await parent.evaluate(() => {
      window.__heightWrites = 0;
      new MutationObserver(records => window.__heightWrites += records.length)
        .observe(document.getElementById('page'), { attributes: true, attributeFilter: ['style'] });
    });
    await page.evaluate(() => {
      window.__resizeReports = 0;
      window.addEventListener('message', event => { if (event.data?.type === 'resize') window.__resizeReports++; });
    });
    await page.setViewportSize({ width: 420, height: 500 });
    await frame.waitForFunction(() => getComputedStyle(document.documentElement).getPropertyValue('--player-frame-vh') === '5px');
    await parent.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    assert.equal(await parent.evaluate(() => window.__heightWrites), 0);
    assert.equal(await page.evaluate(() => window.__resizeReports), 0);
    await frame.evaluate(() => setTimeout(() => { throw new Error('Author execution failed'); }, 0));
    await parent.waitForFunction(() => document.getElementById('error').textContent.includes('Author execution failed'));
    await page.waitForFunction(() => document.getElementById('notice').textContent.includes('Author execution failed'));
  } finally { await browser.close(); }
});

test('auto-height message frames keep their reading width and allow scrolling past the height cap', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true, ignoreDefaultArgs: ['--hide-scrollbars'] });
  try {
    const panel = '<style>::-webkit-scrollbar{width:12px}.list{height:40px;overflow:auto}</style>' +
      '<div class="list"><div style="height:200px"></div></div>' +
      '<details><summary>Expand</summary><div style="height:320px"></div></details>';
    const { page } = await open(browser, { width: 420, height: 700 }, [
      '<div id="article">' + panel + '</div>', card('<body id="reader">' + panel + '</body>'),
    ]);
    for (const selector of ['#article', '#reader']) {
      const frame = await authorFrame(page, selector);
      await frame.waitForFunction(() => innerHeight === document.body.offsetHeight);
      const result = await frame.evaluate(() => {
        const width = document.documentElement.clientWidth;
        const list = document.querySelector('.list');
        list.scrollTop = 20;
        document.querySelector('summary').click();
        // Force layout before the asynchronous frame resize can catch up with the open details.
        return { width, expandedWidth: document.documentElement.clientWidth,
          listOffset: list.scrollTop, listGutter: list.offsetWidth - list.clientWidth };
      });
      assert.equal(result.expandedWidth, result.width);
      assert.equal(result.listOffset, 20);
      assert.equal(result.listGutter, 12);
      await frame.waitForFunction(() => innerHeight >= 360);
    }
    const frame = await authorFrame(page, '#reader');
    await frame.evaluate(() => { document.body.style.height = '101000px'; });
    await frame.waitForFunction(() => innerHeight === 100000);
    assert.equal(await frame.evaluate(() => innerWidth - document.documentElement.clientWidth), 12);
    // Put the outer scroller at its end. The remaining 1000px belongs to the inner document.
    await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight));
    const rect = await page.locator('article iframe').last().boundingBox();
    await page.mouse.move(rect.x + 20, Math.min(600, rect.y + rect.height - 20));
    await page.mouse.wheel(0, 1500);
    await frame.waitForFunction(() => scrollY + innerHeight >= document.documentElement.scrollHeight - 1);
    await frame.evaluate(() => { document.body.style.height = ''; document.querySelector('summary').click(); });
    await frame.waitForFunction(() => innerHeight < 320 && scrollY === 0);
  } finally { await browser.close(); }
});

test('author vh layout follows the visible viewport without reloading the page', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const { page } = await open(browser, { width: 420, height: 700 }, [card('<body><style>#panel{min-height:100vh}</style><div id="panel"></div></body>')]);
    const frame = await authorFrame(page, '#panel');
    assert.equal(await frame.evaluate(() => getComputedStyle(document.documentElement).getPropertyValue('--player-frame-vh')), '7px');
    // 折算引用变量并保留作者原本的 vh 语义作为回退；缺少变量时不会整体失效。
    assert.match(await frame.evaluate(() => [...document.querySelectorAll('style')].map(style => style.textContent).join('')),
      /min-height:calc\(100 \* var\(--player-frame-vh, 1vh\)\)/);
    assert.equal(await frame.evaluate(() => getComputedStyle(document.getElementById('panel')).minHeight), '700px');
    await page.waitForFunction(() => document.querySelector('article iframe:not(.frame-pending)')?.style.height === '700px');
    // The keyboard shrinking the WebView arrives as a plain viewport change.
    await page.setViewportSize({ width: 420, height: 420 });
    await frame.waitForFunction(() => getComputedStyle(document.documentElement).getPropertyValue('--player-frame-vh') === '4.2px');
    assert.equal(await frame.evaluate(() => getComputedStyle(document.getElementById('panel')).minHeight), '420px');
    await page.waitForFunction(() => document.querySelector('article iframe')?.style.height === '420px');
  } finally { await browser.close(); }
});

test('keyboard-sized viewports keep the reader anchored and defer to focused author inputs', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const tall = index => card(`<body><div style="height:600px">${index}</div></body>`);
    const { page, push } = await open(browser, { width: 420, height: 700 },
      [tall(1), tall(2), card('<body><div style="height:520px">3</div><input id="field"></body>')]);
    await page.waitForFunction(() => { const items = [...document.querySelectorAll('article iframe:not(.frame-pending)')]; return items.length === 3 && items.every(item => parseFloat(item.style.height) > 100); });
    await page.evaluate(() => { window.scrollTo(0, document.documentElement.scrollHeight); window.dispatchEvent(new Event('scroll')); });
    assert.equal(await page.evaluate(() => document.getElementById('bottom').hidden), true);
    // Interleave a frame measurement and a same-position scroll with the viewport change.
    // The queued bottom adjustment must survive these notifications.
    await page.evaluate(() => window.addEventListener('resize', () => {
      const frame = document.querySelector('article iframe:not(.frame-pending)');
      window.dispatchEvent(new MessageEvent('message', { source: frame.contentWindow, origin: new URL(frame.src).origin,
        data: { channel: 'player-frame', epoch: 'viewport', type: 'resize', height: parseFloat(frame.style.height) } }));
      window.dispatchEvent(new Event('scroll'));
    }, { capture: true, once: true }));
    await page.setViewportSize({ width: 420, height: 420 });
    await page.waitForFunction(() => document.documentElement.scrollHeight - window.scrollY - window.innerHeight < 80 && document.getElementById('bottom').hidden);
    // Focus inside an author frame pauses automatic following so the browser can keep it in view.
    await page.bringToFront();
    const author = await authorFrame(page, '#field');
    await author.locator('#field').focus();
    await page.waitForFunction(() => document.activeElement?.tagName === 'IFRAME');
    await push(message(tall(4), 3));
    await page.waitForFunction(() => document.querySelectorAll('article iframe:not(.frame-pending)').length === 4 &&
      parseFloat(document.querySelectorAll('article iframe:not(.frame-pending)')[3].style.height) > 100);
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => requestAnimationFrame(resolve)))));
    assert.ok(await page.evaluate(() => document.documentElement.scrollHeight - window.scrollY - window.innerHeight > 80));
    // Leaving the author frame resumes following on the next render.
    await page.evaluate(() => document.activeElement.blur());
    await page.waitForFunction(() => document.activeElement?.tagName !== 'IFRAME');
    await push(message(tall(5), 4));
    await page.waitForFunction(() => document.documentElement.scrollHeight - window.scrollY - window.innerHeight < 80);
  } finally { await browser.close(); }
});

test('a background script leaves chat text visible in both color schemes', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const { page } = await open(browser, { width: 360, height: 615 }, ['The opening paragraph.'],
      [{ id: 'background', enabled: true, sha256: 'one', content: 'void 0', buttons: [] }]);
    await page.frameLocator('.script-surface').locator('#page[hidden]').waitFor({ state: 'attached' });
    const paragraph = page.getByText('The opening paragraph.', { exact: true });
    for (const colorScheme of ['light', 'dark']) {
      await page.emulateMedia({ colorScheme });
      const displayed = await paragraph.screenshot();
      const unobstructed = await paragraph.screenshot({ style: 'iframe.script-surface { opacity: 0 !important; }' });
      assert.ok(displayed.equals(unobstructed), `The script frame covered the ${colorScheme} paragraph`);
    }
  } finally { await browser.close(); }
});

test('a fixed reading palette reaches static text without restarting frames or obscuring the shell', async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const { page } = await open(browser, { width: 420, height: 660 }, ['Opening paragraph.',
      '<style>#author-ink {color:rgb(12,34,56)}</style><p id="baseline-ink">Static text</p><p id="author-ink">Author ink</p>'],
      [{ id: 'background', enabled: true, sha256: 'one', content: 'void 0', buttons: [] }]);
    const staticFrame = await authorFrame(page, '#baseline-ink');
    await staticFrame.evaluate(() => { window.frameMarker = 'original'; });
    await page.frameLocator('.script-surface').locator('#page[hidden]').waitFor({ state: 'attached' });
    const css = await readFile('build/app-assets/web/palette.css', 'utf8');
    const palettes = [
      { mode: 'dark', os: 'light', paper: 'rgb(64, 58, 55)', ink: 'rgb(221, 210, 196)' },
      { mode: 'light', os: 'dark', paper: 'rgb(244, 236, 216)', ink: 'rgb(91, 70, 54)' },
    ];
    await page.route(/\/web\/palette\.css\?v=/, route => {
      const { mode, paper, ink } = palettes[Number(new URL(route.request().url()).searchParams.get('v')) - 1];
      return route.fulfill({ contentType: 'text/css', body: css + `\nhtml{color-scheme:${mode}}:root[data-player-reading]{--paper:${paper};--ink:${ink}}` });
    });
    const paragraph = page.getByText('Opening paragraph.', { exact: true });
    for (const [index, palette] of palettes.entries()) {
      await page.emulateMedia({ colorScheme: palette.os });
      await page.evaluate(version => Player.receive({ type: 'appearance', version }), index + 1);
      await page.waitForFunction(paper => getComputedStyle(document.documentElement).backgroundColor === paper, palette.paper);
      await staticFrame.waitForFunction(ink => getComputedStyle(document.querySelector('#baseline-ink')).color === ink, palette.ink);
      assert.equal(await staticFrame.evaluate(() => window.frameMarker), 'original');
      assert.equal(await staticFrame.locator('#author-ink').evaluate(node => getComputedStyle(node).color), 'rgb(12, 34, 56)');
      const visible = await paragraph.screenshot();
      assert.ok(visible.equals(await paragraph.screenshot({ style: 'iframe.script-surface { opacity: 0 !important; }' })));
    }
  } finally { await browser.close(); }
});

for (const mount of ['body', 'documentElement']) {
  test(`preset controls mounted on ${mount} float within the viewport and leave the chat reachable`,
    () => checkFloatingControls(mount));
}

async function checkFloatingControls(mount) {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const source = { id: 'floating', enabled: true, sha256: 'one', buttons: [], content: `
      const doc = parent.document;
      const root = doc.${mount}.appendChild(doc.createElement('div'));
      root.style.cssText = 'height:0;pointer-events:none';
      const button = root.appendChild(doc.createElement('button'));
      button.textContent = 'Open panel';
      button.style.cssText = 'position:fixed;right:12px;bottom:60px;pointer-events:auto';
      const panel = root.appendChild(doc.createElement('section'));
      panel.style.cssText = 'position:fixed;inset:0;background:white;pointer-events:auto;display:none';
      const close = panel.appendChild(doc.createElement('button'));
      close.textContent = 'Close panel';
      button.onclick = () => { panel.style.display = 'block'; };
      const entry = { name: 'Panel settings', visible: true };
      appendInexistentScriptButtons([entry]);
      appendInexistentScriptButtons([entry]);
      eventOn(getButtonEvent(entry.name), button.onclick);
      close.onclick = () => { panel.style.display = 'none'; };
      toastr.success('Ready for use');
    ` };
    const { page } = await open(browser, { width: 360, height: 548 },
      Array.from({ length: 16 }, (_, i) => 'A chat message ' + i),
      [source, { id: 'background', enabled: true, sha256: 'two', content: 'void 0' }]);
    await page.locator('#toast').filter({ hasText: 'Ready for use' }).waitFor();
    await page.waitForFunction(() => document.querySelectorAll('.script-surface').length === 2);
    const surface = page.frameLocator('.script-surface').first();
    const launcher = surface.getByText('Open panel');
    await launcher.click();
    const panel = surface.locator('section');
    assert.deepEqual(await panel.boundingBox(), { x: 0, y: 0, width: 360, height: 548 });
    await page.setViewportSize({ width: 360, height: 320 });
    await page.waitForFunction(() => document.elementFromPoint(4, 312)?.matches('.script-surface'));
    assert.equal((await panel.boundingBox()).height, 320);
    await surface.getByText('Close panel').click();
    await page.waitForFunction(() => !document.elementFromPoint(20, 80)?.matches('.script-surface'));
    const start = await page.evaluate(() => scrollY);
    await page.mouse.move(40, 110);
    await page.mouse.wheel(0, -180);
    await page.waitForFunction(y => scrollY < y, start);
    await page.locator('#bottom').click();
    await page.locator('#scripts').getByRole('button', { name: 'Panel settings' }).click();
    await surface.getByText('Close panel').click();
    await page.waitForFunction(() => !document.elementFromPoint(20, 80)?.matches('.script-surface'));
    assert.equal(await panel.isVisible(), false);
    await page.waitForFunction(() => document.getElementById('toast').textContent === '');
    assert.equal(await page.locator('#notice').textContent(), '');
  } finally { await browser.close(); }
}
