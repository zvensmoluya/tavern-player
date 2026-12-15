import { parse, parseFragment } from 'parse5';
import parseCss from 'postcss/lib/parse';
import { segmentMarkdown } from './markdown.mjs';

const narrative = /(?:^|[_-])(?:story|plot|body|content|maintext|main_text|narrative|narration|prose|paragraph|revised|chapter|text|response|reply|scene)$/i;
const blocks = new Set('p div section article main aside blockquote h1 h2 h3 h4 h5 h6 ul ol li dl dt dd table tr header footer figure figcaption details summary'.split(' '));
const inline = new Set('a b strong i em u s del span small mark code abbr time label q td th sup sub'.split(' '));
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

// The saved message itself may contain HTML panels. For uncertain CSS,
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

const privateSection = /(?:^|[_-])(?:think|thinking|reasoning|analysis|draft|original|review|action|actions|options?|summary|record|discuss|state|status|memory|notes?|metadata|instructions?|update|json_?patch|updatevariable|dice_calculation|user_input|user_text)(?:$|[_-])/i;
function hidden(node) {
  const tag = node.tagName;
  return (privateSection.test(tag) && !(tag === 'summary' && node.parentNode?.tagName === 'details')) ||
    ['script', 'template', 'textarea', 'noscript', 'iframe', 'object', 'form', 'select', 'button'].includes(tag) ||
    attr(node, 'hidden') !== undefined || attr(node, 'aria-hidden')?.toLowerCase() === 'true' ||
    /(?:display\s*:\s*none|visibility\s*:\s*(?:hidden|collapse)|opacity\s*:\s*0(?:[;\s!]|$))/i.test(attr(node, 'style') ?? '');
}

// Remove private ranges before Markdown can split a tag across paragraphs.
// Unwrap prose by its source offsets, including a final section cut off mid-reply.
function readingSource(source) {
  if (!source.includes('<')) return source;
  source = source.replace(/<\/?(?:正文|故事正文)>/g, '\n\n');
  // Unpaired conversation macros are not HTML containers.
  const lower = source.toLowerCase();
  source = source.replace(/<(user|char|bot)>/gi, (match, name) =>
    lower.includes('</' + name.toLowerCase() + '>') ? match : '{{' + name.toLowerCase() + '}}');
  const tree = parseFragment(source, { sourceCodeLocationInfo: true });
  const ranges = [];
  let scoped;
  function visit(n) {
    const loc = n.sourceCodeLocation;
    const tag = n.tagName;
    if (loc && n.nodeName === '#comment') {
      const raw = source.slice(loc.startOffset, loc.endOffset);
      if (raw.startsWith('<![CDATA[') && narrative.test(n.parentNode?.tagName)) {
        const text = raw.slice(9).replace(/\]\]>$/, '').replace(/&/g, '&amp;').replace(/</g, '&lt;');
        ranges.push([loc.startOffset, loc.endOffset, text]);
      } else ranges.push([loc.startOffset, loc.endOffset]);
      return;
    }
    if (loc?.startTag) {
      const { startTag, endTag } = loc;
      const prose = narrative.test(tag);
      const unknown = !prose && !blocks.has(tag) && !inline.has(tag) &&
        !['style', 'link', 'br', 'hr', 'img', 'pre', 'tbody', 'thead', 'tfoot', 'col', 'colgroup', 'input'].includes(tag);
      const selfClosing = source.slice(startTag.startOffset, startTag.endOffset).endsWith('/>');
      if (hidden(n) || unknown) {
        if (selfClosing && unknown && !endTag && !hidden(n)) {
          ranges.push([loc.startOffset, startTag.endOffset]);
        } else {
          ranges.push([loc.startOffset, loc.endOffset]);
          return;
        }
      } else if (prose || (inline.has(tag) && loc.startLine !== loc.endLine)) {
        if (scoped === undefined) scoped = scopedStyles(tree);
        if (blockedByStyle(n, scoped)) {
          ranges.push([loc.startOffset, loc.endOffset]);
          return;
        }
        if (prose) {
          ranges.push([startTag.startOffset, startTag.endOffset, '\n\n']);
          if (endTag) ranges.push([endTag.startOffset, endTag.endOffset, '\n\n']);
        }
      }
    }
    n.childNodes?.forEach(visit);
  }
  visit(tree);
  let end = 0, text = '';
  for (const [from, to, replacement = ''] of ranges.sort((a, b) => a[0] - b[0])) {
    if (from >= end) text += source.slice(end, from) + replacement;
    end = Math.max(end, to);
  }
  text += source.slice(end);
  // A truncated reasoning prefix can have only its closing marker left.
  end = 0;
  for (const match of text.matchAll(/<\/(?:think(?:ing)?|reasoning|analysis|draft)\s*>/gi)) {
    end = match.index + match[0].length;
  }
  if (end > 0) text = text.slice(end);
  const start = text.indexOf('<-begin-response->');
  if (start >= 0) text = text.slice(start + '<-begin-response->'.length).split('<-end-response->')[0];
  return text.replace(/<\/?[a-z][\w-]*$/i, '');
}

// Input is the selected stored message, never HTML generated by an active display preset.
export function paragraphs(content, changes = {}, incomplete = false) {
  return readParagraphs(content, changes, incomplete, true);
}

function readParagraphs(content, changes, incomplete, allowFences) {
  const result = [];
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
  function walk(node, replacements, bold = false, italic = false) {
    if (node.nodeName === '#text') {
      const text = Object.hasOwn(replacements, node.value) ? replacements[node.value] : node.value;
      const collapsed = text.replace(/[ \t\r\n]+/g, ' ');
      write(!runs.length || runs.at(-1).text.endsWith('\n') ? collapsed.trimStart() : collapsed, bold, italic);
      return;
    }
    const tag = node.tagName;
    if (hidden(node)) return;
    if (blockedByStyle(node, scoped)) return;
    if (tag === 'br') { write('\n'); return; }
    if (tag === 'pre') {
      // A fenced fragment may be prose even when it has no HTML document or body.
      // Reparse only expressly labelled reading formats, once. Never print code as a fallback.
      const code = node.childNodes[0];
      if (allowFences && node.childNodes.length === 1 && code?.tagName === 'code' &&
          /\blanguage-(?:html|text|plaintext|md|markdown)(?:\s|$)/i.test(attr(code, 'class') ?? '') &&
          !hidden(code) && !blockedByStyle(code, scoped) && code.childNodes.every(n => n.nodeName === '#text')) {
        end();
        const text = code.childNodes.map(n => n.value).join('');
        for (const paragraph of readParagraphs(text, replacements, incomplete, false)) result.push(paragraph);
      }
      return;
    }
    if (['img', 'svg', 'canvas', 'iframe', 'audio', 'video', 'form', 'input', 'button', 'select', 'textarea'].includes(tag)) {
      if (tag === 'img') { end(); write('〔图片〕'); end(); }
      return;
    }
    if (tag === 'details' && attr(node, 'open') === undefined) {
      const summary = node.childNodes.find(child => child.tagName === 'summary');
      if (summary) walk(summary, replacements, bold, italic);
      return;
    }
    if (tag === 'summary' && node.parentNode?.tagName !== 'details') return;
    const block = blocks.has(tag) || narrative.test(tag);
    if (tag && !block && !inline.has(tag) && !['tbody', 'thead', 'tfoot'].includes(tag)) return;
    if (block) end();
    if (tag === 'li') write('• ');
    for (const child of node.childNodes ?? []) walk(child, replacements,
      bold || tag === 'strong' || tag === 'b' || /^h[1-6]$/.test(tag), italic || tag === 'em' || tag === 'i');
    if (tag === 'td' || tag === 'th') write(' ');
    if (block) end();
  }
  const parts = /^\s*(?:<!doctype\s+html\b|<html\b|<body\b)/i.test(content)
    ? [{ kind: 'page', text: content }]
    : segmentMarkdown(readingSource(content), incomplete);
  for (const part of parts) {
    if (part.kind === 'pending') continue;
    const page = part.kind === 'page';
    const tree = page ? parse(part.text) : parseFragment(part.text);
    const html = page && tree.childNodes.find(n => n.tagName === 'html');
    const body = page ? html?.childNodes.find(n => n.tagName === 'body') : tree;
    const external = hasChildren(tree, n => n.tagName === 'link' && attr(n, 'rel')?.toLowerCase().includes('stylesheet'));
    scoped = scopedStyles(tree);
    if (!body || external || !scoped || (html && (hidden(html) || blockedByStyle(html, scoped)))) continue;
    walk(body, page ? {} : changes);
    end();
  }
  return result;
}
