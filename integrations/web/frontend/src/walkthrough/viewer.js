/** Shared offline viewer. Only this bundled module supplies markup or code. */
export function renderWalkthrough(host, documentData) {
  const root = host.shadowRoot || host.attachShadow({mode: 'open'});
  root.replaceChildren();
  const {content, files, branch, version, base, head, truncated} = documentData;
  const el = (parent, tag, text, className) => {
    const child = document.createElement(tag);
    if (text !== undefined) child.textContent = text;
    if (className) child.className = className;
    parent.append(child);
    return child;
  };
  const button = (parent, text, action) => {
    const control = el(parent, 'button', text);
    control.type = 'button';
    control.onclick = action;
    return control;
  };
  el(root, 'style', `
    :host {display:block;background:white;color:#1b1e20;font:16px/1.55 'DM Sans Variable',system-ui,sans-serif;letter-spacing:normal;color-scheme:light;min-height:100%;--line:#dce1e0;--ink:#006956;--muted:#565e62;overflow-wrap:anywhere}
    * {box-sizing:border-box} [hidden]{display:none!important}
    nav,header,footer,.tabs,.switch {display:flex;align-items:center;gap:12px}
    nav,header {border-bottom:1px solid var(--line);padding:10px 24px;min-height:56px;position:sticky;top:0;background:white;z-index:1}
    nav strong {color:var(--ink);letter-spacing:-.03em} nav span {border-left:1px solid var(--line);padding-left:16px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
    .tabs {margin-left:auto;gap:4px} button,select {font:inherit;font-size:14px;font-weight:550;cursor:pointer;background:none;color:inherit;border:0;padding:9px;border-radius:6px;white-space:nowrap}
    select {max-width:100%;border:1px solid var(--line);margin:0 16px 12px;width:calc(100% - 32px)}
    button:hover,button[aria-pressed=true] {background:#edf6f2;color:var(--ink)}
    main {max-width:842px;padding:48px 28px 32px;margin:auto} h1,h2,h3,p,pre,figure{margin:0}
    h1 {font-size:clamp(28px,4vw,40px);font-weight:680;line-height:1.16;letter-spacing:-.04em;text-wrap:balance}
    h2 {margin-top:36px;font-size:23px;letter-spacing:-.03em;line-height:1.3} h3{font-size:17px;margin-bottom:8px}
    p {color:var(--muted);max-width:700px;margin:10px 0 16px;white-space:pre-wrap} main>p:first-of-type{font-size:18px;margin-top:14px}
    small,nav span,footer {color:var(--muted);font-size:13px} footer {margin-top:36px;padding:16px 0;border-top:1px solid var(--line);justify-content:space-between;flex-wrap:wrap}
    figure {margin:24px 0;border:1px solid var(--line);border-radius:11px;overflow:auto} figcaption {padding:12px 18px;font-size:14px;font-weight:600;display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap}
    .preview {padding:32px;background:radial-gradient(circle,#00695619 .8px,transparent 1px) center/16px 16px,#f6f9f8;white-space:pre-wrap}
    .preview div {padding:20px;max-width:530px;margin:auto;background:white;border:1px solid var(--line);border-radius:10px;box-shadow:0 6px 20px #181b1b0c}
    .switch {gap:3px} .flow {display:flex;align-items:stretch;gap:12px;padding:18px;background:#f7f8f8;overflow:auto}
    .flow span {margin:auto 0;color:var(--muted)} .flow b {border-radius:8px;border:1px solid var(--line);background:white;min-width:110px;flex:1;padding:14px;font-size:14px;font-weight:550;text-align:center}
    .flow button,li button {white-space:normal;color:var(--ink);padding:0;text-decoration:underline;text-underline-offset:3px}
    .flow b:has(button):hover{background:#edf6f2;border-color:#94cfc0}
    .preview strong{display:block;color:var(--ink);margin-top:8px;font-size:15px}
    figcaption .switch{background:#f6f7f7;border:1px solid var(--line);border-radius:8px;padding:3px}
    figcaption button{padding:5px 12px;font-size:13px}figcaption button[aria-pressed=true]{background:white;box-shadow:0 1px 5px #181b1b16}
    main>details,.revision{border-block:1px solid var(--line);padding:18px 0;margin-top:30px}
    .revision+details{border-top:0;margin:0}.revision h3{color:var(--ink);font-size:14px}.revision p{font-size:14px;margin-bottom:0}
    main>details button{color:var(--ink);display:block;text-align:left;white-space:normal}
    ol {padding:0 38px 8px}li{padding:4px} table{width:100%;border-collapse:collapse;font-size:14px}td,th{padding:10px 18px;border-top:1px solid var(--line);text-align:left}th{background:#f6f7f7}
    pre {font:13px/1.6 ui-monospace,monospace;overflow:auto;background:#f7f8f8;padding:14px} figure p{padding:0 18px} img{max-width:100%;display:block;margin:auto}
    dialog {color:inherit;margin:0 0 0 auto;padding:0;border:0;width:min(670px,100%);height:100%;max-width:100%;max-height:100%;overscroll-behavior:contain}
    dialog::backdrop{background:#181b1b38}header{justify-content:space-between}article{padding:22px;border-bottom:1px solid var(--line);scroll-margin-top:64px}
    article button{color:var(--ink);padding-left:0;white-space:normal;text-align:left}article pre{margin:10px 0;font-size:12px;padding:0}pre span{display:block;min-width:max-content;padding:0 10px}
    .add{background:#def2e5;color:#154e32}.del{background:#f9e3e3;color:#842d2c}.focus{box-shadow:inset 3px 0 var(--ink);font-weight:700}
    details{padding:18px 22px}details article{padding:16px 0}summary{cursor:pointer;font-weight:550;font-size:14px}
    @media(max-width:620px){main{padding:32px 18px}nav,header{padding:8px 10px;gap:3px;flex-wrap:wrap}nav span{display:none}nav strong{font-size:14px}button{font-size:12px;padding:7px 5px}main>p:first-of-type{font-size:16px}.flow{flex-direction:column;gap:3px}.flow span{transform:rotate(90deg);margin:auto}.preview{padding:16px}article{padding:16px}}
  `);
  const nav = el(root, 'nav');
  el(nav, 'strong', 'Walkthrough');
  el(nav, 'span', branch || 'Detached HEAD');
  const main = el(root, 'main');
  el(main, 'h1', content.title);
  el(main, 'p', content.overview);
  if (truncated) el(main, 'small', 'The explanation uses a partial diff. The complete patch is in Technical insights.');

  function renderBlock(block) {
    const figure = el(main, 'figure');
    const label = el(figure, 'figcaption', block.title || block.kind);
    if (block.kind === 'demo') {
      let example = block.cases?.[0] || block;
      let state = 'after';
      if (block.cases?.length > 1) {
        const scenarios = el(figure, 'select');
        scenarios.setAttribute('aria-label', 'Scenario');
        for (const option of block.cases) el(scenarios, 'option', option.label);
        scenarios.onchange = () => { example = block.cases[scenarios.selectedIndex]; select(state); };
      }
      const sample = el(el(figure, 'div', undefined, 'preview'), 'div');
      sample.setAttribute('aria-live', 'polite');
      const caption = el(figure, 'figcaption');
      el(caption, 'small', 'Illustrative example');
      const controls = el(caption, 'div', undefined, 'switch');
      const select = key => {
        state = key;
        sample.replaceChildren();
        if (example.label) el(sample, 'small', example.label);
        el(sample, 'strong', example[key]);
        for (const child of controls.children) child.setAttribute('aria-pressed', String(child.dataset.key === key));
      };
      for (const key of ['before','after']) button(controls, key === 'before' ? 'Before' : 'After', () => select(key)).dataset.key = key;
      select('after');
    } else if (block.kind === 'flow' || block.kind === 'sequence') {
      const flow = block.kind === 'flow';
      const graph = el(figure, flow ? 'div' : 'ol', undefined, flow ? 'flow' : '');
      block.items.forEach((item, index) => {
        if (flow && index) el(graph, 'span', '→');
        const node = el(graph, flow ? 'b' : 'li');
        const path = block.paths?.[index];
        if (path && Object.hasOwn(files, path)) button(node, item, () => {
          const insight = byPath.get(path);
          if (!insight) full.open = true;
          open(insights, insight || diffs.get(path));
        }).title = path;
        else node.textContent = item;
      });
    } else if (block.kind === 'table' || block.kind === 'benchmark') {
      const table = el(figure, 'table');
      block.rows.forEach((row, i) => {
        const tr = el(table, 'tr');
        for (const cell of row) el(tr, i ? 'td' : 'th', cell);
      });
    } else if (block.kind === 'image') {
      if (/^data:image\/(png|jpeg);base64,[A-Za-z0-9+/=]+$/.test(block.data)) {
        const image = el(figure, 'img'); image.alt = block.path; image.src = block.data;
      } else el(figure, 'p', `Preview unavailable: ${block.path}`);
    } else {
      el(figure, ['command','code','test'].includes(block.kind) ? 'pre' : 'p', block.text);
      if (['command','test'].includes(block.kind)) el(el(figure, 'figcaption'), 'small', 'Not run by Walkthrough');
    }
  }
  const diagrams = new Set(['flow','sequence','code']);
  content.blocks.filter(block => !diagrams.has(block.kind)).forEach(renderBlock);
  el(main, 'h2', content.howTitle || 'How it works');
  el(main, 'p', content.how);
  content.blocks.filter(block => diagrams.has(block.kind)).forEach(renderBlock);
  if (version > 1 && content.revisionNote) {
    const note = el(main, 'section', undefined, 'revision');
    el(note, 'h3', `New in revision ${version}`);
    el(note, 'p', content.revisionNote);
  }
  if (content.changedPaths?.length) {
    const changeList = el(main, 'details');
    el(changeList, 'summary', 'What changed between revisions?');
    for (const path of content.changedPaths) {
      if (Object.hasOwn(files, path)) button(changeList, path, () => { full.open = true; open(insights, diffs.get(path)); });
      else el(changeList, 'p', `${path} · No longer in the cumulative diff`);
    }
  }
  const footer = el(main, 'footer');
  const end = documentData.scope === 'snapshot' ? 'Local edits' : head.slice(0,7) + (documentData.scope === 'range' ? '' : ' + local snapshot');
  el(footer, 'span', `Revision ${version} · ${base.slice(0,7)} to ${end}`);

  const panel = el(root, 'dialog');
  panel.setAttribute('aria-label','Walkthrough details');
  const header = el(panel, 'header');
  const tabs = el(header, 'div', undefined, 'switch');
  button(header, 'Close', () => panel.close());
  panel.onclick = event => { if (event.target === panel && event.clientX < panel.getBoundingClientRect().left) panel.close(); };
  const insights = el(panel, 'section'), decisions = el(panel, 'section');
  function open(section, target) {
    insights.hidden = section !== insights;
    decisions.hidden = section !== decisions;
    for (const tab of tabs.children) tab.setAttribute('aria-pressed', String(tab.dataset.label === section.dataset.label));
    if (!panel.open) panel.showModal();
    panel.scrollTop = 0;
    if (target) { target.tabIndex = -1; target.focus({preventScroll:true}); target.scrollIntoView({block:'start'}); }
  }
  const actions = el(nav, 'div', undefined, 'tabs');
  for (const [section, label] of [[insights, 'Technical insights'], [decisions, 'Decisions']]) {
    section.dataset.label = label;
    button(actions, label, () => open(section));
    button(tabs, label, () => open(section)).dataset.label = label;
  }
  function patch(parent, path, focus) {
    const article = el(parent, 'article');
    el(article, 'small', focus ? `${path}:${focus}` : path);
    const pre = el(article, 'pre');
    pre.tabIndex = 0;
    const lines = files[path].split('\n');
    let next = 0, selected = -1;
    const rows = lines.map((line, i) => {
      const start = /^@@ -[0-9,]+ \+(\d+)/.exec(line);
      if (start) next = Number(start[1]);
      else if (next && /^[+ ]/.test(line) && next++ === focus) selected = i;
      return line;
    });
    rows.forEach((line, i) => {
      if (focus !== undefined && (selected < 0 ? i > 14 : Math.abs(i - selected) > 3)) return;
      const style = line.startsWith('+') && !line.startsWith('+++') ? 'add' : line.startsWith('-') && !line.startsWith('---') ? 'del' : '';
      el(pre, 'span', line || ' ', style + (i === selected ? ' focus' : ''));
    });
    return article;
  }
  const full = el(insights, 'details');
  el(full, 'summary', `Full diff · ${Object.keys(files).length} files`);
  const diffs = new Map();
  for (const path of Object.keys(files)) diffs.set(path, patch(full, path));
  const why = new Map();
  for (const decision of content.decisions) {
    const row = el(decisions, 'article');
    el(row, 'h3', decision.title);
    el(row, 'p', decision.text);
    button(row, decision.path, () => { full.open = true; open(insights, diffs.get(decision.path)); });
    why.set(decision.path, row);
  }
  if (!why.size) el(el(decisions, 'article'), 'p', 'No documented tradeoffs for this change.');
  const byPath = new Map();
  for (const item of content.insights) {
    if (!diffs.has(item.path)) continue;
    const row = patch(insights, item.path, item.line);
    if (!byPath.has(item.path)) byPath.set(item.path, row);
    insights.insertBefore(row, full);
    row.prepend(el(document.createDocumentFragment(), 'p', item.text));
    if (item.title) row.prepend(el(document.createDocumentFragment(), 'h3', item.title));
    if (why.has(item.path)) button(row, 'Why this approach?', () => open(decisions, why.get(item.path)));
  }
  if (!content.insights.length) full.open = true;
  button(footer, 'View full diff', () => { full.open = true; open(insights, full); });
}
