import test from 'node:test';
import assert from 'node:assert/strict';
import { paragraphs } from '../src/reading.mjs';

const text = result => result.map(runs => runs.map(r => r.text).join('')).join('\n\n');

test('reading paragraphs preserve display replacements, emphasis and hard breaks', () => {
  const result = paragraphs('雨停了。\n下一行\n\n**原话**和*回声*。', { 原话: '别开门' });
  assert.equal(text(result), '雨停了。\n下一行\n\n别开门和回声。');
  assert.equal(result[1][0].bold, true);
  assert.equal(result[1][2].italic, true);
});

test('extract static page words without copying controls, scripts or hidden instructions', () => {
  const source = '开场。\n\n~~~html\n<html><head><style>p{padding:2em;color:red}</style></head>' +
    '<body><p>钟响了。</p><div hidden>秘密</div><button onclick="privateAction()">行动</button>' +
    '<script>privateSource()</script></body></html>\n~~~\n\n尾声。';
  assert.equal(text(paragraphs(source)), '开场。\n\n钟响了。\n\n〔互动内容〕\n\n尾声。');
  assert.equal(text(paragraphs('<think>secret\n\nmore secret</think>\n\n落雨。')), '落雨。');
  assert.equal(text(paragraphs('<span hidden>secret\n\nmore secret</span>\n\n落雨。')), '落雨。');
  assert.equal(text(paragraphs('<style>.private{display:none}</style><p class="private">暗号</p>')), '〔互动内容〕');
  assert.equal(text(paragraphs('![封面](https://example.org/private.png)')), '〔图片〕');
});

test('a styled fold added to recent replies leaves adjacent story paragraphs intact', () => {
  const fold = '<div><style>.panel{position:relative}.panel[open]>.label{animation:a 1s}' +
    '@keyframes a{from{opacity:0}to{opacity:1}}</style>' +
    '<details class="panel"><summary>展开</summary><div>思考</div></details><script>private()</script></div>';
  const result = paragraphs('夜色渐深。\n\n' + fold + '\n\n**敲门声**。', { 敲门声: '脚步声' });
  assert.equal(text(result), '夜色渐深。\n\n〔互动内容〕\n\n脚步声。');
  assert.equal(result.at(-1)[0].bold, true);
});

test('page styles block only affected subtrees, including summaries and conditional rules', () => {
  const page = '~~~html\n<html><head><style>.scene{display:flex;gap:8px;background-color:navy}' +
    '.menu{display:none} #action{visibility:hidden} @media(screen){.quiet{opacity:0}}</style></head>' +
    '<body><div class="scene"><p>窗开了。</p></div><div class="menu">菜单</div><div id="action">暗号</div>' +
    '<details><summary class="quiet">隐藏标签</summary>秘密</details><p>风停了。</p></body></html>\n~~~';
  assert.equal(text(paragraphs(page)), '窗开了。\n\n〔互动内容〕\n\n〔互动内容〕\n\n〔互动内容〕\n\n风停了。');
  assert.equal(text(paragraphs('<details><summary>提示</summary>秘密</details>')), '提示');
  assert.equal(text(paragraphs('<details open><summary>提示</summary>线索</details>')), '提示\n\n线索');
});

test('split inline content and unknown style scopes remain private', () => {
  const split = '<style>.hidden{display:none}</style>\n\n<span class="hidden">秘密\n\n更多秘密</span>\n\n正文';
  assert.equal(text(paragraphs(split)), '〔互动内容〕\n\n正文');
  for (const css of ['@import "theme.css";', '.panel + p{display:none}', '.panel{display:none;', '*{opacity:0}']) {
    assert.equal(text(paragraphs('<style>' + css + '</style><div class="panel"></div><p>秘密</p>')), '〔互动内容〕');
  }
  const external = '~~~html\n<html><head><link rel="stylesheet" href="theme.css"></head><body>秘密</body></html>\n~~~';
  assert.equal(text(paragraphs(external)), '〔互动内容〕');
});

test('the same narrative survives a depth-limited reader template and its removal', () => {
  const story = '灯灭了。\n脚步渐近。\n\n**不要开门**。';
  const original = '<now_plot>\n' + story + '\n</now_plot>';
  const expected = '灯灭了。\n脚步渐近。\n\n不要开门。';
  const page = '~~~html\n<html><head><link rel="stylesheet" href="theme.css"></head>' +
    '<body><div><nav>设置</nav><div aria-hidden="true">装饰</div><div class="reader">\n' +
    story + '\n</div><div>结束</div></div><script>private()</script></body></html>\n~~~';
  const result = paragraphs(page, {}, false, '<draft>秘密</draft>' + original + '<action>行动</action>');
  assert.equal(text(result), expected);
  assert.equal(result[1][0].bold, true);
  assert.equal(text(paragraphs(original)), expected);
  assert.equal(text(paragraphs(page, {}, true, original)), '〔互动内容〕');
  const panel = '<div><style>.fold{position:relative}</style><details class="fold">秘密</details></div>';
  const actions = '~~~html\n<html><body><button>操作</button></body></html>\n~~~';
  assert.equal(text(paragraphs([panel, page, actions].join('\n\n'), {}, false, original)), expected);
  assert.equal(text(paragraphs(actions, {}, false, original)), '〔互动内容〕');
});

test('never dump source, hidden narrative or author controls to rescue a styled page', () => {
  const page = body => '~~~html\n<html><head><link rel="stylesheet" href="theme.css">' +
    '<style>.private { display:none }</style></head><body>' + body + '</body></html>\n~~~';
  const content = '<story>秘密</story>';
  for (const body of ['<div class="private">秘密</div>', '<button>秘密</button>', '<div>另一个版本</div>',
    '<div hidden>秘密</div>', '<script>秘密</script>', '<details>秘密</details>', '<textarea>秘密</textarea>']) {
    assert.equal(text(paragraphs(page(body), {}, false, content)), '〔互动内容〕');
  }
  for (const source of ['秘密', '<think>' + content + '</think>', '<story hidden>秘密</story>', '<summary>秘密</summary>']) {
    assert.equal(text(paragraphs(page('秘密'), {}, false, source)), '〔互动内容〕');
  }
  assert.equal(text(paragraphs(page('秘密').replace('<html>', '<html class="private">'), {}, false, content)), '〔互动内容〕');
});

test('match repeated paragraphs and inline emphasis without including hidden or extra copies', () => {
  const story = '<p>等。</p><p>风<span hidden>秘密</span><em>停</em>了。</p><p>等。</p>第一行\n\t第二行\n   \n第三行';
  const page = '~~~html\n<html><link rel="stylesheet" href="theme.css"><body><div>' +
    story + '</div><p>等。</p></body></html>\n~~~';
  const result = paragraphs(page, {}, false, '<story>' + story + '</story>');
  assert.equal(text(result), '等。\n\n风停了。\n\n等。\n\n第一行\n第二行\n\n第三行');
  assert.equal(result[1][1].italic, true);
  const hidden = '<style>.private{display:none}</style>\n\n<now_plot class="private">秘密\n\n更多秘密</now_plot>';
  assert.equal(text(paragraphs(hidden + '\n\n正文')), '〔互动内容〕\n\n正文');
  assert.equal(text(paragraphs('<action>秘密\n\n更多秘密</action>\n\n正文')), '正文');
});
