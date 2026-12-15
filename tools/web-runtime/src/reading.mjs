import { parse, parseFragment } from 'parse5';
import parseCss from 'postcss/lib/parse';
import { segmentMarkdown } from './markdown.mjs';

const narrative = new Set(['story', 'plot', 'now_plot', 'maintext', 'narrative']);
const blocks = new Set([...narrative, ...'p div section article main aside blockquote h1 h2 h3 h4 h5 h6 ul ol li dl dt dd table tr header footer figure figcaption details summary'.split(' ')]);
const inline = new Set('a b strong i em u s del span small mark code abbr time label q td th sup sub'.split(' '));
const interaction = '〔互动内容〕';
const attr = (node, name) => node.attrs?.find(a => a.name === name)?.value;
const hasChildren = (node, predicate) => predicate(node) || node.childNodes?.some(child => hasChildren(child, predicate));

// Only text runs cross into the reader. Pages are parsed as data, including when they contain scripts.
// Ignore typography and common layout declarations that don't hide text.
function readableStyle(css) {
  return !css.trim() || css.split(';').every(decl => !decl.trim() ||
    /^\s*display\s*:\s*(?:block|inline|inline-block|flex|inline-flex|grid)\s*$/i.test(decl) ||
    /^\s*(?:color|background-color|font-family|font-size|font-weight|font-style|line-height|text-align|white-space|letter-spacing|padding(?:-\w+)?|border(?:-\w+)*|margin(?:-\w+)?|gap|align-items|justify-content|flex-direction)\s*:\s*[^:{}@()]+$/i.test(decl) &&
      !/transparent|font-size\s*:\s*0(?:[a-z%]*\s*(?:!important)?\s*$)/i.test(decl));
}

// DISPLAY rules can add a styled panel only to recent turns. For uncertain CSS,
// exclude the entire subtree at the selector's first tag/class/id, preserving its
// siblings. Don't guess at global rules, sibling selectors or external CSS.
function scopedStyles(tree) {
  const blocked = new Set();
  function local(rule) {
    if (rule.type === 'comment') return true;
    if (rule.type === 'atrule') {
      // An animation declaration already excludes the animated subtree.
      if (/^(?:-webkit-)?keyframes$/i.test(rule.name)) return true;
      return /^(?:media|supports)$/i.test(rule.name) && rule.nodes?.every(local);
    }
    if (rule.type !== 'rule' || rule.nodes.some(n => n.type !== 'decl' && n.type !== 'comment')) return false;
    if (rule.nodes.every(n => n.type === 'comment' || readableStyle(n.prop + ':' + n.value))) return true;
    for (const selector of rule.selectors) {
      const anchor = /^[.#]?[\w-]+(?=$|[.#:\s>\[])/.exec(selector)?.[0];
      if (!anchor || /[+~\\]/.test(selector) || /^(html|body)$/i.test(anchor)) return false;
      blocked.add(anchor.toLowerCase());
    }
    return true;
  }
  const global = hasChildren(tree, node => {
    if (node.tagName !== 'style') return false;
    const css = node.childNodes.map(n => n.value ?? '').join('');
    try { return !parseCss(css, { map: false }).nodes.every(local); }
    catch { return true; }
  });
  return global ? null : blocked;
}

function blockedByStyle(node, scoped) {
  if (!readableStyle(attr(node, 'style') ?? '')) return true;
  if (!scoped) return true;
  if (!scoped.size) return false;
  const id = attr(node, 'id');
  return scoped.has(node.tagName) || (id && scoped.has('#' + id.toLowerCase())) ||
    attr(node, 'class')?.toLowerCase().split(/\s+/).some(name => scoped.has('.' + name));
}

const hiddenTags = new Set(['think', 'thinking', 'reasoning', 'analysis', 'draft', 'review', 'dice_calculation',
  'action', 'script', 'template', 'updatevariable']);
function hidden(node) {
  return hiddenTags.has(node.tagName) ||
    attr(node, 'hidden') !== undefined || attr(node, 'aria-hidden')?.toLowerCase() === 'true' ||
    /(?:display\s*:\s*none|visibility\s*:\s*(?:hidden|collapse)|opacity\s*:\s*0(?:[;\s!]|$))/i.test(attr(node, 'style') ?? '');
}

// Markdown may split an inline hidden element across paragraphs, losing its closing tag.
// Remove those exact source ranges before formatting, leaving the surrounding Markdown intact.
function withoutHiddenSource(source) {
  if (!source.includes('<')) return source;
  const tree = parseFragment(source, { sourceCodeLocationInfo: true });
  const ranges = [];
  let scoped;
  function visit(n) {
    const loc = n.sourceCodeLocation;
    if (loc && hidden(n)) ranges.push([loc.startOffset, loc.endOffset]);
    else {
      if (loc && (inline.has(n.tagName) || narrative.has(n.tagName)) && loc.startLine !== loc.endLine) {
        if (scoped === undefined) scoped = scopedStyles(tree);
        if (blockedByStyle(n, scoped)) {
          ranges.push([loc.startOffset, loc.endOffset, interaction]);
          return;
        }
      }
      n.childNodes?.forEach(visit);
    }
  }
  visit(tree);
  let end = 0, text = '';
  for (const [from, to, replacement = ''] of ranges.sort((a, b) => a[0] - b[0])) {
    if (from >= end) text += source.slice(end, from) + replacement;
    end = Math.max(end, to);
  }
  return text + source.slice(end);
}

// Some recent-turn templates inject the story into a reader page with an external
// stylesheet. Only recover text blocks shared with a marked narrative in
// the message. Never append the original message or the page's UI as a fallback.
function pageStory(body, scoped, content) {
  const source = parseFragment(withoutHiddenSource(content));
  const candidates = new Map(), result = [];
  function collect(root, styles, page, accept) {
    let buffer = '';
    function flush() {
      const text = buffer.trim();
      // The Markdown fence parser expands tabs and strips whitespace on blank lines.
      if (text && text !== interaction) accept(text.replace(/[ \t]+/g, ' ').replace(/ ?\n ?/g, '\n'), text);
      buffer = '';
    }
    function visit(node, inStory) {
      if (node.nodeName === '#text') {
        if (inStory) buffer += node.value;
        return;
      }
      const tag = node.tagName;
      if (hidden(node) || blockedByStyle(node, styles)) return;
      if (tag === 'br') { buffer += '\n'; return; }
      const block = narrative.has(tag) || ['body', 'main', 'article', 'section', 'div', 'p', 'blockquote'].includes(tag);
      if (tag && !block && !['span', 'b', 'strong', 'em', 'i'].includes(tag)) return;
      if (block) flush();
      const marker = !inStory ? '' : tag === 'b' || tag === 'strong' ? '**' : tag === 'em' || tag === 'i' ? '*' : '';
      buffer += marker;
      for (const child of node.childNodes ?? []) visit(child, inStory || narrative.has(tag));
      buffer += marker;
      if (block) flush();
    }
    visit(root, page);
    flush();
  }
  collect(source, scopedStyles(source), false, key => candidates.set(key, (candidates.get(key) ?? 0) + 1));
  collect(body, scoped, true, (key, text) => {
    if (candidates.get(key)) {
      candidates.set(key, candidates.get(key) - 1);
      for (const paragraph of paragraphs(text)) result.push(paragraph);
    }
  });
  return result;
}

export function paragraphs(display, changes = {}, incomplete = false, content = '') {
  const result = [];
  const controls = new Set();
  let recoveredStory = false;
  let scoped;
  let runs = [];
  function write(text, bold = false, italic = false) {
    const last = runs.at(-1);
    if (!text) return;
    if (last && last.bold === bold && last.italic === italic) last.text += text;
    else runs.push({ text, bold, italic });
  }
  function end() {
    if (runs.some(run => run.text.trim())) {
      runs[0].text = runs[0].text.trimStart();
      runs.at(-1).text = runs.at(-1).text.trimEnd();
      result.push(runs.filter(run => run.text));
    }
    runs = [];
  }
  function placeholder(label) {
    end();
    write(label);
    end();
    if (label === interaction) controls.add(result.at(-1));
  }
  function walk(node, replacements, bold = false, italic = false) {
    if (node.nodeName === '#text') {
      const text = Object.hasOwn(replacements, node.value) ? replacements[node.value] : node.value;
      const collapsed = text.replace(/[ \t\r\n]+/g, ' ');
      write(!runs.length || runs.at(-1).text.endsWith('\n') ? collapsed.trimStart() : collapsed, bold, italic);
      return;
    }
    const tag = node.tagName;
    if (hidden(node)) return;
    if (blockedByStyle(node, scoped)) { placeholder(interaction); return; }
    if (tag === 'br') { write('\n'); return; }
    if (['img', 'svg', 'canvas', 'iframe', 'audio', 'video', 'form', 'input', 'button', 'select', 'textarea', 'pre'].includes(tag)) {
      placeholder(tag === 'img' ? '〔图片〕' : interaction); return;
    }
    if (tag === 'details' && attr(node, 'open') === undefined) {
      const summary = node.childNodes.find(child => child.tagName === 'summary');
      if (summary) walk(summary, replacements, bold, italic);
      return;
    }
    if (tag === 'summary' && node.parentNode?.tagName !== 'details') return;
    if (tag && !blocks.has(tag) && !inline.has(tag) && !['body', 'tbody', 'thead', 'tfoot'].includes(tag)) return;
    if (blocks.has(tag)) end();
    if (tag === 'li') write('• ');
    for (const child of node.childNodes ?? []) walk(child, replacements,
      bold || tag === 'strong' || tag === 'b' || /^h[1-6]$/.test(tag), italic || tag === 'em' || tag === 'i');
    if (tag === 'td' || tag === 'th') write(' ');
    if (blocks.has(tag)) end();
  }
  for (const part of segmentMarkdown(withoutHiddenSource(display), incomplete)) {
    if (part.kind === 'pending') { placeholder(interaction); continue; }
    const page = part.kind === 'page';
    const tree = page ? parse(part.text) : parseFragment(part.text);
    const html = page && tree.childNodes.find(n => n.tagName === 'html');
    const body = page ? html?.childNodes.find(n => n.tagName === 'body') : tree;
    const before = result.length;
    const external = hasChildren(tree, n => n.tagName === 'link' && attr(n, 'rel')?.toLowerCase().includes('stylesheet'));
    scoped = scopedStyles(tree);
    if (body && scoped && !(html && (hidden(html) || blockedByStyle(html, scoped)))) {
      if (!external) walk(body, page ? {} : changes);
      else if (page && content && !incomplete) {
        const story = pageStory(body, scoped, content);
        if (story.length) recoveredStory = true;
        for (const paragraph of story) result.push(paragraph);
      }
    }
    end();
    if (!scoped || ((external || page) && before === result.length)) placeholder(interaction);
  }
  // Don't surround a recovered story with markers for its settings and action panels.
  return recoveredStory ? result.filter(paragraph => !controls.has(paragraph)) : result;
}
