import DOMPurify from 'dompurify';
import { tavernEvents, mvuEvents, iframeEvents, settledHistoryEvent } from './host.mjs';
import { applyMessageDelta, applyPresetSelection, isTailDelta } from './session.mjs';
import { segmentMarkdown } from './markdown.mjs';
import { patchChildren } from './dom-patch.mjs';
import { applyDisplayChanges } from './displayed-message.mjs';
import { MAX_FRAME_HEIGHT } from './resize-observer.mjs';

const messagesNode = document.getElementById('messages'), actionsNode = document.getElementById('actions');
const cover = document.getElementById('opening-cover');
const pending = new Map(), frames = new Map(), rows = new Map(), scriptFrames = new Map(), eventAcks = new Map();
let sequence = 0, epoch = null, snapshot = null, flags = {}, shown = 50, appliedPrograms = null;
// 'latest' follows the tail, 'reply' stops at the new byline, null leaves scrolling to the reader.
let follow = null, followFrame = null;
let measuredViewportHeight = window.innerHeight;
let observedScrollY = window.scrollY;
let readingOpening = false;
let readingStyleVersion = 0;
let renderQueue = Promise.resolve(), coordinator = null, factSnapshot = null;
let historyPending = false;
const receivedDuringGeneration = new Set();
// Upstream generation notifications emit without awaiting listeners. A listener may itself await
// another generation; holding a global event queue here would deadlock its streaming notifications.
function lifecycle(name, args) { broadcast(name, args).catch(error => notice(error.message)); }
// Both native notifications and command replies can carry the same saved state.
// Observe facts once independently of which transport delivers that state first.
function publishMessageFacts(next, tailBase) {
  const previous = factSnapshot; factSnapshot = next;
  if (!previous) return;
  // A command receipt can publish a different snapshot while rendering awaits a frame.
  // Use the short comparison only if the last facts still describe this delta's base.
  const prior = previous === tailBase ? [previous.messages.at(-1)] : previous.messages;
  const current = previous === tailBase ? [next.messages.at(-1)] : next.messages;
  if (prior !== current && (prior.length !== current.length ||
      current.some((message, index) => message.variantId !== prior[index]?.variantId ||
        message.status !== prior[index]?.status))) historyPending = true;
  if (historyPending && !next.generating && !next.messages.some(message => message.status === 'STREAMING')) {
    historyPending = false;
    lifecycle(settledHistoryEvent, [next.messages.length - 1]);
  }
  if (!next.generating && receivedDuringGeneration.size) {
    for (const message of next.messages) {
      if (receivedDuringGeneration.has(message.variantId) && message.status === 'COMPLETE')
        lifecycle(tavernEvents.MESSAGE_RECEIVED, [message.message_id]);
    }
    receivedDuringGeneration.clear();
  }
  if (prior === current && previous.mvu === next.mvu) return;
  const previousMessages = new Map(prior.map(message => [message.turnId, message]));
  for (const message of current) {
    const before = previousMessages.get(message.turnId);
    if (!before && message.status === 'COMPLETE' && message.role === 'user') lifecycle(tavernEvents.MESSAGE_SENT, [message.message_id]);
    if (before && before.swipe_id !== message.swipe_id) lifecycle(tavernEvents.MESSAGE_SWIPED, [message.message_id]);
    if (message.status === 'COMPLETE' && ((!before && message.role !== 'user') || before?.status === 'STREAMING')) {
      // MESSAGE_RECEIVED handlers may edit the reply. The native generation still owns it during finalization.
      if (next.generating) receivedDuringGeneration.add(message.variantId);
      else lifecycle(tavernEvents.MESSAGE_RECEIVED, [message.message_id]);
    }
    if (before && before.message !== message.message && message.status === 'COMPLETE') lifecycle(tavernEvents.MESSAGE_UPDATED, [message.message_id]);
  }
  if (previous.mvu !== next.mvu && next.mvu && JSON.stringify(previous.mvu) !== JSON.stringify(next.mvu))
    lifecycle(mvuEvents.VARIABLE_UPDATE_ENDED, [next.mvu, previous.mvu]);
}
function rpc(method, args = {}, extra = {}) {
  const id = String(++sequence);
  return new Promise((resolve, reject) => {
    const packet = JSON.stringify({ id, epoch, method, args, revision: snapshot?.revision, ...extra });
    if (packet.length > 3 * 1024 * 1024) throw new Error('网页请求超过 3 MiB，未保存');
    pending.set(id, { resolve, reject });
    window.PlayerBridge.postMessage(packet);
  });
}
function post(frame, data) { frame.element.contentWindow?.postMessage({ ...data, epoch }, frame.origin); }
function notice(message) { document.getElementById('notice').textContent = String(message ?? ''); }
let toastTimer;
function showToast(message) {
  const toast = document.getElementById('toast');
  clearTimeout(toastTimer);
  toast.textContent = String(message ?? '');
  toastTimer = setTimeout(() => { toast.textContent = ''; }, 3500);
}
function button(text, action, disabled = false) {
  const node = document.createElement('button'); node.textContent = text; node.disabled = disabled;
  node.addEventListener('click', () => Promise.resolve(action()).catch(error => notice(error.message)));
  return node;
}
const ui = (action, id) => rpc('ui.' + action, id ? { id } : { variant: snapshot.messages.at(-1)?.variantId });
// An origin can be thousands of messages from the tail. Open a bounded window around it.
let historyEnd = null;
function endOfWindow() { return Math.min(historyEnd ?? snapshot.messages.length, snapshot.messages.length); }
function setFollow(mode) {
  if (mode === follow) return;
  follow = mode;
  // Chromium can restore the old offset after a tall candidate shrinks and the
  // next reply grows. Let only one of the shell and browser anchor the viewport.
  document.documentElement.style.overflowAnchor = mode ? 'none' : '';
}
function scrollToPosition(top) {
  window.scrollTo({ top });
  observedScrollY = window.scrollY;
  updateBottomButton();
}
function followLayout() {
  if (!follow) return updateBottomButton();
  if (followFrame !== null) return;
  followFrame = requestAnimationFrame(() => {
    followFrame = null;
    if (!follow || historyEnd !== null || focusInFrame() || !window.getSelection().isCollapsed) return updateBottomButton();
    const last = snapshot?.messages.at(-1);
    const reply = follow === 'reply' && rows.get(last?.turnId)?.element;
    if (follow === 'reply' && !reply) return;
    // Follow short replies to the end, then leave 12 CSS pixels above the byline.
    const end = Math.max(0, document.documentElement.scrollHeight - window.innerHeight);
    const top = reply ? Math.max(0, Math.min(end, window.scrollY + reply.getBoundingClientRect().top - 12)) : end;
    if (Math.abs(top - window.scrollY) > 0.5) scrollToPosition(top);
    else updateBottomButton();
  });
}
function atBottom() {
  return document.documentElement.scrollHeight - measuredViewportHeight <= window.scrollY + 1;
}
function updateBottomButton() {
  const onlyGreeting = readingOpening && snapshot?.messages.length === 1;
  document.getElementById('bottom').hidden = onlyGreeting || (historyEnd === null && atBottom());
}
function pauseFollow() {
  setFollow(null);
  updateBottomButton();
}
const focusInFrame = () => document.activeElement?.tagName === 'IFRAME';
// Late images, font changes and expanding frames can change the layout without a host packet.
new ResizeObserver(followLayout).observe(document.body);
// A gesture can start after a render queues its frame but before scroll is delivered.
window.addEventListener('wheel', event => {
  if (follow && (event.deltaY < 0 || (event.deltaY > 0 && !atBottom()))) pauseFollow();
}, { passive: true });
window.addEventListener('touchmove', () => {
  if (follow && !atBottom()) pauseFollow();
}, { passive: true });
document.addEventListener('selectionchange', () => {
  if (!window.getSelection().isCollapsed) pauseFollow();
});
window.addEventListener('resize', () => {
  // A keyboard resize may clamp scrollY before this event. Keep the existing reading intent.
  measuredViewportHeight = window.innerHeight;
  observedScrollY = window.scrollY;
  sizeOpeningCover();
  for (const frame of frames.values()) if (frame.kind !== 'script') post(frame, { type: 'viewport', height: window.innerHeight });
  followLayout();
}, { passive: true });
window.addEventListener('scroll', () => {
  if (window.innerHeight !== measuredViewportHeight || window.scrollY === observedScrollY) return;
  // Shrinking content can clamp the viewport upwards to its new end. Only a downward
  // movement all the way to the end counts as the reader asking to follow again.
  if (!atBottom() || historyEnd !== null) setFollow(null);
  else if (window.scrollY > observedScrollY) { setFollow('latest'); readingOpening = false; }
  observedScrollY = window.scrollY;
  updateBottomButton();
}, { passive: true });
document.getElementById('bottom').onclick = () => {
  readingOpening = false;
  setFollow('latest');
  if (historyEnd === null) scrollToPosition(document.documentElement.scrollHeight);
  else {
    historyEnd = null; shown = 50;
    renderQueue = renderQueue.then(() => render());
  }
};
// The tail controls can be tapped before the last few pixels have been scrolled.
// A subsequent gesture during the request can still cancel this follow intent.
actionsNode.addEventListener('click', event => {
  if (event.target.tagName === 'BUTTON' && !readingOpening) setFollow('latest');
});

function sizeOpeningCover() {
  // In an embedded Android WebView, CSS vh can be zero even after the native view is measured.
  if (window.innerHeight > 0) cover.style.setProperty('--cover-height-limit', `${Math.round(window.innerHeight * .3)}px`);
}
function renderOpeningCover(source) {
  if (source === (cover.dataset.source ?? null)) return;
  cover.replaceChildren();
  cover.style.removeProperty('--cover-art');
  cover.hidden = !source;
  if (!source) { delete cover.dataset.source; return; }
  sizeOpeningCover();
  cover.dataset.source = source;
  const image = document.createElement('img');
  image.alt = '角色卡面';
  image.onload = () => { image.classList.toggle('landscape', image.naturalWidth >= image.naturalHeight * 1.5); };
  image.onerror = () => { if (cover.firstChild === image) cover.hidden = true; };
  cover.append(image);
  image.src = source;
  cover.style.setProperty('--cover-art', 'url("' + image.src + '")');
}
document.getElementById('later').onclick = () => {
  pauseFollow();
  const end = endOfWindow(), next = Math.min(end + 50, snapshot.messages.length);
  shown += next - end;
  historyEnd = next === snapshot.messages.length ? null : next;
  renderQueue = renderQueue.then(() => render());
};
document.getElementById('earlier').onclick = () => {
  pauseFollow();
  const top = rows.get(snapshot.messages[Math.max(0, endOfWindow() - shown)]?.turnId)?.element;
  const offset = top?.getBoundingClientRect().top;
  shown += 50;
  renderQueue = renderQueue.then(() => render()).then(() => {
    if (top && offset !== undefined) window.scrollBy(0, top.getBoundingClientRect().top - offset);
  });
};

export function segments(text, incomplete = false) { return segmentMarkdown(text, incomplete); }

async function createFrame(kind, html, target, sourceId) {
  const result = await rpc('frame.create', { kind, html, messageId: target?.id, sourceId, viewportHeight: window.innerHeight });
  const element = document.createElement('iframe');
  element.setAttribute('sandbox', 'allow-scripts allow-same-origin');
  element.setAttribute('referrerpolicy', 'no-referrer'); element.title = kind === 'script' ? '会话脚本' : '消息内容';
  const frame = { element, token: result.token, origin: new URL(result.url).origin, kind, messageId: target?.message_id, requests: new Set() };
  frames.set(result.token, frame);
  if (kind === 'page') lifecycle(iframeEvents.MESSAGE_IFRAME_RENDER_STARTED, [frame.token]);
  if (kind === 'session') { element.name = 'player_author_session'; element.hidden = true; element.style.display = 'none'; }
  element.src = result.url;
  return frame;
}
function dispose(frame) {
  if (!frame) return;
  if (coordinator && frame !== coordinator) post(coordinator, { type: 'dispose-owner', token: frame.token, accepted: [...frame.requests] });
  post(frame, { type: 'dispose' });
  frame.element.remove();
  frames.delete(frame.token);
  for (const [id, item] of eventAcks) if (item.frame === frame) { eventAcks.delete(id); item.reject(new Error('Runtime disposed')); }
  rpc('frame.dispose', { token: frame.token }).catch(() => {});
}
async function ensureCoordinator() {
  if (coordinator) return;
  const frame = await createFrame('session', '');
  coordinator = frame;
  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('会话运行环境启动超时')), 15000);
    frame.onLoaded = () => { clearTimeout(timer); resolve(); };
    document.body.append(frame.element);
  });
}
const statusLabels = { STREAMING: '正在生成…', CANCELLED: '已停止', INTERRUPTED: '生成已中断', ERROR: '生成失败' };
// 占位文案随状态分流，非 COMPLETE 的页面不再无限等待“回复完成后显示交互界面”。
const waitingLabels = { PARTIAL: '回复不完整，交互界面未装载', CANCELLED: '已停止生成，交互界面未装载', INTERRUPTED: '生成已中断，交互界面未装载', ERROR: '生成失败，交互界面未装载' };
const WAITING = '回复完成后显示交互界面';
function richText(html) {
  if (/<(?:style|table|div|span|form|input|img|details|section|html|body)\b/i.test(html)) return true;
  if (!/\sstyle\s*=/i.test(html)) return false;
  // Paragraphs, headings and other ordinary tags can carry author CSS too.
  // Inspect an inert fragment so escaped markup inside a code example stays plain.
  const template = document.createElement('template');
  template.innerHTML = html;
  return template.content.querySelector('[style]') !== null;
}
// HTML styles never share the trusted player's document or controls.
const SANITIZE = { ADD_TAGS: ['style'], FORBID_TAGS: ['script', 'iframe', 'object', 'embed', 'base', 'meta', 'link'],
  FORBID_ATTR: ['srcdoc'] };
let chatAvatars = {};
// Shell-only metadata stays outside the author session's snapshot and deltas.
let turnGuidance = new Map();
function renderByline(row, message) {
  const avatar = chatAvatars[message.role];
  if (!row.header) {
    row.header = document.createElement('header');
    row.byline = document.createElement('span');
    row.byline.className = 'message-byline';
    row.name = document.createElement('span');
    row.byline.append(row.name);
    const edit = button('', () => ui('edit', row.message.id), flags.busy);
    edit.className = 'message-edit';
    edit.title = '编辑消息';
    edit.setAttribute('aria-label', '编辑消息');
    row.header.append(row.byline, edit);
  }
  if (row.name.textContent !== message.name) row.name.textContent = message.name;
  if (avatar === row.avatarSrc) return;
  row.avatarSrc = avatar;
  row.byline.querySelector('img')?.remove();
  if (avatar) {
    const image = document.createElement('img');
    image.alt = '';
    image.addEventListener('error', () => image.remove(), { once: true });
    image.src = avatar;
    row.byline.prepend(image);
  }
}

function newRow() {
  return { element: document.createElement('article'), frames: [], segments: [], avatarSrc: null, header: null, byline: null, name: null,
    reasoningKey: null, reasoning: null, reasoningText: null, status: null, statusText: null, reasoningOpen: false,
    message: null, lastRenderedMessage: null, parsedSource: null, parsedIncomplete: null, parsedParts: null, rendered: false, forced: false };
}
function clearRow(row) {
  row.frames.forEach(dispose); row.frames = [];
  row.segments = []; row.element.replaceChildren();
  row.avatarSrc = null; row.header = null; row.byline = null; row.name = null;
  row.reasoningKey = null; row.reasoning = null; row.reasoningText = null;
  row.status = null; row.statusText = null;
  row.lastRenderedMessage = null;
}
// 段的身份是序号 + kind：kind 与内容都没变的段一律不触碰，也不重发视口或高度。
function segmentKey(kind, text, variantId) {
  return JSON.stringify(kind === 'page' ? [kind, text, variantId] : [kind, text]);
}
function removeSegmentFrames(row, segment) {
  for (const frame of [segment?.frame, ...(segment?.retiring ?? [])].filter(Boolean)) {
    dispose(frame); row.frames = row.frames.filter(item => item !== frame);
  }
}
function segmentNode(previous) {
  const node = previous?.node ?? document.createElement('div');
  node.className = 'message-segment'; return node;
}
function updateStatic(frame, html) {
  if (html.length > 2 * 1024 * 1024) throw new Error('网页超过 2 MiB');
  frame.staticHtml = html; frame.staticVersion = (frame.staticVersion ?? 0) + 1;
  if (frame.loaded) post(frame, { type: 'static-update', html, version: frame.staticVersion });
}
function revealSegment(row, segment) {
  const frame = segment.frame;
  if (!frames.has(frame.token) || frame.revealed) return;
  for (const retired of segment.retiring) {
    dispose(retired); row.frames = row.frames.filter(item => item !== retired);
  }
  segment.retiring = [];
  // Keep the new iframe attached: moving it through replaceChildren would reload its document.
  for (const node of [...segment.node.childNodes]) if (node !== frame.element) node.remove();
  frame.revealed = true; frame.element.classList.remove('frame-pending'); frame.element.inert = false;
  segment.node.style.minHeight = '';
  if (!matchMedia('(prefers-reduced-motion: reduce)').matches) {
    frame.element.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 120 });
  }
  followLayout();
  if (frame.kind === 'page') lifecycle(iframeEvents.MESSAGE_IFRAME_RENDER_ENDED, [frame.token]);
  row.rendered = true;
  lifecycle(row.message.role === 'user' ? tavernEvents.USER_MESSAGE_RENDERED : tavernEvents.CHARACTER_MESSAGE_RENDERED, [frame.messageId]);
}
// 未变的段由调用方直接复用，新节点只接在段列表尾部，顺序不会被这段整理打乱。
function placeRow(row) {
  const order = [row.before, row.header, row.reasoning, ...row.segments.map(segment => segment.node),
    row.guidance, row.status, row.after, row.paths].filter(Boolean);
  let position = 0;
  for (const node of order) {
    if (row.element.children[position] !== node) row.element.insertBefore(node, row.element.children[position] ?? null);
    position++;
  }
  while (row.element.children.length > position) row.element.children[position].remove();
}
async function buildSegment(row, message, part, kind, previous) {
  if (kind === 'text') {
    const template = document.createElement('template');
    template.innerHTML = DOMPurify.sanitize(part.text, { ...SANITIZE, ADD_TAGS: [],
      FORBID_TAGS: [...SANITIZE.FORBID_TAGS, 'style'], FORBID_ATTR: ['srcdoc', 'style', 'id', 'name'] });
    if (previous?.kind === 'text' && previous.variantId === message.variantId) {
      patchChildren(previous.content, template.content); previous.key = segmentKey(kind, part.text); return previous;
    }
    const node = segmentNode(previous), content = document.createElement('div');
    removeSegmentFrames(row, previous); node.replaceChildren(content); node.style.minHeight = '';
    patchChildren(content, template.content);
    return { kind, key: segmentKey(kind, part.text), node, content, variantId: message.variantId };
  }
  if (kind === 'static' && previous?.kind === 'static' && previous.variantId === message.variantId) {
    updateStatic(previous.frame, part.text); previous.key = segmentKey(kind, part.text); return previous;
  }
  const node = segmentNode(previous), height = node.getBoundingClientRect().height;
  if (kind === 'page' && previous?.kind === 'waiting') previous.content.textContent = '正在加载交互界面…';
  let retiring = [previous?.frame, ...(previous?.retiring ?? [])].filter(Boolean);
  // An executable page must lose its owner before its replacement starts running.
  for (const old of retiring) if (old.kind === 'page' || !old.revealed) {
    dispose(old); row.frames = row.frames.filter(item => item !== old);
  }
  retiring = retiring.filter(old => frames.has(old.token));
  if (!node.childNodes.length) {
    const loading = document.createElement('p'); loading.className = 'runtime-loading';
    loading.textContent = '正在加载内容…'; node.append(loading);
  }
  if (height) node.style.minHeight = height + 'px';
  // Static markup is sanitized inside its persistent sandbox before entering a document.
  const html = part.text;
  const frame = await createFrame(kind, html, message);
  frame.element.classList.add('frame-pending'); frame.element.inert = true; frame.revealed = false;
  if (height) frame.element.style.height = height + 'px';
  const segment = { kind, key: segmentKey(kind, part.text, message.variantId), node, frame, retiring, variantId: message.variantId };
  frame.onLoaded = version => {
    // A busy stream can advance between every static patch and its acknowledgement.
    // Reveal the first sanitized patch for this frame while later patches catch up.
    if (kind !== 'static' || version === frame.staticVersion || row.message.status === 'STREAMING') {
      revealSegment(row, segment);
    }
  };
  if (kind === 'static') updateStatic(frame, html);
  row.frames.push(frame); node.append(frame.element);
  return segment;
}
function guidanceDetails(value) {
  const details = document.createElement('details'), summary = document.createElement('summary'), text = document.createElement('div');
  details.className = 'turn-guidance';
  summary.textContent = '本轮提示';
  summary.addEventListener('click', pauseFollow);
  text.textContent = value;
  details.append(summary, text);
  return details;
}
function renderStatus(row, message, model) {
  const text = message.status === 'COMPLETE' ? null :
    message.status === 'PARTIAL' ? message.replyNotice || '回复可能不完整' : statusLabels[message.status] ?? '';
  if (row.statusText === text && row.streamingModel === model) return;
  row.statusText = text;
  row.streamingModel = model;
  if (text === null) {
    row.status?.remove();
    row.status = null;
    return;
  }
  row.status ??= document.createElement('p');
  row.status.className = 'status';
  row.status.textContent = text;
  if (model) {
    const name = document.createElement('span');
    name.className = 'streaming-model';
    name.textContent = ' · ' + model;
    row.status.append(name);
  }
}
async function renderRow(row, message, guidance, model) {
  row.message = message;
  if (row.forced) { row.forced = false; clearRow(row); }
  if (row.guidanceText !== guidance) {
    row.guidanceText = guidance;
    row.guidance = guidance ? guidanceDetails(guidance) : null;
  }
  renderByline(row, message);
  const reasoning = message.reasoning ?? [], reasoningKey = JSON.stringify(reasoning);
  if (!reasoning.length) {
    if (row.reasoning) { row.reasoning.remove(); row.reasoning = null; row.reasoningText = null; }
    row.reasoningKey = null;
  } else if (row.reasoningKey !== reasoningKey) {
    row.reasoningKey = reasoningKey;
    if (row.reasoning) row.reasoningText.textContent = reasoning.join('\n\n');
    else {
      const details = document.createElement('details'), summary = document.createElement('summary'), text = document.createElement('div');
      summary.textContent = '思考过程'; text.textContent = reasoning.join('\n\n');
      // 流式期间每次刷新都会原地改写内容；展开状态记在行上，读者打开后不会被折回去。
      details.open = row.reasoningOpen;
      summary.addEventListener('click', pauseFollow);
      details.addEventListener('toggle', () => { row.reasoningOpen = details.open; });
      details.append(summary, text); row.reasoning = details; row.reasoningText = text;
    }
  }
  const next = [];
  const source = message.display ?? message.message;
  const incomplete = message.status !== 'COMPLETE';
  if (row.parsedSource !== source || row.parsedIncomplete !== incomplete || !row.parsedParts) {
    row.parsedParts = segments(source, incomplete); row.parsedSource = source; row.parsedIncomplete = incomplete;
  }
  for (const [index, parsed] of row.parsedParts.entries()) {
    const part = parsed.kind === 'normal' && message.displayChanges
      ? { ...parsed, text: applyDisplayChanges(parsed.text, message.displayChanges) } : parsed;
    const previous = row.segments[index];
    if ((part.kind === 'page' || part.kind === 'pending') && incomplete) {
      // 非 COMPLETE 不建 page 帧；占位文案原地随状态改写，不再无限等待。
      const text = waitingLabels[message.status] ?? WAITING;
      if (previous?.kind === 'waiting') {
        if (previous.key !== text) { previous.content.textContent = text; previous.key = text; }
        next.push(previous); continue;
      }
      const node = segmentNode(previous), content = document.createElement('p');
      content.className = 'runtime-loading'; content.textContent = text;
      removeSegmentFrames(row, previous); node.replaceChildren(content); node.style.minHeight = '';
      next.push({ kind: 'waiting', key: text, node, content });
      continue;
    }
    // Once promoted, keep this candidate's static document even if a later projection is plain.
    const kind = part.kind === 'page' ? 'page' : richText(part.text) ||
      (previous?.kind === 'static' && previous.variantId === message.variantId) ? 'static' : 'text';
    const key = segmentKey(kind, part.text, message.variantId);
    if (previous?.kind === kind && previous.key === key && previous.variantId === message.variantId) { next.push(previous); continue; }
    next.push(await buildSegment(row, message, part, kind, previous));
  }
  for (const segment of row.segments.slice(next.length)) {
    removeSegmentFrames(row, segment);
    segment.node.remove();
  }
  row.segments = next;
  renderStatus(row, message, model);
  placeRow(row);
  // 行级标记：内容变化只重建变化的段，渲染事件仍按消息只发一次。
  if (!row.rendered && message.status === 'COMPLETE' && row.frames.length === 0) {
    row.rendered = true;
    lifecycle(message.role === 'user' ? tavernEvents.USER_MESSAGE_RENDERED : tavernEvents.CHARACTER_MESSAGE_RENDERED, [message.message_id]);
  }
}
// These controls belong to the trusted chat shell and are never sent to card frames.
function renderLinks(row, message) {
  const origin = flags.originTurn === message.turnId ? flags.parentTitle : null;
  const count = flags.paths?.[message.turnId] ?? 0;
  const key = JSON.stringify([origin, flags.originBefore, count]);
  if (row.linksKey !== key) {
    row.linksKey = key;
    const source = origin ? button('从《' + origin + '》分出 · 查看原处', () => ui('origin', message.turnId)) : null;
    row.before = flags.originBefore ? source : null;
    row.after = flags.originBefore ? null : source;
    row.paths = count ? button('另有 ' + count + ' 种走法', () => ui('paths', message.turnId)) : null;
    placeRow(row);
  }
  for (const control of [row.before, row.after, row.paths]) if (control) {
    control.className = 'branch-link'; control.disabled = flags.busy;
  }
}
let lastAnchor = null;
async function render() {
  if (!snapshot) return;
  const anchor = flags.anchor && flags.anchor !== lastAnchor ? flags.anchor : null;
  const target = anchor ? snapshot.messages.findIndex(message => message.turnId === anchor) : -1;
  if (target >= 0) {
    const end = Math.min(snapshot.messages.length, target + 40);
    historyEnd = end < snapshot.messages.length ? end : null;
    shown = 50; setFollow(null);
  }
  const end = endOfWindow();
  renderOpeningCover(end <= shown ? flags.openingCover ?? null : null);
  const visible = snapshot.messages.slice(Math.max(0, end - shown), end), ids = new Set(visible.map(m => m.turnId));
  for (const [id, row] of rows) if (!ids.has(id)) { row.frames.forEach(dispose); row.element.remove(); rows.delete(id); }
  for (const [position, message] of visible.entries()) {
    let row = rows.get(message.turnId);
    if (!row) { row = newRow(); rows.set(message.turnId, row); }
    row.frames.forEach(frame => { frame.messageId = message.message_id; });
    row.element.dataset.role = message.role;
    const guidance = message.role === 'user' ? turnGuidance.get(message.id) : undefined;
    const model = message.status === 'STREAMING' ? flags.streamingModelName : undefined;
    if (row.lastRenderedMessage !== message || row.forced || row.guidanceText !== guidance || row.streamingModel !== model) {
      await renderRow(row, message, guidance, model); row.lastRenderedMessage = message;
    } else if (row.avatarSrc !== chatAvatars[message.role]) renderByline(row, message);
    renderLinks(row, message);
    row.element.querySelector('header button').disabled = flags.busy || message.role === 'system';
    if (messagesNode.children[position] !== row.element) messagesNode.insertBefore(row.element, messagesNode.children[position] ?? null);
  }
  document.getElementById('earlier').hidden = shown >= end;
  document.getElementById('later').hidden = end >= snapshot.messages.length;
  actionsNode.hidden = end < snapshot.messages.length;
  actionsNode.replaceChildren();
  const turnBusy = flags.canRequestTurn === undefined ? flags.busy : !flags.canRequestTurn;
  if (flags.retryAvailable) actionsNode.append(button('重试这一轮', () => ui('retry'), turnBusy));
  const last = snapshot.messages[snapshot.messages.length - 1];
  if (last && flags.variantNavigationAvailable) {
    actionsNode.append(button('上一条', () => ui('previous'), turnBusy || last.swipe_id === 0));
    const label = document.createElement('span'); label.textContent = `${last.swipe_id + 1} / ${last.swipes.length}`; actionsNode.append(label);
    actionsNode.append(button('下一条', () => ui('next'), turnBusy || last.swipe_id === last.swipes.length - 1));
  }
  if (flags.regenerateAvailable) {
    const alternatives = document.createElement('div');
    alternatives.className = 'reply-actions';
    alternatives.append(button('重新生成', () => ui('regenerate'), turnBusy));
    if (last && flags.rewriteAvailable) alternatives.append(button('改写',
      () => rpc('ui.rewrite', { id: last.id, variant: last.variantId }), turnBusy));
    actionsNode.append(alternatives);
  }
  if (anchor) {
    if (target >= 0) {
      rows.get(anchor)?.element.scrollIntoView({ block: 'start' });
      observedScrollY = window.scrollY;
    }
    else notice('原消息已移除');
    lastAnchor = anchor;
  }
  followLayout();
  await updateScripts();
}

async function updateScripts() {
  if (flags.running || flags.browserGenerating) return;
  // Deltas keep unchanged objects. A fresh full snapshot goes through the id/hash checks
  // below and keeps matching frames, including their listeners and live globals.
  const { program, presetProgram, preparedPresetId } = snapshot;
  if (appliedPrograms && appliedPrograms.program === program && appliedPrograms.presetProgram === presetProgram &&
      appliedPrograms.preparedPresetId === preparedPresetId) return;
  appliedPrograms = null;
  const wanted = new Map();
  for (const current of [program, presetProgram]) {
    if (!current) continue;
    if (current.diagnostics?.length) notice(current.diagnostics.join('\n'));
    for (const source of current.sources ?? []) if (source.enabled && !current.mvuSourceIds?.includes(source.id) && !current.blockedSourceIds?.includes(source.id)) wanted.set(source.id, source);
  }
  for (const [id, item] of scriptFrames) {
    if (wanted.get(id)?.sha256 !== item.hash || (id.startsWith('preset:') && item.presetId !== preparedPresetId)) {
      dispose(item.frame); item.node.remove(); scriptFrames.delete(id);
    }
  }
  for (const [id, source] of wanted) if (!scriptFrames.has(id)) {
    const frame = await createFrame('script', '', null, id), node = document.createElement('span');
    frame.element.className = 'script-surface';
    document.body.append(frame.element);
    document.getElementById('scripts').append(node);
    const item = { frame, node, hash: source.sha256, presetId: preparedPresetId };
    scriptFrames.set(id, item); scriptButtons(item, source.buttons ?? []);
  }
  appliedPrograms = { program, presetProgram, preparedPresetId };
}
function scriptButtons(item, buttons) {
  item.node.querySelectorAll('button').forEach(b => b.remove());
  for (const value of buttons) if (value.visible !== false && typeof value.name === 'string') {
    item.node.append(button(value.name, () => broadcast('player_button:' + [...scriptFrames].find(([, v]) => v === item)?.[0] + ':' + value.name, [])));
  }
}
function dispatchTo(frame, name, args) {
  return new Promise((resolve, reject) => {
    const id = 'dispatch-' + (++sequence);
    // A valid listener may await a whole generation. Its lifetime, not an arbitrary
    // ten-second timeout, bounds this acknowledgement.
    eventAcks.set(id, { frame, resolve, reject });
    post(frame, { type: 'event', id, name, args });
  });
}
async function broadcast(name, args) {
  if (coordinator?.loaded) await dispatchTo(coordinator, name, args);
}
window.addEventListener('message', async event => {
  if (event.data?.channel !== 'player-frame' || event.data.epoch !== epoch) return;
  const frame = [...frames.values()].find(f => f.element.contentWindow === event.source && f.origin === event.origin);
  if (!frame) return;
  const data = event.data;
  if (data.type === 'script-surface' && frame.kind === 'script' && Array.isArray(data.rects)) {
    const paths = [];
    for (const rect of data.rects) {
      if (!Array.isArray(rect) || rect.length !== 4 || !rect.every(Number.isFinite)) continue;
      const [left, top, right, bottom] = rect;
      if (left < right && top < bottom) paths.push(`M${left} ${top}H${right}V${bottom}H${left}Z`);
    }
    frame.element.style.pointerEvents = paths.length ? 'auto' : '';
    frame.element.style.clipPath = paths.length ? `path('${paths.join(' ')}')` : '';
  } else if (data.type === 'resize' && frame.kind !== 'script') {
    const height = Number(data.height);
    if (Number.isFinite(height) && height > 0) {
      // 实测高度记在帧上：该段按契约重建时用它预置新 iframe，文档高度不会骤降。
      frame.height = Math.min(height, MAX_FRAME_HEIGHT);
      if (frame.element.style.height === frame.height + 'px') return;
      frame.element.style.height = frame.height + 'px';
      if (frame.revealed !== false) followLayout();
    }
  } else if (data.type === 'loaded') {
    frame.loaded = true;
    if (readingStyleVersion) post(frame, { type: 'appearance', version: readingStyleVersion });
    if (frame.kind === 'session') { post(frame, { type: 'snapshot', snapshot }); frame.onLoaded?.(); return; }
    if (frame.kind === 'static') post(frame, { type: 'static-update', html: frame.staticHtml, version: frame.staticVersion });
    else frame.onLoaded?.();
    // 建帧到加载完成之间可能已经发生过视口变化（键盘、旋转、分屏），补发一次当前可见高度。
    if (frame.kind !== 'script') post(frame, { type: 'viewport', height: window.innerHeight });
  } else if (data.type === 'static-applied') {
    if (frame.kind === 'static') frame.onLoaded?.(data.version);
  } else if (data.type === 'notice') {
    if (data.level === 'buttons') {
      const item = [...scriptFrames.values()].find(item => item.frame === frame); if (item && Array.isArray(data.message)) scriptButtons(item, data.message);
    } else if (data.level === 'success' || data.level === 'info') showToast(data.message);
    else notice(data.message);
  } else if (data.type === 'request') {
    frame.requests.add(data.id);
    try {
      if (frame.kind === 'static' || frame.kind === 'session') throw new Error('Static HTML has no host capability');
      const result = await rpc('host.' + data.method, data.args, { actorToken: frame.token, revision: data.revision });
      if (result.snapshot) {
        // Do not replace render metadata with the smaller authoritative host state.
        const previousMessages = new Map(snapshot.messages.map(message => [message.id, message]));
        snapshot = { ...snapshot, ...result.snapshot, messages: result.snapshot.messages.map(m => ({
          ...previousMessages.get(m.id), ...m, displayChanges: m.displayChanges,
        })) };
        if (coordinator) post(coordinator, { type: 'snapshot', snapshot });
        publishMessageFacts(snapshot);
      }
      if (result.refresh && result.refresh.mode !== 'none') {
        const refresh = result.refresh;
        renderQueue = renderQueue.then(async () => {
          for (const message of snapshot.messages) if (refresh.mode === 'all' || refresh.messageIds.includes(message.message_id)) {
            const row = rows.get(message.turnId); if (row) row.forced = true;
          }
          await render();
          if (refresh.mode === 'all') lifecycle(tavernEvents.CHAT_CHANGED, [snapshot.conversationId]);
        }).catch(error => notice(error.message));
        await renderQueue;
      }
      // The coordinator already received the committed snapshot above. A refresh may have
      // delivered a newer native delta while rendering, so acknowledge only the return value.
      post(coordinator, { type: 'command-result', token: frame.token, id: data.id, result: { value: result.value } });
    } catch (error) { post(coordinator, { type: 'command-result', token: frame.token, id: data.id, error: error.message }); }
    finally { frame.requests.delete(data.id); }
  } else if (data.type === 'event-ack') {
    const item = eventAcks.get(data.id); if (!item || item.frame !== frame) return;
    eventAcks.delete(data.id); data.error ? item.reject(new Error(data.error)) : item.resolve();
  }
});

async function apply(packet) {
  const previous = snapshot, oldFlags = flags;
  const entered = packet.epoch !== epoch;
  if (entered) {
    epoch = packet.epoch; shown = 50; historyEnd = null; lastAnchor = null; appliedPrograms = null;
    readingOpening = !!packet.flags.startAtOpening && !packet.flags.anchor;
    setFollow(readingOpening ? null : 'latest');
    if (readingOpening) scrollToPosition(0);
    // 换 epoch 后旧行不再属于当前会话，整行移除，不能只留下悬挂的帧与节点。
    for (const row of rows.values()) { row.frames.forEach(dispose); row.element.remove(); }
    rows.clear();
  }
  let tailBase;
  if (packet.type === 'delta') {
    if (!snapshot) throw new Error('Missing initial conversation snapshot');
    const changes = applyPresetSelection(snapshot.presetLibrary, packet.changes, packet.presetSelection);
    if (isTailDelta(snapshot.messages, packet)) tailBase = snapshot;
    snapshot = { ...snapshot, ...changes, messages: applyMessageDelta(snapshot.messages, packet) };
  } else snapshot = packet.snapshot;
  if (entered && readingOpening && snapshot.messages.length > shown) historyEnd = shown;
  if (!entered && previous && readingOpening && snapshot.messages.length > previous.messages.length &&
      snapshot.messages.slice(previous.messages.length).some(message => message.role === 'user')) {
    readingOpening = false; setFollow('latest'); historyEnd = null;
  }
  const last = snapshot.messages.at(-1), priorLast = previous?.messages.at(-1);
  const replyEntry = packet.flags.replyEntry && (entered || packet.flags.replyEntry !== oldFlags.replyEntry);
  if (replyEntry && !packet.flags.anchor) {
    readingOpening = false; historyEnd = null; setFollow('latest');
  }
  // Only a new identity starts a fresh reading position. Completion, metadata and
  // late layout changes must preserve a manual scroll or explicit jump to the end.
  const changedTail = !entered && (last?.turnId !== priorLast?.turnId || last?.variantId !== priorLast?.variantId);
  if (follow && (changedTail || replyEntry || (entered && last?.status === 'STREAMING'))) {
    setFollow(last?.role === 'assistant' ? 'reply' : 'latest');
  }
  if (!entered && historyEnd === null && previous && snapshot.messages.length > previous.messages.length)
    shown += snapshot.messages.length - previous.messages.length;
  const avatarsChanged = packet.avatars !== undefined;
  if (avatarsChanged || packet.type === 'snapshot') chatAvatars = packet.avatars ?? {};
  if (packet.turnGuidance !== undefined || packet.type === 'snapshot') turnGuidance = new Map(Object.entries(packet.turnGuidance ?? {}));
  flags = packet.flags;
  await ensureCoordinator();
  if (packet.type === 'delta') post(coordinator, { type: 'delta', changes: packet.changes, messages: packet.messages,
    presetSelection: packet.presetSelection,
    ...(!packet.order || (packet.order.length === previous.messages.length && packet.order.every((id, index) => id === previous.messages[index].turnId))
      ? {} : { order: packet.order }) });
  else post(coordinator, { type: 'snapshot', snapshot });
  notice(flags.notice);
  const draftOnly = packet.type === 'delta' && !packet.messages.length && !packet.order && !packet.presetSelection &&
    Object.keys(packet.changes).every(key => key === 'draft' || key === 'revision') && JSON.stringify(oldFlags) === JSON.stringify(flags);
  if (!draftOnly || avatarsChanged || packet.turnGuidance !== undefined) await render();
  publishMessageFacts(snapshot, tailBase);
  if (!previous) { lifecycle(tavernEvents.CHAT_CHANGED, [snapshot.conversationId]); return; }
  const generation = snapshot.generation, prior = previous.generation;
  if (generation?.id && generation.id !== prior?.id) lifecycle(iframeEvents.GENERATION_STARTED, [generation.id]);
  if (generation?.stream && generation.text !== prior?.text) {
    lifecycle(iframeEvents.STREAM_TOKEN_RECEIVED_FULLY, [generation.text, generation.id]);
    lifecycle(iframeEvents.STREAM_TOKEN_RECEIVED_INCREMENTALLY, [generation.text.slice(generation.id === prior?.id ? prior.text.length : 0), generation.id]);
  }
  if (generation?.status === 'complete' && (prior?.status !== 'complete' || prior?.id !== generation.id)) lifecycle(iframeEvents.GENERATION_ENDED, [generation.text, generation.id]);
  if (!oldFlags.running && flags.running) lifecycle(tavernEvents.GENERATION_STARTED, ['normal']);
  if (oldFlags.running && !flags.running) lifecycle(tavernEvents.GENERATION_ENDED, [snapshot.messages.length - 1]);

}
globalThis.Player = {
  receive(packet) {
    if (packet.type === 'appearance') {
      if (packet.version === readingStyleVersion) return;
      readingStyleVersion = packet.version;
      document.getElementById('reading-style').href = '/web/palette.css?v=' + readingStyleVersion;
      for (const frame of frames.values()) if (frame.loaded) post(frame, packet);
      return;
    }
    if (packet.type === 'fatal') {
      notice(packet.message);
      if (coordinator) post(coordinator, { type: 'fatal', message: packet.message });
      return;
    }
    if (packet.type === 'result') {
      const item = pending.get(packet.id); if (!item) return; pending.delete(packet.id);
      packet.error ? item.reject(new Error(packet.error)) : item.resolve(packet.result); return;
    }
    if (packet.type === 'snapshot' || packet.type === 'delta') renderQueue = renderQueue.then(() => apply(packet)).catch(error => notice(error.message));
  },
};
rpc('ready').catch(error => notice(error.message));
