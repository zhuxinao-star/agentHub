/* AgentHub 编辑器内核（CodeMirror 6）离线打包入口。
   只导出这一层真正要用的：建状态、建视图、认语言、两个类，外加一键折方法/展开全部、两个显示开关、
   用法/实现徽标与「这一页声明了哪些方法/类型」。
   着色语言按文件扩展名选；超过 1.5MB 的文件一律不着色（大文件先保编辑跟手）。
   构建见同目录 build.bat：esbuild 打成 IIFE 全局 AHCM，产物是 web/vendor/cm6/cm6.js。 */
import { EditorState, Compartment, StateField, StateEffect } from '@codemirror/state';
import {
  EditorView, WidgetType, Decoration, keymap, lineNumbers, highlightActiveLine, highlightActiveLineGutter,
  highlightSpecialChars, drawSelection, dropCursor, rectangularSelection, crosshairCursor,
  highlightWhitespace,
} from '@codemirror/view';
import { defaultKeymap, history, historyKeymap, indentWithTab } from '@codemirror/commands';
import { closeBrackets, closeBracketsKeymap } from '@codemirror/autocomplete';
import { highlightSelectionMatches } from '@codemirror/search';
import {
  bracketMatching, indentUnit, syntaxHighlighting, HighlightStyle,
  codeFolding, foldGutter, foldCode, unfoldCode, unfoldAll,
  syntaxTree, ensureSyntaxTree, foldState, foldEffect, foldNodeProp,
} from '@codemirror/language';
import { tags } from '@lezer/highlight';
import { java } from '@codemirror/lang-java';
import { xml } from '@codemirror/lang-xml';
import { javascript } from '@codemirror/lang-javascript';
import { json } from '@codemirror/lang-json';
import { html } from '@codemirror/lang-html';
import { css } from '@codemirror/lang-css';
import { sql } from '@codemirror/lang-sql';
import { python } from '@codemirror/lang-python';
import { markdown } from '@codemirror/lang-markdown';

const VERSION = '6.0.2';
const BIG = 1500000;

/* 语法色：全部走 style.css 的 --ed-syn-* 变量，深浅两套主题各自定值，
   切换主题立刻生效（不再写死成深色皮肤）。改色值只需改 style.css。 */
const editorHighlight = HighlightStyle.define([
  { tag: tags.keyword, color: 'var(--ed-syn-keyword)' },
  { tag: [tags.atom, tags.bool, tags.number], color: 'var(--ed-syn-atom)' },
  { tag: [tags.string, tags.special(tags.string)], color: 'var(--ed-syn-string)' },
  { tag: [tags.comment, tags.lineComment, tags.blockComment, tags.docComment], color: 'var(--ed-syn-comment)', fontStyle: 'italic' },
  { tag: [tags.typeName, tags.className, tags.namespace], color: 'var(--ed-syn-type)' },
  { tag: [tags.function(tags.variableName), tags.definition(tags.variableName), tags.function(tags.propertyName)], color: 'var(--ed-syn-func)' },
  { tag: [tags.propertyName, tags.attributeName], color: 'var(--ed-syn-prop)' },
  { tag: [tags.tagName, tags.angleBracket], color: 'var(--ed-syn-tag)' },
  { tag: tags.operator, color: 'var(--ed-syn-op)' },
  { tag: tags.meta, color: 'var(--ed-syn-meta)' },
  { tag: tags.invalid, color: 'var(--ed-syn-invalid)' },
]);

const theme = EditorView.theme({
  '&': { color: 'var(--fg)', backgroundColor: 'var(--input)', height: '100%' },
  '.cm-scroller': {
    fontFamily: 'var(--mono)', fontSize: '12px', lineHeight: '1.55',
    overflow: 'auto', backgroundColor: 'var(--input)',
  },
  '.cm-content': { padding: '10px 0', caretColor: 'var(--ed-caret)' },
  '.cm-line': { padding: '0 12px' },
  '.cm-gutters': {
    backgroundColor: 'var(--chip)', color: 'var(--muted)', border: '0',
    borderRight: '1px solid var(--line)', minWidth: '46px',
  },
  '.cm-lineNumbers .cm-gutterElement': { padding: '0 8px 0 10px', minWidth: '46px' },
  '.cm-foldGutter .cm-gutterElement': { padding: '0 4px 0 2px', color: 'var(--muted)', cursor: 'pointer' },
  '.cm-foldGutter .cm-gutterElement:hover': { color: 'var(--fg)' },
  '.cm-foldPlaceholder': {
    backgroundColor: 'var(--chip)', color: 'var(--fg2)', border: '1px solid var(--line)',
    borderRadius: '3px', margin: '0 2px', padding: '0 4px', cursor: 'pointer',
  },
  '.cm-activeLine': { backgroundColor: 'var(--ed-active-line)' },
  '.cm-activeLineGutter': { backgroundColor: 'var(--hover)', color: 'var(--fg2)' },
  // 正文选中（也就是文内查找停在的那一处）：底色与字色走 --ed-sel-*，深浅主题各自定值。
  // 选择器写到 focused → scroller → selectionLayer 这一整条，压过 CodeMirror 自带 baseTheme。
  '&.cm-focused > .cm-scroller > .cm-selectionLayer .cm-selectionBackground, .cm-selectionBackground': { backgroundColor: 'var(--ed-sel-bg)' },
  '.cm-content ::selection': { backgroundColor: 'var(--ed-sel-bg)', color: 'var(--ed-sel-fg)' },
  '.cm-cursor, .cm-dropCursor': { borderLeftColor: 'var(--ed-caret)' },
  '.cm-matchingBracket, .cm-nonmatchingBracket': {
    backgroundColor: 'var(--ed-bracket-bg)', outline: '1px solid var(--ed-bracket-line)',
  },
  // 选中一个词后，全文同名处的底色（「记号笔」）：浅黄底 + 深字，底色里的语法 span 统一继承深字。
  // 颜色走 --ed-match-*，浅色主题下改用更深一点的黄与描边，保证白底上看得清。
  '.cm-selectionMatch': {
    backgroundColor: 'var(--ed-match-bg)',
    color: 'var(--ed-match-fg)',
    boxShadow: 'inset 0 0 0 1px var(--ed-match-ring)',
    borderRadius: '2px',
  },
  // 底下的语法着色 span 自带 color，不压下去就会又变回浅黄字压浅黄底
  '.cm-selectionMatch *': { color: 'inherit' },
  // 声明行尾的「用法/实现」徽标：不占行高、不换行，点一下开明细。
  '.cm-lens': {
    display: 'inline-block', marginLeft: '10px', padding: '0 6px', borderRadius: '8px',
    fontSize: '10px', lineHeight: '15px', color: 'var(--fg2)', backgroundColor: 'var(--chip)',
    border: '1px solid var(--line)', cursor: 'pointer', userSelect: 'none', whiteSpace: 'nowrap',
    verticalAlign: 'middle', fontFamily: 'var(--sans)',
  },
  '.cm-lens:hover': { color: 'var(--fg)', borderColor: 'var(--acc)' },
  '.cm-lens.lensWait': { color: 'var(--muted)', fontStyle: 'italic' },
  '.cm-lens.lensZero': { color: 'var(--muted)' },
  '.cm-panels': { backgroundColor: 'var(--card2)', color: 'var(--fg)' },
});

/* 语言按扩展名认；认不出就是纯文本。lang 这个名字同时给界面念（「着色 Java」/「纯文本」）。 */
function langOf(path, len) {
  if (len > BIG) return { name: '关（大文件 >1.5 MB）', ext: [] };
  const base = String(path || '').replace(/\\/g, '/').split('/').pop().toLowerCase();
  const ext = (base.match(/\.([a-z0-9]+)$/) || [])[1] || '';
  if (ext === 'java') return { name: 'Java', ext: java() };
  if (ext === 'xml' || ext === 'xsd' || ext === 'wsdl' || ext === 'xsl' || ext === 'xslt'
    || ext === 'tld' || ext === 'pom' || ext === 'mybatis') return { name: 'XML', ext: xml() };
  if (ext === 'js' || ext === 'jsx' || ext === 'mjs' || ext === 'cjs'
    || ext === 'ts' || ext === 'tsx') return { name: 'JavaScript/TypeScript', ext: javascript({ jsx: true, typescript: ext === 'ts' || ext === 'tsx' }) };
  if (ext === 'json') return { name: 'JSON', ext: json() };
  if (ext === 'html' || ext === 'htm' || ext === 'jsp' || ext === 'vue') return { name: 'HTML', ext: html() };
  if (ext === 'css' || ext === 'scss' || ext === 'less') return { name: 'CSS', ext: css() };
  if (ext === 'sql') return { name: 'SQL', ext: sql() };
  if (ext === 'py') return { name: 'Python', ext: python() };
  if (ext === 'md' || ext === 'markdown' || ext === 'mdx') return { name: 'Markdown', ext: markdown() };
  return { name: '纯文本', ext: [] };
}

/* 回调挂在这里：一个页面只有一个视图，切页是换 State，不换视图，所以一份就够。 */
const hooks = { onDoc: null, onCursor: null, onState: null, onLens: null };

function updateListener() {
  return EditorView.updateListener.of((u) => {
    // 每一次事务都会生出一份新 State：折一块、换个显示开关都是事务，但都不算 docChanged。
    // 界面那份必须跟着换成最新的，否则切标签再切回来会拿旧 State 把刚折好的方法与开关整个顶掉。
    if (u.transactions.length && hooks.onState) hooks.onState(u.state);
    if (u.docChanged && hooks.onDoc) hooks.onDoc(u.state);
    if ((u.docChanged || u.selectionSet) && hooks.onCursor) hooks.onCursor(u.state);
  });
}

/* 默认占位符只挂 onclick；在 CM 正文里 mousedown 会先改选区，浏览器可能根本不合成 click。
   这里按下就展开（并挡住事件，别让光标落进折叠区间），click 照旧留着兜底。 */
function placeholderDOM(view, onclick) {
  const el = document.createElement('span');
  el.className = 'cm-foldPlaceholder';
  el.textContent = '…';
  el.setAttribute('aria-label', view.state.phrase('folded code'));
  el.setAttribute('contenteditable', 'false');
  el.title = view.state.phrase('unfold');
  el.onclick = onclick;
  el.onmousedown = (e) => { e.preventDefault(); e.stopPropagation(); onclick(e); };
  return el;
}

/* 「折叠所有方法」刻意不用内核的 foldAll：foldAll 是连类体一起收的，一份 Java 折完只剩几行，
   用户要的「类摊开、方法收成一行行」（＝IDEA 的 Collapse Methods）反而看不见了。
   这里按语法树认「方法/函数声明」这一层，只折它自己的函数体；类头、字段、方法签名一律留在原位。
   节点名是从各语言包的 foldNodeProp 与语法文件里查出来的（java/js 都叫 MethodDeclaration，
   python 叫 FunctionDefinition），范围则直接问该节点自己的折叠定义，所以一键折出来的样子
   和点行号旁 ⌄ 单折一个方法完全一致，不会出现两套口径。 */
const METHOD_DECL = new Set([
  'MethodDeclaration', 'ConstructorDeclaration',            // java、javascript 的类方法
  'FunctionDeclaration', 'FunctionExpression', 'ArrowFunction',
  'FunctionDefinition', 'MethodDefinition',                 // python
]);
const MAX_FOLD = 3000;   // 一次事务里最多下发这么多折叠：超大文件先收得住，不把主线程压成一僵

/** 这个节点自己有没有「可折范围」——问它语法类型上挂的 fold 定义，和内核单点折叠同一份来源。 */
function foldOf(state, node) {
  const fn = node.type.prop(foldNodeProp);
  if (!fn) return null;
  const r = fn(node, state);
  return r && r.to > r.from ? r : null;
}

/** 拿一份覆盖到篇尾的语法树：限时补一段解析，并把补出来的那截顶进状态。
    语法树只跟着事务刷新，ensureSyntaxTree 补出来的那半篇不顶一个空事务就留在原处，
    同一份文件点两次会数出不一样的折叠点数（实测这份 2590 行的 Java：98 → 117）。 */
function fullTree(view) {
  const state = view.state;
  const before = syntaxTree(state);
  const got = ensureSyntaxTree(state, state.doc.length, 4000) || before;
  if (got.length > before.length) view.dispatch({});   // 空事务：不动正文、不进撤销栈
  const now = syntaxTree(view.state);
  return now.length >= got.length ? now : got;
}

/** 找出这一份文件里所有「方法级」可折范围：函数体（Java/JS/TS/Python）或 XML/HTML 根元素下的第一层元素。 */
function methodFolds(view) {
  const state = view.state;
  // 语法树还没解析完就动手会漏掉后半篇：先给一次限时补解析，补不上就只用已解析的那一段，并如实报出来。
  const tree = fullTree(view);
  const parsed = tree.length >= state.doc.length;
  const found = [];
  tree.iterate({ enter(cur) {
    // 只看节点名（游标上就有），认出来了才物化 SyntaxNode：一份 2590 行的 Java 有几万个节点，
    // 每个都建对象的话「一键」就不跟手了。
    if (cur.name === 'Element') {
      // XML/HTML 里没有「方法」，但根元素下的第一层元素是同一档：MyBatis 的一条条 <select>/<insert>
      const node = cur.node, p = node.parent, gp = p && p.parent;
      if (p && p.name === 'Element' && gp && gp.name === 'Document') {
        const r = foldOf(state, node);
        if (r) found.push(r);
      }
      return;
    }
    if (!METHOD_DECL.has(cur.name)) return;
    const node = cur.node;
    // 函数体通常是最后一个子节点；从后往前找，最多看四个（末尾可能挂注释）
    for (let ch = node.lastChild, hops = 0; ch && hops < 4; ch = ch.prevSibling, hops++) {
      const r = foldOf(state, ch);
      if (r) { found.push(r); break; }
    }
  } });
  // 同一个范围可能被两份声明各认一次；嵌套的（方法体里的 lambda）只留外面那层，展一个方法不该里面还套一层
  found.sort((a, b) => a.from - b.from || b.to - a.to);
  const kept = [];
  let cover = null;
  for (const r of found) {
    if (r.to <= r.from) continue;
    if (cover && r.from < cover.to) continue;
    kept.push(r);
    cover = r;
    if (kept.length >= MAX_FOLD) break;
  }
  return { ranges: kept, parsed };
}

/** 当前真正生效的折叠区间数：从状态里数，不看 DOM——视口里可能一个占位符都没画出来。 */
function foldedCount(view) {
  const set = view.state.field(foldState, false);
  return set ? set.size : 0;
}

/** 一键折方法：返回折了几个（0 个就说清「这份文件没认出方法级折叠点」，不干沉默的事）。 */
function foldMethods(view) {
  const { ranges, parsed } = methodFolds(view);
  if (!ranges.length) return { folded: 0, parsed };
  view.dispatch({ effects: ranges.map(r => foldEffect.of(r)) });
  return { folded: ranges.length, parsed };
}

/* ---------- 用法/实现徽标（第四十六批） ----------
   界面按「光标所在文件」一次取回整篇声明的统计（/api/fs/lens），这里只负责把
   「哪一行、写什么」画在那一行的行尾：不插空行、不改行高，横向滚出视野就跟着那一行走。
   徽标本身吃自己的鼠标事件（mousedown 不让正文挪光标），点击只回调界面，不碰正文。 */
const lensEffect = StateEffect.define();

class LensWidget extends WidgetType {
  constructor(item) { super(); this.item = item; }
  eq(other) {
    return other.item && other.item.key === this.item.key && other.item.text === this.item.text
      && other.item.cls === this.item.cls;
  }
  toDOM() {
    const el = document.createElement('span');
    el.className = 'cm-lens' + (this.item.cls ? ' ' + this.item.cls : '');
    el.textContent = this.item.text;
    el.title = this.item.title || this.item.text;
    el.setAttribute('role', 'button');
    el.setAttribute('contenteditable', 'false');
    el.tabIndex = 0;
    el.setAttribute('aria-label', this.item.title || this.item.text);
    el.dataset.lens = this.item.key;
    // 按下就挡住：否则正文会先把光标挪到行尾、或者选中一个词，点个徽标不该动正文
    el.addEventListener('mousedown', (e) => { e.preventDefault(); e.stopPropagation(); });
    const fire = (e) => {
      e.preventDefault();
      e.stopPropagation();
      if (hooks.onLens) hooks.onLens(this.item.key, e.clientX || 0, e.clientY || 0);
    };
    el.addEventListener('click', fire);
    el.addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') fire(e); });
    return el;
  }
  ignoreEvent() { return true; }
}

const lensField = StateField.define({
  create() { return Decoration.none; },
  update(set, tr) {
    // 正文改动时把位置跟着映射：改一个字不该让整排徽标错到上一行去；
    // 徽标的「该写什么」由界面在停顿后重新取一次（见 app.js 的 edLensSoon）。
    set = set.map(tr.changes);
    for (const e of tr.effects) {
      if (!e.is(lensEffect)) continue;
      const decs = [];
      for (const it of e.value || []) {
        const n = Math.max(1, Math.min(it.line | 0, tr.state.doc.lines));
        const line = tr.state.doc.line(n);
        decs.push(Decoration.widget({ widget: new LensWidget(it), side: 1 }).range(line.to));
      }
      set = Decoration.set(decs, true);
    }
    return set;
  },
  provide: (f) => EditorView.decorations.from(f),
});

/** 换掉当前视图这一页的全部徽标：items = [{line, key, text, title, cls}]，空数组＝全收。 */
function setLenses(view, items) {
  if (!view) return;
  view.dispatch({ effects: lensEffect.of(items || []) });
}

/* 这一页声明了哪些方法/类型：给界面拿去问「用法/实现」。只认语法树上有名字节点（Definition）的声明，
   不让界面自己拿正则猜——猜错的后果是拿一个不存在的名字去扫全仓。 */
const TYPE_DECL_NODES = {
  ClassDeclaration: 'class', InterfaceDeclaration: 'interface', EnumDeclaration: 'enum',
  RecordDeclaration: 'record', AnnotationTypeDeclaration: 'annotation', StructDeclaration: 'struct',
};

/* 往上找这个节点所属的类型名：方法要给后端「owner」才能对出「谁 implements 了这个接口」。
   只认声明了名字的最外层类型（内部类也认，取最近的一层），找不到就给空串。 */
function ownerOf(state, node) {
  for (let p = node.parent; p; p = p.parent) {
    if (!TYPE_DECL_NODES[p.name]) continue;
    const def = p.getChild('Definition');
    if (!def) continue;
    const name = state.doc.sliceString(def.from, def.to);
    if (/^[A-Za-z_$][A-Za-z0-9_$]*$/.test(name)) return name;
  }
  return '';
}

function decls(view) {
  if (!view) return [];
  const state = view.state;
  const tree = ensureSyntaxTree(state, state.doc.length, 800) || syntaxTree(state);
  const out = [];
  const seen = new Set();
  tree.iterate({ enter(cur) {
    const typeKind = TYPE_DECL_NODES[cur.name];
    const kind = typeKind || (METHOD_DECL.has(cur.name) ? 'method' : '');
    if (!kind) return;
    const node = cur.node;
    const def = node.getChild('Definition');
    if (!def) return;
    const name = state.doc.sliceString(def.from, def.to);
    if (!/^[A-Za-z_$][A-Za-z0-9_$]*$/.test(name)) return;
    const line = state.doc.lineAt(def.from).number;
    const owner = typeKind ? '' : ownerOf(state, node);
    const key = kind + ':' + name + ':' + line;
    if (seen.has(key)) return;
    seen.add(key);
    out.push({ name, line, kind, owner });
  } });
  return out;
}

/* 显示类开关各占一个 Compartment：换档只是替换这一格里挂的那条扩展，
   不重建 State——撤销历史、已折的方法、光标位置都不跟着没。
   两条取值都用固定数组（不是每次现建），这样「现在挂的是哪一档」能按引用比出来，
   已经对了就不下发多余事务。 */
const OPT_BOX = { wrap: new Compartment(), ws: new Compartment() };
const OPT_VAL = {
  wrap: [[], [EditorView.lineWrapping]],
  ws: [[], [highlightWhitespace()]],
};
const optVal = (name, on) => OPT_VAL[name][on ? 1 : 0];
const optIs = (state, name) => !!state && !!OPT_BOX[name] && OPT_BOX[name].get(state) === OPT_VAL[name][1];

/** 改当前视图这一页的显示开关：走事务，正文、撤销历史与已折的方法都原样保留。 */
function setOpt(view, name, on) {
  const box = OPT_BOX[name];
  if (!view || !box) return false;
  if (optIs(view.state, name) === !!on) return true;
  view.dispatch({ effects: box.reconfigure(optVal(name, !!on)) });
  return true;
}

/** 改一份还没挂上视图的 State（其他标签页各自存着一份）：开关是全局偏好，
    只改当前页的话，切到上一页就把刚选的档位顶回去了。档位没变就原样返回，不白生成新 State。 */
function stateWithOpt(state, name, on) {
  const box = OPT_BOX[name];
  if (!state || !box || optIs(state, name) === !!on) return state;
  return state.update({ effects: box.reconfigure(optVal(name, !!on)) }).state;
}

/* ---------- PL/SQL 顶层块折叠（「全部折叠」按钮） ----------
   第七十二批那枚按钮的语义：.sql/.prc/.pkb/.pkh/.pks/.pck/.fnc/.trg 文件里，
   把每个顶层 BEGIN…END、IF…END IF、LOOP…END LOOP、CASE…END、CREATE PROCEDURE/FUNCTION/TRIGGER
   各收成一行；嵌套块留给行号旁的折叠标记单个收。用行扫描而不是语法树：PL/SQL 没有对应语言包，
   字符串、-- 与 框注释、双引号标识符里的词一律跳过，不误认。 */
const DOC_PATH = StateField.define({
  create: () => '',
  update: v => v,
});
const PLSQL_EXT = /\.(sql|prc|pkb|pkh|pks|pck|fnc|trg)$/i;

/** 扫出顶层 PL/SQL 块在文档里的偏移区间（闭区间按行尾算，和 foldGutter 的折叠口径一致）。 */
function plsqlBlockRanges(state) {
  const doc = state.doc, lines = doc.lines;
  const ranges = [], stack = [], pending = new Map();
  let prev = '', inStr = false, inBlock = false;
  for (let ln = 1; ln <= lines; ln++) {
    const line = doc.line(ln), text = line.text;
    let ch = 0, lineCmt = false;
    while (ch < text.length) {
      const c = text[ch], nx = text[ch + 1] || '';
      if (inBlock) { if (c === '*' && nx === '/') { inBlock = false; ch += 2; } else ch++; continue; }
      if (lineCmt) break;
      if (inStr) { if (c === "'") { if (nx === "'") ch += 2; else { inStr = false; ch++; } } else ch++; continue; }
      if (c === '-' && nx === '-') { lineCmt = true; ch += 2; continue; }
      if (c === '/' && nx === '*') { inBlock = true; ch += 2; continue; }
      if (c === "'") { inStr = true; ch++; continue; }
      if (c === '"') { const j = text.indexOf('"', ch + 1); ch = j < 0 ? text.length : j + 1; continue; }
      if (!/[A-Za-z_]/.test(c)) { ch++; continue; }
      let j = ch + 1;
      while (j < text.length && /[A-Za-z0-9_$#]/.test(text[j])) j++;
      const w = text.slice(ch, j).toUpperCase();
      const depth = stack.length;
      if (w === 'BEGIN') {
        const p = pending.get(depth) || {};
        stack.push({ line: ln, ch, depth, decl: p.declare || null,
          create: (p.create && p.create.want) ? p.create : null });
        pending.delete(depth);
      } else if (w === 'IF' || w === 'LOOP' || w === 'CASE') {
        if (prev !== 'END') stack.push({ line: ln, ch, depth });
      } else if (w === 'END') {
        const f = stack.pop();
        if (f && f.depth === 0) {
          const s = f.decl || f.create || f;
          if (ln > s.line) ranges.push({ from: doc.line(s.line).from + s.ch, to: line.from + text.length });
        }
      } else if (w === 'DECLARE') {
        const p = pending.get(depth) || {};
        p.declare = { line: ln, ch };
        pending.set(depth, p);
      } else if (w === 'CREATE') {
        const p = pending.get(depth) || {};
        p.create = { line: ln, ch, want: false, seen: false };
        pending.set(depth, p);
      } else {
        const p = pending.get(depth);
        if (p && p.create && !p.create.seen && w !== 'OR' && w !== 'REPLACE') {
          p.create.seen = true;
          p.create.want = w === 'PROCEDURE' || w === 'FUNCTION' || w === 'TRIGGER';
        }
      }
      prev = w;
      ch = j;
    }
  }
  ranges.sort((a, b) => a.from - b.from || b.to - a.to);
  return ranges;
}

/** 全部折叠：只折顶层块，返回折了多少个（0＝这一页没认出可折块，调用方把原因写在状态行上）。 */
function foldAll(view) {
  if (!view) return 0;
  const path = view.state.field(DOC_PATH, false) || '';
  if (!PLSQL_EXT.test(path)) return 0;
  const ranges = plsqlBlockRanges(view.state);
  if (!ranges.length) return 0;
  const folded = view.state.field(foldState, false);
  const effects = [];
  for (const r of ranges) {
    let has = false;
    if (folded) folded.between(r.from, r.to, (from, to) => {
      if (from === r.from && to === r.to) { has = true; return false; }
      return undefined;
    });
    if (!has) effects.push(foldEffect.of(r));
  }
  if (effects.length) view.dispatch({ effects });
  return ranges.length;
}

/* 折叠这套快捷键自己列：内核的 foldKeymap 把 Ctrl-Alt-[ 绑在 foldAll（连类一起收）上，
   和头部按钮的口径不一样，按键与按钮各折各的会让人按完不知道看哪个。这里不用它的 foldKeymap，
   Ctrl-Shift-[ / ] 仍是「折/展光标所在这一块」，Ctrl-Alt-[ / ] 改成与按钮同一条命令。 */
const FOLD_KEYS = [
  { key: 'Mod-Ctrl-Alt-[', run: (view) => { foldMethods(view); return true; } },
  { key: 'Mod-Ctrl-Alt-]', run: (view) => !!unfoldAll(view) },
  { key: 'Mod-Shift-[', run: (view) => !!foldCode(view) },
  { key: 'Mod-Shift-]', run: (view) => !!unfoldCode(view) },
];

function createState({ doc, path, readOnly, wrap, ws }) {
  const lang = langOf(path, String(doc || '').length);
  const state = EditorState.create({
    doc: String(doc || ''),
    extensions: [
      lineNumbers(),
      foldGutter(),
      codeFolding({ placeholderDOM }),
      highlightActiveLineGutter(),
      highlightActiveLine(),
      highlightSpecialChars(),
      history(),
      drawSelection(),
      dropCursor(),
      bracketMatching(),
      // 选中一个词就把全文同名处点出来：读长类时找字段用，不需要开查找框
      highlightSelectionMatches(),
      // 列选择（Alt+拖动）与 Alt 时的十字光标：批量改 properties / 定宽文本用
      rectangularSelection(),
      crosshairCursor(),
      // 敲 ( [ " ' 时自动补上另一半，光标停在中间；只在可编辑时才有意义，只读视图本来就不吃输入
      closeBrackets(),
      OPT_BOX.wrap.of(optVal('wrap', !!wrap)),
      OPT_BOX.ws.of(optVal('ws', !!ws)),
      DOC_PATH.init(() => String(path || '')),
      lensField,
      EditorState.tabSize.of(4),
      indentUnit.of('  '),
      EditorState.phrases.of({
        'Fold line': '折叠这一块', 'Unfold line': '展开这一块',
        'folded code': '已折叠的代码', 'unfold': '展开',
        'Folded lines': '已折叠的行',
      }),
      syntaxHighlighting(editorHighlight, { fallback: true }),
      // 自动闭合的键排在默认键表前面，否则先被输入处理吃掉（与上游 basicSetup 同一顺序）
      keymap.of([...closeBracketsKeymap, ...defaultKeymap, ...historyKeymap, ...FOLD_KEYS, indentWithTab]),
      EditorState.readOnly.of(!!readOnly),
      EditorView.editable.of(!readOnly),
      lang.ext,
      theme,
      updateListener(),
    ],
  });
  return { state, lang: lang.name };
}

function createView({ parent, state, onDoc, onCursor, onState, onLens }) {
  hooks.onDoc = onDoc || null;
  hooks.onCursor = onCursor || null;
  hooks.onState = onState || null;
  hooks.onLens = onLens || null;
  return new EditorView({ parent, state });
}

export { VERSION, EditorState, EditorView, createState, createView, langOf,
  unfoldAll, foldMethods, foldAll, methodFolds, foldedCount, setOpt, stateWithOpt, optIs,
  decls, setLenses };
