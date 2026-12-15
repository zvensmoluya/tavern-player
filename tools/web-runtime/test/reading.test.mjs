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
  assert.equal(text(paragraphs(source)), '开场。\n\n钟响了。\n\n尾声。');
  assert.equal(text(paragraphs('<think>secret\n\nmore secret</think>\n\n落雨。')), '落雨。');
  assert.equal(text(paragraphs('<span hidden>secret\n\nmore secret</span>\n\n落雨。')), '落雨。');
  assert.equal(text(paragraphs('<style>.private{display:none}</style><p class="private">暗号</p>')), '');
  assert.equal(text(paragraphs('![封面](https://example.org/private.png)')), '〔图片〕');
});

test('a styled fold added to recent replies leaves adjacent story paragraphs intact', () => {
  const fold = '<div><style>.panel{position:relative}.panel[open]>.label{animation:a 1s}' +
    '@keyframes a{from{opacity:0}to{opacity:1}}</style>' +
    '<details class="panel"><summary>展开</summary><div>思考</div></details><script>private()</script></div>';
  const result = paragraphs('夜色渐深。\n\n' + fold + '\n\n**敲门声**。', { 敲门声: '脚步声' });
  assert.equal(text(result), '夜色渐深。\n\n脚步声。');
  assert.equal(result.at(-1)[0].bold, true);
});

test('page styles block only affected subtrees, including summaries and conditional rules', () => {
  const page = '~~~html\n<html><head><style>.scene{display:flex;gap:8px;background-color:navy}' +
    '.menu{display:none} #action{visibility:hidden} @media(screen){.quiet{opacity:0}}</style></head>' +
    '<body><div class="scene"><p>窗开了。</p></div><div class="menu">菜单</div><div id="action">暗号</div>' +
    '<details><summary class="quiet">隐藏标签</summary>秘密</details><p>风停了。</p></body></html>\n~~~';
  assert.equal(text(paragraphs(page)), '窗开了。\n\n风停了。');
  assert.equal(text(paragraphs('<details><summary>提示</summary>秘密</details>')), '提示');
  assert.equal(text(paragraphs('<details open><summary>提示</summary>线索</details>')), '提示\n\n线索');
});

test('split inline content and unknown style scopes remain private', () => {
  const split = '<style>.hidden{display:none}</style>\n\n<span class="hidden">秘密\n\n更多秘密</span>\n\n正文';
  assert.equal(text(paragraphs(split)), '正文');
  for (const css of ['@import "theme.css";', '.panel + p{display:none}', '.panel{display:none;', '*{opacity:0}']) {
    assert.equal(text(paragraphs('<style>' + css + '</style><div class="panel"></div><p>秘密</p>')), '');
  }
  const external = '~~~html\n<html><head><link rel="stylesheet" href="theme.css"></head><body>秘密</body></html>\n~~~';
  assert.equal(text(paragraphs(external)), '');
});

test('read stored prose before any preset splits it, deletes words or wraps it in a page', () => {
  for (const tag of ['now_plot', 'content', 'dream_body', '正文', 'story', 'main_text']) {
    const story = '<' + tag + '>\n灯灭了。\n脚步渐近。\n\n**不要开门**。';
    for (const end of ['', '</' + tag + '>', '</sto']) {
      const result = paragraphs('<draft>草稿</draft>\n' + story + end);
      assert.equal(text(result), '灯灭了。\n脚步渐近。\n\n不要开门。');
      assert.equal(result[1][0].bold, true);
    }
  }
  assert.equal(text(paragraphs('独白。\n\n<button>操作</button>\n\n后文。')), '独白。\n\n后文。');
  assert.equal(text(paragraphs('无关前缀<-begin-response->\n<content>正文</content>\n<-end-response->其余')), '正文');
  assert.equal(text(paragraphs('前言。</draft>\n正文')), '正文');
  assert.equal(text(paragraphs('“<user>，来吧。”')), '“{{user}}，来吧。”');
});

test('retain final revisions, including CDATA, without draft, auxiliary state or suggestions', () => {
  const source = '<simple_thinking>思考\n\n更多思考</simple_thinking><dream_plot><dream_body>' +
    '<paragraph><original>初稿</original><analysis>分析</analysis><revised><![CDATA[**定稿**。]]></revised></paragraph>' +
    '<paragraph><revised>第二段。</revised></paragraph></dream_body>' +
    '<dream_after_format>格式\n\n更多格式</dream_after_format></dream_plot><dream_option>选项</dream_option>';
  assert.equal(text(paragraphs(source)), '定稿。\n\n第二段。');
  assert.equal(text(paragraphs('<revised><![CDATA[还没写完', {}, true)), '还没写完');
  const guidance = '<user_record>指令\n\n下一段</user_record><content>正文</content>' +
    '<outline_record>大纲\n\n后续</outline_record><options>选项</options><UpdateVariable>秘密</UpdateVariable>';
  assert.equal(text(paragraphs(guidance)), '正文');
});

test('retain prose in text and partial HTML fences without treating source code as prose', () => {
  assert.equal(text(paragraphs('~~~text\n一段故事。\n~~~')), '一段故事。');
  assert.equal(text(paragraphs('~~~md\n**灯亮了。**\n~~~')), '灯亮了。');
  assert.equal(text(paragraphs('~~~html\n<div>窗外。</div><button>选择</button><script>private()</script>')), '窗外。');
  assert.equal(text(paragraphs('~~~js\nprivate()\n~~~')), '');
  assert.equal(text(paragraphs('<response><story>开头。</story><scene>第二段。')), '开头。\n\n第二段。');
  assert.equal(text(paragraphs('<html><body><content>正文。</content><analysis>草稿</analysis></body></html>')), '正文。');
});

test('never promote hidden or scripted contents to readable paragraphs', () => {
  const marker = '<-begin-response->秘密<-end-response->';
  for (const tag of ['script', 'think', 'analysis_content', 'user_text', 'status_text', 'textarea', 'think_text']) {
    assert.equal(text(paragraphs('<' + tag + '>' + marker + '\n\n内文</' + tag + '>正文')), '正文');
  }
  assert.equal(text(paragraphs('<script/>秘密</script>正文')), '正文');
  assert.equal(text(paragraphs('<!--' + marker + '-->正文')), '正文');
  assert.equal(text(paragraphs('秘密</think>秘密</draft>正文')), '正文');
  assert.equal(text(paragraphs('<html><body hidden><p>秘密</p></body></html>')), '');
  assert.equal(text(paragraphs('<html><body><button>按钮</button><script>private()</script></body></html>')), '');
  assert.equal(text(paragraphs('<style>.private{display:none}</style>\n\n<now_plot class="private">甲\n\n乙</now_plot>\n\n正文')), '正文');
});
