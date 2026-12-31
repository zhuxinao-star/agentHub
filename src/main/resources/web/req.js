/* 需求台（独立菜单，注册进 window.AgentHubViews；本文件在 app.js 之前加载，只登记不执行）。
 *
 * 一句话：客户/产品只给业务原话，平台负责把它对账到现有系统事实，再把「只有客户能定的事」
 * 原样列回去。界面只做三件看起来枯燥但必须的事——
 *   1) 每条系统结论都挂证据，核对不过的当场红出来；
 *   2) 客户问题和平台能查的问题分开摆，绝不让技术问题去骚扰客户；
 *   3) 未答/对不上/只是推断，一律不许悄悄变成「可实施」。
 */
(function () {
  const ST = {
    draft: ['草稿', 'st-draft'], grounding: ['调研中', 'st-run'], probing: ['查证中', 'st-run'],
    review: ['待确认', 'st-review'], ready: ['可实施', 'st-ok'], failed: ['失败', 'st-bad'],
  };
  const BASE = {
    supported: ['已支持', 'st-ok'], partial: ['部分支持', 'st-review'],
    unsupported: ['不支持', 'st-draft'], conflict: ['与现有规则冲突', 'st-bad'],
  };
  const UNK = { evidence: '有证据的未知', inference: '推断，未经证实', unconfirmed: '查了，没查到' };
  let list = [], curId = null, cur = null, tab = 'card', drafts = new Map(), timer = null;
  let wsChoice = '';

  const statePill = st => {
    const d = ST[st] || [st || '未知', 'st-draft'];
    return `<span class="reqstate ${d[1]}">${esc(d[0])}</span>`;
  };
  const basePill = st => {
    const d = BASE[st] || [st || '未判', 'st-draft'];
    return `<span class="reqstate ${d[1]}">${esc(d[0])}</span>`;
  };
  const ev = o => {
    if (!o || typeof o !== 'object') return '';
    const ref = o.evidence == null ? '' : String(o.evidence);
    const why = o._why == null ? '' : String(o._why);
    if (o._ok === true) return `<span class="ev ok" title="${escA(why || ref)}">✓ ${esc(ref)}</span>`;
    if (o._infer === true) return `<span class="ev infer" title="${escA(why || '没给证据')}">推断 · ${esc(ref || '没给证据')}</span>`;
    if (ref === '' && o._ok == null) return '';
    return `<span class="ev bad" title="${escA(why || ref)}">✗ ${esc(why || ref)}</span>`;
  };
  const when = ms => {
    if (!ms) return '—';
    const d = new Date(Number(ms));
    const p = n => String(n).padStart(2, '0');
    return `${d.getMonth() + 1}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
  };
  const base = p => String(p || '').replace(/[\\/]+$/, '').split(/[\\/]/).pop() || p || '（未选目录）';

  // ------------------------------------------------------------ 入口

  function enter() {
    ensureShell();
    stopPoll();
    loadList();
    if (curId) loadDetail(curId); else paintMain();
  }

  function ensureShell() {
    const host = document.querySelector('#v-req');
    if (!host || host.dataset.ready) return;
    host.dataset.ready = '1';
    host.innerHTML = `
      <div class="reqtop">
        <div>
          <h2>需求台 <span class="rt-sub">客户原话 → 系统事实 → 待确认 → 可实施</span></h2>
          <div class="rt-help">每条系统结论都要有「文件:行」证据；查不到的会明确标成推断或未查到，不会用 0 或空串冒充。客户问题带选项和后果，直接转给客户选。</div>
        </div>
        <div class="rt-actions">
          <button class="primary" id="reqNew">＋ 新需求</button>
          <button class="ghost mini" id="reqReload">刷新</button>
        </div>
      </div>
      <div class="reqwrap">
        <section class="card reqside">
          <div class="reqsidehd"><b>需求</b><span class="muted" id="reqCount"></span></div>
          <div id="reqList"><div class="muted">加载中…</div></div>
        </section>
        <section class="card reqmain" id="reqMain"></section>
      </div>

      <div class="modal" id="reqNewModal" hidden>
        <div class="modal-box narrow xrel">
          <button type="button" class="ghost mini mclose" id="rqX" title="关闭">关闭</button>
          <h2>新需求</h2>
          <div class="rt-help">先把客户/产品的原话原样贴进来。标题留空就取第一行；来源只给自己看，方便回头找人对口径。</div>
          <label for="rqWs">落到哪个工作区（系统事实从这里查）</label>
          <select id="rqWs"></select>
          <label for="rqTitle">标题（可留空）</label>
          <input id="rqTitle" placeholder="例：对账页支持按门店筛选">
          <label for="rqSource">来源（可留空）</label>
          <input id="rqSource" placeholder="例：张总 12-12 微信">
          <label for="rqRaw">需求原文</label>
          <div class="rqimp">
            <button class="ghost mini" id="rqPickDoc" type="button">📄 从文件导入</button>
            <input type="file" id="rqDocIn" hidden
              accept=".txt,.md,.markdown,.csv,.log,.json,.html,.htm,.doc,.docx,.pdf">
            <span class="muted" id="rqDocMsg">支持 txt/md/csv/html、Word（doc/docx）、PDF；扫描件 PDF 提不出文字</span>
          </div>
          <textarea id="rqRaw" rows="8" placeholder="客户怎么说就怎么贴。原话里的矛盾、没说死的口径都别替他们改。也可以从文件导入后在这里删改。"></textarea>
          <div class="rqcount"><span id="rqRawCount" class="muted"></span></div>
          <div class="row" style="margin-top:12px">
            <button class="primary" id="rqCreate">建需求并准备调研</button>
            <button class="ghost" id="rqCancel">取消</button>
            <span class="muted" id="rqErr"></span>
          </div>
        </div>
      </div>

      <div class="modal" id="rqGroundModal" hidden>
        <div class="modal-box narrow xrel">
          <button type="button" class="ghost mini mclose" id="rqGX" title="关闭">关闭</button>
          <h2 id="rqGTitle">发起调研</h2>
          <div class="rt-help">先选这次用哪家 Agent、哪个模型。留空＝平台自动路由 / 通道默认。选择会记在这条需求自己的会话上，后面的「查这一问」也按它走。</div>
          <label for="rqGAgent">Agent（执行通道）</label>
          <select id="rqGAgent"></select>
          <label for="rqGModel">模型</label>
          <select id="rqGModel"></select>
          <div class="muted mini" id="rqGModelHint" style="margin-top:4px"></div>
          <div class="row" style="margin-top:12px">
            <button class="primary" id="rqGo">开始调研（只读）</button>
            <button class="ghost" id="rqGCancel">取消</button>
            <span class="muted" id="rqGErr"></span>
          </div>
        </div>
      </div>`;
    host.querySelector('#reqNew').onclick = openNew;
    host.querySelector('#reqReload').onclick = () => { loadList(); if (curId) loadDetail(curId); };
    host.querySelector('#rqCancel').onclick = () => hideModal(host.querySelector('#reqNewModal'));
    host.querySelector('#rqCreate').onclick = createReq;
    host.querySelector('#rqGCancel').onclick = () => hideModal(host.querySelector('#rqGroundModal'));
    // 右上角的 X 等同于底部那颗「取消」
    host.querySelector('#rqX').onclick = () => host.querySelector('#rqCancel').click();
    host.querySelector('#rqGX').onclick = () => host.querySelector('#rqGCancel').click();
    host.querySelector('#rqGo').onclick = startGround;
    host.querySelector('#rqGAgent').onchange = () => {
      const md = host.querySelector('#rqGModel');
      md.value = '';
      if (typeof fillModelSelect === 'function') {
        fillModelSelect('#rqGModel', host.querySelector('#rqGAgent').value || '', '', '#rqGModelHint', true);
      }
    };
    host.querySelector('#rqPickDoc').onclick = () => host.querySelector('#rqDocIn').click();
    host.querySelector('#rqDocIn').onchange = e => importDoc(e.target.files && e.target.files[0]);
    host.querySelector('#rqRaw').oninput = paintRawCount;
    host.querySelector('#rqWs').onchange = e => { wsChoice = e.target.value; };
  }

  // ------------------------------------------------------------ 列表

  async function loadList() {
    const host = document.querySelector('#v-req');
    let r;
    try { r = await jget('/api/req'); }
    catch (e) {
      host.querySelector('#reqList').innerHTML = `<div class="badbox">读需求列表失败：${esc(e.message)}</div>`;
      return;
    }
    if (r && r.error) {
      host.querySelector('#reqList').innerHTML = `<div class="badbox">${esc(r.error)}</div>`;
      return;
    }
    list = (r && r.items) || [];
    if (r && r.rawMax) window.__rqRawMax = r.rawMax;
    host.querySelector('#reqCount').textContent = list.length ? `${list.length} 条` : '';
    paintList();
    if (!curId && list.length) { curId = list[0].id; loadDetail(curId); }
    else if (!list.length) paintMain();
  }

  function paintList() {
    const box = document.querySelector('#reqList');
    if (!list.length) {
      box.innerHTML = `<div class="reqempty">还没有需求。<br>把客户原话贴进来，平台先对账现有系统，再把「只能问客户的问题」列成带选项的清单。</div>`;
      return;
    }
    box.innerHTML = list.map(it => {
      const sm = it.summary || {};
      const bits = [];
      if (sm.customerOpen) bits.push(`<span class="rqbadge warn">客户待答 ${sm.customerOpen}</span>`);
      if (sm.systemOpen) bits.push(`<span class="rqbadge">平台待查 ${sm.systemOpen}</span>`);
      if (sm.invalid) bits.push(`<span class="rqbadge bad">证据对不上 ${sm.invalid}</span>`);
      if (sm.infer) bits.push(`<span class="rqbadge warn">推断 ${sm.infer}</span>`);
      if (!it.card && it.state === 'draft') bits.push('<span class="rqbadge">还没调研</span>');
      return `<div class="reqitem ${it.id === curId ? 'sel' : ''}" data-id="${esc(it.id)}">
        <div class="rt"><span class="rtitle">${esc(it.title || '（无标题）')}</span>${statePill(it.state)}</div>
        <div class="rm">${esc(base(it.workspace))} · ${esc(when(it.updatedAt))}</div>
        ${bits.length ? `<div class="rbadges">${bits.join('')}</div>` : ''}
      </div>`;
    }).join('');
    box.querySelectorAll('.reqitem').forEach(el => el.onclick = () => {
      curId = el.dataset.id; tab = 'card'; drafts.clear(); paintList(); loadDetail(curId);
    });
  }

  // ------------------------------------------------------------ 详情

  function stopPoll() { if (timer) { clearTimeout(timer); timer = null; } }

  async function loadDetail(id) {
    stopPoll();
    let r;
    try { r = await jget('/api/req/' + encodeURIComponent(id)); }
    catch (e) { document.querySelector('#reqMain').innerHTML = `<div class="badbox">读需求失败：${esc(e.message)}</div>`; return; }
    if (r && r.error) { cur = null; paintMain(r.error); return; }
    cur = r;
    paintMain();
    paintList();
    const t = r.task;
    if (t && !['succeeded', 'failed', 'cancelled'].includes(t.state)) {
      timer = setTimeout(() => loadDetail(id), 2000);
    }
  }

  function paintMain(err) {
    const host = document.querySelector('#reqMain');
    if (!host) return;
    if (err) { host.innerHTML = `<div class="badbox">${esc(err)}</div>`; return; }
    if (!cur) {
      host.innerHTML = `<div class="reqempty big">
        <b>需求台怎么用</b>
        <ol>
          <li>把客户/产品的原话贴成一条需求（不用先整理成技术语言）。</li>
          <li>点「发起调研」：平台在选定工作区里开一条<b>只读</b>会话，逐条对账现有系统，产出落地卡。</li>
          <li>客户问题带 2–4 个选项和后果，原样转给客户选；平台能查清的自己查。</li>
          <li>证据都对得上、客户口径都答了，才允许「确认可实施」。</li>
        </ol>
        <div class="rt-help">它不替客户做系统设计，也不替开发者脑补客户口径——只把两边的话翻译成同一张可验收的表。</div>
      </div>`;
      return;
    }
    const r = cur;
    const busy = r.task && !['succeeded', 'failed', 'cancelled'].includes(r.task.state);
    const head = `<div class="rqhead">
      <div class="rqhl">
        <div class="rqh1">${esc(r.title || '（无标题）')} ${statePill(r.state)}</div>
        <div class="rm">${esc(base(r.workspace))} · 来源 ${esc(r.source || '未登记')} · 创建 ${esc(when(r.createdAt))}${r.confirmedAt ? ' · 确认 ' + esc(when(r.confirmedAt)) : ''}</div>
      </div>
      <div class="rqha">
        <button class="ghost mini" id="rqExpMd" title="把这条需求的调研结果导出成 Markdown 文件：需求原话、落地卡全部章节、待确认问题（含客户答复）、运行记录；失败没出卡的也能导">导出 MD</button>
        <button class="ghost mini" id="rqExpHtml" title="同导出 MD，但是一份带样式的 HTML，浏览器直接打开就能看、发给别人也方便">导出 HTML</button>
        ${r.sessionId ? `<button class="ghost mini" id="rqOpenSess" title="打开这条需求专用的只读会话，看它查了哪些文件、怎么得出的结论">打开会话</button>` : ''}
        <button class="${r.card ? 'ghost' : 'primary'}" id="rqGround" ${busy ? 'disabled' : ''}>
          ${busy ? '调研/查证中…' : (r.card ? '重新调研' : '发起调研（只读）')}</button>
      </div>
    </div>`;
    const taskLine = busy
      ? `<div class="rqtask">任务 ${esc(r.task.id)} · ${esc(r.task.state)} · 只读档=${r.task.allowWrite ? '否（异常）' : '是'} <span class="muted">每 2 秒自动刷新</span></div>`
      : (r.task ? `<div class="rqtask ${r.task.state === 'succeeded' ? '' : 'bad'}">上一发任务 ${esc(r.task.id)} · ${esc(r.task.state)}${r.task.error ? ' · ' + esc(r.task.error) : ''}</div>` : '');
    // 失败不是死路：把「换一家通道/模型再来」直接摆在这条原因下面，不用先去右上角找按钮。
    // 上一发任务其实成功了、只是卡没解析出来（比如模型把换行敲进了 JSON）：给「重新解析」，不重跑、不花额度
    const canReparse = !busy && !r.card && (r.runs || []).some(x => x.state === 'succeeded');
    const errLine = r.lastError ? `<div class="badbox">
        <div>${esc(r.lastError)}</div>
        ${busy ? '<div class="muted mini" style="margin-top:4px">这一发还在跑，等它收口再重试。</div>'
          : `<div class="row" style="margin-top:6px">
               ${canReparse ? `<button class="primary mini" id="rqReparse" title="上一发调研的任务其实跑成功了，只是当时没读出落地卡。点这里拿那一次的原文重新解析，不重跑、不花额度；读出来就落到「待确认」">重新解析上一发的结果</button>` : ''}
               <button class="ghost mini" id="rqRetry" title="原文不用重贴；会先让你选这次用哪家 Agent / 模型">继续调研（可换 Agent / 模型）</button>
               <span class="muted mini">上一发失败不会锁死这条需求。</span></div>`}
      </div>` : '';
    const rawBox = `<details class="rqraw"><summary>需求原文（${String(r.raw || '').length} 字）</summary><pre>${esc(r.raw || '')}</pre></details>`;
    // 没有落地卡时卡片页签整块都不出来；失败原因和运行记录必须单独能看，否则用户只剩一条红字。
    const failRuns = (!r.card && (r.runs || []).length)
      ? `<details class="rqraw"><summary>上一发为什么失败（运行记录 ${r.runs.length} 条）</summary>${paintRuns(r)}</details>`
      : '';

    if (!r.card) {
      host.innerHTML = head + taskLine + errLine
        + `<div class="rqempty big" style="margin-top:10px">
             <b>还没有落地卡。</b><br>点右上「发起调研」：平台会在 ${esc(base(r.workspace))} 里开一条只读会话，逐条核对现有系统、写验收标准、列出待确认问题。
             ${busy ? '<br><br>正在跑，结果回来会自己出现——不用守着这一页。'
               : (r.lastError ? '<br><br>上一发失败了也不影响继续：点上面的「继续调研」，可以换一家 Agent / 模型再跑，原文不用重贴。' : '')}
           </div>` + failRuns + rawBox;
    } else {
      host.innerHTML = head + taskLine + errLine + paintSummary(r) + paintTabs(r) + paintTab(r) + rawBox + paintConfirm(r);
      host.querySelectorAll('[data-reqt]').forEach(b => b.onclick = () => {
        tab = b.dataset.reqt; paintMain();
      });
      host.querySelectorAll('[data-qopt]').forEach(b => b.onclick = () => {
        const qid = b.dataset.qid, label = b.dataset.qopt;
        const ta = host.querySelector(`textarea[data-qta="${CSS.escape(qid)}"]`);
        const q = questionOf(qid);
        const opt = q && (q.options || []).find(o => o.label === label);
        if (ta) ta.value = label + (opt && opt.consequence ? '（' + opt.consequence + '）' : '');
        drafts.set(qid, ta ? ta.value : label);
      });
      host.querySelectorAll('textarea[data-qta]').forEach(ta => ta.oninput = () => drafts.set(ta.dataset.qta, ta.value));
      host.querySelectorAll('[data-qsave]').forEach(b => b.onclick = () => saveAnswer(b.dataset.qsave));
      host.querySelectorAll('[data-qprobe]').forEach(b => b.onclick = () => probe(b.dataset.qprobe));
      const g = host.querySelector('#rqGround'); if (g) g.onclick = openGround;
      const os = host.querySelector('#rqOpenSess'); if (os) os.onclick = () => gotoSession(cur.sessionId);
      const acc = host.querySelector('#rqAccept'); if (acc) acc.onchange = () => paintConfirmBox();
      const cf = host.querySelector('#rqConfirm'); if (cf) cf.onclick = confirmReq;
      const cc = host.querySelector('#rqCopyCust'); if (cc) cc.onclick = () => copyCustomer(cc);
      restoreDrafts();
    }
    // 无卡片那一屏也要能发起调研 / 打开会话（上一发失败时最常用）。
    const g0 = host.querySelector('#rqGround'); if (g0) g0.onclick = openGround;
    const os0 = host.querySelector('#rqOpenSess'); if (os0) os0.onclick = () => gotoSession(cur.sessionId);
    // 导出（有卡没卡都给：失败那次同样值得带出去）——浏览器直接下载，不走 JSON
    const exMd = host.querySelector('#rqExpMd'); if (exMd) exMd.onclick = () => { location.href = hubUrl('/api/req/' + encodeURIComponent(cur.id) + '/export?fmt=md'); };
    const exHt = host.querySelector('#rqExpHtml'); if (exHt) exHt.onclick = () => { location.href = hubUrl('/api/req/' + encodeURIComponent(cur.id) + '/export?fmt=html'); };
    const rt = host.querySelector('#rqRetry'); if (rt) rt.onclick = openGround;
    const rp = host.querySelector('#rqReparse'); if (rp) rp.onclick = async () => {
      rp.disabled = true; rp.textContent = '解析中…';
      const rid = cur.id;
      let r2;
      try { r2 = await jpost('/api/req/' + encodeURIComponent(rid) + '/reparse', {}); } catch (e) { r2 = { error: String(e && e.message || e) }; }
      if (r2 && r2.error) { ahAlert('重新解析没成：' + r2.error); rp.disabled = false; rp.textContent = '重新解析上一发的结果'; return; }
      await loadDetail(rid); paintList();
    };
  }

  function questionOf(qid) {
    return ((cur.card && cur.card.questions) || []).find(q => q.id === qid) || null;
  }

  /** 只挑客户能回答的业务问题，选项带「选了这个会怎样」——直接粘给客户也不掉技术名词。 */
  function customerBrief() {
    const qs = ((cur.card && cur.card.questions) || []).filter(q => q.audience === 'customer');
    if (!qs.length) return '';
    let s = '【' + (cur.title || '需求') + '】\n\n下面几个问题只有您能定，麻烦选一下（回复编号即可）：\n';
    qs.forEach((q, i) => {
      s += '\n' + (i + 1) + '. ' + q.text + '\n';
      (q.options || []).forEach((o, j) => {
        s += '   ' + 'ABCD'[j] + '. ' + o.label + (o.consequence ? ' —— ' + o.consequence : '') + '\n';
      });
      if (q.answer) s += '   （已答复：' + q.answer + '）\n';
    });
    return s;
  }

  async function copyCustomer(btn) {
    const txt = customerBrief();
    if (!txt) return;
    try {
      await navigator.clipboard.writeText(txt);
      btn.textContent = '已复制，直接粘给客户';
      setTimeout(() => { if (btn.isConnected) btn.textContent = '复制给客户的清单'; }, 1600);
    } catch (e) {
      ahAlert('浏览器不让自动复制，手动复制下面这段：\n\n' + txt, { title: '复制给客户的清单' });
    }
  }

  function restoreDrafts() {
    const host = document.querySelector('#reqMain');
    drafts.forEach((v, qid) => {
      const ta = host.querySelector(`textarea[data-qta="${CSS.escape(qid)}"]`);
      if (ta && ta.value !== v) ta.value = v;
    });
  }

  function paintSummary(r) {
    const s = r.summary || {};
    const bits = [
      ['客户待答', s.customerOpen, s.customerOpen ? 'warn' : ''],
      ['平台待查', s.systemOpen, s.systemOpen ? '' : ''],
      ['证据对不上', s.invalid, s.invalid ? 'bad' : ''],
      ['只是推断', s.infer, s.infer ? 'warn' : ''],
    ].filter(x => x[1] != null);
    return `<div class="rqsum">${bits.map(([k, v, c]) =>
      `<span class="rqbadge ${c || ''}">${k} ${Number(v) || 0}</span>`).join('')}
      <span class="muted">卡片版本 v${esc(r.version || 1)}</span></div>`;
  }

  function paintTabs(r) {
    const s = r.summary || {};
    const qn = (Number(s.customerOpen) || 0) + (Number(s.systemOpen) || 0);
    const tabs = [['card', '落地卡'], ['ask', `待确认${qn ? '（' + qn + '）' : ''}`], ['runs', `运行记录（${(r.runs || []).length}）`]];
    return `<div class="rqtabs">${tabs.map(([k, t]) =>
      `<button class="rqtab ${tab === k ? 'on' : ''}" data-reqt="${k}">${esc(t)}</button>`).join('')}</div>`;
  }

  function paintTab(r) {
    if (tab === 'ask') return paintQuestions(r);
    if (tab === 'runs') return paintRuns(r);
    return paintCard(r.card);
  }

  function section(title, body, hint) {
    return `<section class="rqsec"><h3>${esc(title)}${hint ? `<span class="muted"> ${esc(hint)}</span>` : ''}</h3>${body}</section>`;
  }

  function evList(arr, render) {
    const out = arr.map(render).filter(Boolean);
    return out.length ? out.map(x => `<div class="rqline">${x}</div>`).join('') : '<div class="muted">这一项模型没给</div>';
  }

  function paintCard(card) {
    const acc = (card.acceptance || []).map((a, i) => `<div class="rqacc"><b>${i + 1}.</b>
      <span><i>前提</i> ${esc(a.given)}</span><span><i>操作</i> ${esc(a.when)}</span><span><i>结果</i> ${esc(a.then)}</span></div>`).join('')
      || '<div class="muted">没有验收标准（这张卡不能当已确认用）</div>';
    const baseRows = (card.baseline || []).map(b => `<tr>
      <td>${esc(b.item)}</td><td>${basePill(b.state)}</td>
      <td>${ev(b)}</td><td class="mut">${esc(b.note || '')}</td></tr>`).join('');
    const im = card.impact || {};
    const imp = (arr, name) => (arr || []).length
      ? arr.map(x => `<div class="rqline"><b>${esc(x.name || x.path || name)}</b>
          ${x.why ? '<span class="mut"> · ' + esc(x.why) + '</span>' : ''} ${ev(x)}</div>`).join('')
      : '<div class="muted">没给</div>';
    const unk = (card.unknowns || []).map(u => `<div class="rqline">
      <span class="rqbadge ${u.kind === 'unconfirmed' ? 'warn' : (u.kind === 'inference' ? '' : '')}">${esc(UNK[u.kind] || u.kind || '未标类别')}</span>
      ${esc(u.text)} ${ev(u)}</div>`).join('') || '<div class="muted">没有未知项（若与仓库事实不符，请重新调研）</div>';
    return `
      ${section('业务目标', `<div class="rqbig">${esc(card.goal || '')}</div>`)}
      ${section('用户场景', (card.scenarios || []).map(s => `<div class="rqline">· ${esc(s)}</div>`).join('') || '<div class="muted">没给</div>')}
      ${section('验收标准（可执行）', acc)}
      ${section('与现有系统对账', baseRows
        ? `<table class="rqbase"><thead><tr><th>需求点</th><th>对账</th><th>证据</th><th>说明</th></tr></thead><tbody>${baseRows}</tbody></table>`
        : '<div class="muted">没给</div>', '每条都要有证据或明确标推断')}
      ${section('影响面', `
        <div class="rqimp"><b>模块</b>${imp(im.modules, '模块')}</div>
        <div class="rqimp"><b>文件</b>${imp(im.files, '文件')}</div>
        <div class="rqimp"><b>接口</b>${imp(im.apis, '接口')}</div>
        <div class="rqimp"><b>表</b>${imp(im.tables, '表')}</div>
        <div class="rqimp"><b>页面</b>${imp(im.pages, '页面')}</div>`)}
      ${section('差距', (card.gaps || []).map(g => `<div class="rqline">· ${esc(g)}</div>`).join('') || '<div class="muted">没给</div>')}
      ${section('未知项', unk, '「查了没查到」和「没查」是两件事')}
      ${section('建议分片', (card.slices || []).map(s => `<div class="rqline"><b>${esc(s.name || '')}</b>
        ${s.why ? '<span class="mut"> · ' + esc(s.why) + '</span>' : ''}${s.risk ? `<span class="rqbadge warn">风险：${esc(s.risk)}</span>` : ''}</div>`).join('') || '<div class="muted">没给</div>')}`;
  }

  function paintQuestions(r) {
    const qs = (r.card && r.card.questions) || [];
    const cust = qs.filter(q => q.audience === 'customer');
    const sys = qs.filter(q => q.audience === 'system');
    const qbox = (q, isCust) => {
      const ans = q.answer ? String(q.answer) : '';
      const opts = (q.options || []).map(o => `<button class="rqopt" data-qopt="${escA(o.label)}" data-qid="${esc(q.id)}"
        title="${escA(o.consequence || '')}"><b>${esc(o.label)}</b><span>${esc(o.consequence || '')}</span></button>`).join('');
      return `<div class="rqq ${ans ? 'done' : ''} ${isCust ? 'cust' : 'sys'}" id="rqq-${esc(q.id)}">
        <div class="rqqt"><span class="rqwho">${isCust ? '客户' : '平台'}</span>${esc(q.text)}
          ${ans ? '<span class="rqbadge ok">已答复</span>' : `<span class="rqbadge ${isCust ? 'warn' : ''}">${isCust ? '必须问客户' : '平台能查'}</span>`}</div>
        ${opts ? `<div class="rqopts">${opts}</div>` : ''}
        ${ans && !isCust ? `<div class="rqans">${esc(ans)}</div>` : ''}
        ${isCust ? `<div class="rqansrow"><textarea rows="3" data-qta="${esc(q.id)}"
            placeholder="把客户的答复写在这里（选了哪个选项、补充了什么口径）">${esc(ans)}</textarea>
          <div class="row"><button class="primary mini" data-qsave="${esc(q.id)}">记下答复</button>
          ${q.answeredBy === 'platform' ? '<span class="muted">这条曾被平台查过，改成客户口径后请重新确认</span>' : ''}</div></div>`
        : `<div class="row" style="margin-top:6px">
            <button class="ghost mini" data-qprobe="${esc(q.id)}" title="在需求会话里再发一条只读任务，只核实这一问；答案会填回这里">${ans ? '重新查这一问' : '让平台查这一问'}</button>
            ${q.answeredBy === 'platform' ? '<span class="muted">这是平台查到的，不是客户口径</span>' : ''}</div>`}
      </div>`;
    };
    return `
      ${section('只能问客户 / 产品', cust.length
        ? `<div class="rqaskbar"><button class="ghost mini" id="rqCopyCust"
             title="复制成一段可以直接发给客户的文字：只有业务问题、每个选项选了的后果，不出现技术名词">复制给客户的清单</button>
           <span class="muted">发给客户，把答复写回下面每一问</span></div>` + cust.map(q => qbox(q, true)).join('')
        : '<div class="okbox">这一版没有必须问客户的业务口径。可直接核对下方平台自查项。</div>',
        '这些问题不许出现技术名词；平台不替客户拍板')}
      ${section('平台能查清', sys.length ? sys.map(q => qbox(q, false)).join('') : '<div class="muted">这一版没有需要再查的事实</div>',
        '查完把答案填回卡片，不另开需求')}`;
  }

  function paintRuns(r) {
    const runs = r.runs || [];
    if (!runs.length) return '<div class="rqempty">还没有跑过调研或查证。</div>';
    return `<div class="rqruns">${runs.slice().reverse().map(x => `<div class="rqrun">
      <div><b>${esc(kindName(x.kind))}</b> ${statePill(x.state === 'succeeded' ? 'ready' : (x.state === 'failed' || x.state === 'cancelled' ? 'failed' : 'grounding'))}
        <span class="muted">${esc(when(x.at))}</span></div>
      <div class="rm">任务 ${esc(x.taskId)} · 成本 ${x.costUsd == null ? '未上报' : '$' + Number(x.costUsd).toFixed(4)}
        · token ${x.tokensIn == null && x.tokensOut == null ? '未上报' : `${x.tokensIn == null ? '未上报' : x.tokensIn} / ${x.tokensOut == null ? '未上报' : x.tokensOut}`}</div>
      ${x.error ? `<div class="badbox">${esc(x.error)}</div>` : ''}
    </div>`).join('')}</div>`;
  }

  function kindName(k) {
    if (!k) return '调研';
    if (k.startsWith('answer:')) return '查证 · ' + k.slice(7);
    return '调研';
  }

  function paintConfirm(r) {
    const s = r.summary || {};
    const open = Number(s.customerOpen) || 0;
    const invalid = Number(s.invalid) || 0;
    const infer = Number(s.infer) || 0;
    const need = invalid + infer;
    if (r.state === 'ready') {
      return `<div class="rqconfirm ok"><div><b>已确认可实施</b> <span class="muted">${esc(when(r.confirmedAt))}。再跑一次调研会作废这次确认。</span></div></div>`;
    }
    return `<div class="rqconfirm" id="rqConfirmBox">
      <div class="rqcl">
        ${open ? `<div class="rqblock">还有 ${open} 个只能问客户的问题没答，不能确认。</div>` : ''}
        ${need ? `<div class="rqblock warn">有 ${invalid} 条证据对不上、${infer} 条只是推断。</div>
          <label class="rqchk"><input type="checkbox" id="rqAccept"> 我逐条看过，接受带着这些不确定项确认（它们会留在卡片上）</label>`
        : '<div class="okbox">证据全部核对通过，客户口径也已答复。</div>'}
      </div>
      <button class="primary" id="rqConfirm" ${(open || need) ? 'disabled' : ''}>确认可实施</button>
    </div>`;
  }

  function paintConfirmBox() {
    const host = document.querySelector('#reqMain');
    const acc = host.querySelector('#rqAccept');
    const btn = host.querySelector('#rqConfirm');
    const open = Number((cur && cur.summary && cur.summary.customerOpen) || 0);
    if (acc && btn) btn.disabled = !acc.checked || open > 0;
  }

  // ------------------------------------------------------------ 动作

  function openNew() {
    const host = document.querySelector('#v-req');
    loadWorkspaces(false).then(() => {
      const sel = host.querySelector('#rqWs');
      const rows = (workspaces || []).filter(w => !w.hidden);
      const want = wsChoice || selWs || (rows[0] && rows[0].path) || '';
      sel.innerHTML = rows.length
        ? rows.map(w => `<option value="${esc(w.path)}">${esc(w.name)}${w.git ? ' · git' : ''}</option>`).join('')
        : '<option value="">（没有登记过工作区）</option>';
      if (want) sel.value = want;
      wsChoice = sel.value;
    });
    host.querySelector('#rqErr').textContent = '';
    host.querySelector('#rqTitle').value = '';
    host.querySelector('#rqSource').value = '';
    host.querySelector('#rqRaw').value = '';
    host.querySelector('#rqDocIn').value = '';
    host.querySelector('#rqDocMsg').textContent = '支持 txt/md/csv/html、Word（doc/docx）、PDF；扫描件 PDF 提不出文字';
    host.querySelector('#rqDocMsg').removeAttribute('title');
    paintRawCount();
    showModal(host.querySelector('#reqNewModal'));
    setTimeout(() => host.querySelector('#rqRaw').focus(), 30);
  }

  // 原文长度恒显：上限从后端来（/api/req 的 rawMax），前端不另抄一份。
  function paintRawCount() {
    const host = document.querySelector('#v-req');
    const ta = host && host.querySelector('#rqRaw');
    const el = host && host.querySelector('#rqRawCount');
    if (!ta || !el) return;
    const max = Number(window.__rqRawMax || 40000);
    const n = ta.value.length;
    el.textContent = `${n} / ${max} 字`;
    el.className = n > max ? 'over' : 'muted';
  }

  function kindLabel(k) {
    return ({ docx: 'Word', doc: 'Word(97-2003)', pdf: 'PDF', html: 'HTML', text: '文本' })[k] || k || '文本';
  }

  /** 从文件导入：文件字节直传后端抽取（不分段、后端不落盘），抽出文字放进原文框，可继续删改。 */
  async function importDoc(file) {
    const host = document.querySelector('#v-req');
    const inp = host.querySelector('#rqDocIn');
    const msg = host.querySelector('#rqDocMsg');
    if (!file) return;
    if (file.size > 25 * 1024 * 1024) {
      inp.value = '';
      msg.textContent = `这份文件 ${Math.round(file.size / 1024 / 1024)}MB，超过 25MB 上限：请拆小或另存一份再传`;
      return;
    }
    msg.removeAttribute('title');
    msg.textContent = `正在读 ${file.name}…`;
    let r;
    try {
      const resp = await fetch(hubUrl('/api/req/extract?name=' + encodeURIComponent(file.name)), {
        method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body: file,
      });
      r = await resp.json();
    } catch (e) {
      inp.value = '';
      msg.textContent = '导入失败：' + e.message;
      return;
    }
    inp.value = '';
    if (!r || r.ok === false) {
      msg.textContent = '导入失败：' + ((r && r.error) || '接口没回话');
      return;
    }
    if (r.rawMax) window.__rqRawMax = r.rawMax;
    const ta = host.querySelector('#rqRaw');
    const text = r.text || '';
    if (ta.value.trim()) {
      ta.value = ta.value.replace(/\s+$/, '') + '\n\n【来自 ' + file.name + '】\n' + text;
      msg.textContent = `已读入 ${file.name}（${r.chars} 字，${kindLabel(r.kind)}），追加在原文末尾`;
    } else {
      ta.value = text;
      msg.textContent = `已读入 ${file.name}：${r.chars} 字（${kindLabel(r.kind)}）`;
    }
    if (r.note) msg.setAttribute('title', r.note);
    const title = host.querySelector('#rqTitle');
    if (!title.value.trim()) title.value = file.name.replace(/\.[^.]+$/, '').slice(0, 40);
    const source = host.querySelector('#rqSource');
    if (!source.value.trim()) source.value = '文件：' + file.name;
    paintRawCount();
    ta.focus();
  }

  async function createReq() {
    const host = document.querySelector('#v-req');
    const err = host.querySelector('#rqErr');
    err.textContent = '';
    const body = {
      workspace: host.querySelector('#rqWs').value,
      title: host.querySelector('#rqTitle').value.trim(),
      source: host.querySelector('#rqSource').value.trim(),
      raw: host.querySelector('#rqRaw').value,
    };
    if (!body.workspace) { err.textContent = '先选一个工作区：没有工程目录就没有系统事实可对。'; return; }
    if (!body.raw.trim()) { err.textContent = '需求原文不能为空。'; return; }
    const max = Number(window.__rqRawMax || 40000);
    if (body.raw.length > max) {
      err.textContent = `原文 ${body.raw.length} 字，超过 ${max} 字上限：请删掉与这次需求无关的段落，或拆成两条需求。`;
      return;
    }
    const btn = host.querySelector('#rqCreate');
    btn.disabled = true;
    let r;
    try { r = await jpost('/api/req', body); }
    catch (e) { err.textContent = '建需求失败：' + e.message; btn.disabled = false; return; }
    btn.disabled = false;
    if (r.error) { err.textContent = r.error; return; }
    hideModal(host.querySelector('#reqNewModal'));
    curId = r.id; tab = 'card';
    await loadList();
    await loadDetail(curId);
    ahSay('需求已建好。先看一眼原文，再点「发起调研」——它会开一条只读会话去核对系统。', true);
  }

  // 详情动过之后左栏必须同步：不然确认完了左栏还写「待确认」，就是端出陈旧的东西。
  function syncListEntry(r) {
    const it = list.find(x => x.id === r.id);
    if (!it) return;
    it.state = r.state; it.summary = r.summary; it.card = !!r.card;
    it.updatedAt = r.updatedAt; it.title = r.title;
  }

  /** 发起/重新调研前先让人选通道与模型：默认带出这条需求会话现有的绑定，留空＝自动/默认。 */
  async function openGround() {
    const host = document.querySelector('#v-req');
    if (!cur) return;
    const busy = cur.task && !['succeeded', 'failed', 'cancelled'].includes(cur.task.state);
    if (busy) { ahSay('上一次调研/查证还没跑完，等它收口再发起'); return; }
    host.querySelector('#rqGErr').textContent = '';
    host.querySelector('#rqGTitle').textContent = cur.card ? '重新调研' : '发起调研';
    showModal(host.querySelector('#rqGroundModal'));
    if (!(typeof agents !== 'undefined' && agents.length) && typeof refreshHeader === 'function') {
      try { await refreshHeader(); } catch (e) { /* 名单取不到就只剩自动路由，不算死路 */ }
    }
    const sel = host.querySelector('#rqGAgent');
    if (typeof agentOptions === 'function') agentOptions(sel, cur.sessionAgent || '');
    else sel.innerHTML = '<option value="">（平台自动路由）</option>';
    const md = host.querySelector('#rqGModel');
    md.innerHTML = '<option value="">（通道默认）</option>';
    md.disabled = true;
    if (typeof fillModelSelect === 'function') {
      fillModelSelect('#rqGModel', sel.value || '', cur.sessionModel || '', '#rqGModelHint', true);
    }
    if (cur.sessionFanout) {
      host.querySelector('#rqGErr').textContent = '这条需求会话开着赛马：点名 Agent 会被拒，先到会话里取消赛马再选。';
    }
  }

  async function startGround() {
    const host = document.querySelector('#v-req');
    const err = host.querySelector('#rqGErr');
    const btn = host.querySelector('#rqGo');
    err.textContent = '';
    const sel = host.querySelector('#rqGAgent');
    const md = host.querySelector('#rqGModel');
    const body = { agent: sel.value || '' };
    // 模型名单还没读回来时下拉是禁用态：这一栏当作「不指定」，别把会话原绑的模型顺手清掉。
    if (!md.disabled) body.model = md.value || '';
    btn.disabled = true;
    stopPoll();
    const r = await post(`/api/req/${curId}/ground`, body);
    btn.disabled = false;
    if (!r || r.error) { err.textContent = (r && r.error) || '接口没回话'; return; }
    hideModal(host.querySelector('#rqGroundModal'));
    cur = r; syncListEntry(r); paintMain(); paintList();
    loadDetail(curId);
  }

  async function probe(qid) {
    stopPoll();
    const r = await post(`/api/req/${curId}/probe`, { qid });
    if (r.error) { ahSay('查证没发出去：' + r.error); return; }
    cur = r; syncListEntry(r); paintMain(); paintList();
    loadDetail(curId);
  }

  async function saveAnswer(qid) {
    const host = document.querySelector('#reqMain');
    const ta = host.querySelector(`textarea[data-qta="${CSS.escape(qid)}"]`);
    const text = ta ? ta.value : (drafts.get(qid) || '');
    const r = await post(`/api/req/${curId}/answer`, { qid, answer: text });
    if (r.error) { ahSay('保存答复失败：' + r.error); return; }
    drafts.delete(qid);
    cur = r; syncListEntry(r);
    paintMain(); paintList();
  }

  async function confirmReq() {
    const host = document.querySelector('#reqMain');
    const acc = host.querySelector('#rqAccept');
    const r = await post(`/api/req/${curId}/confirm`, { acceptInferences: !!(acc && acc.checked) });
    if (r.error) { ahSay('还不能确认：' + r.error); return; }
    cur = r; syncListEntry(r); paintMain(); paintList();
    ahSay('已确认可实施。这张卡现在带着证据、验收标准和已答复的客户口径，可以交给开发/下一阶段。', true);
  }

  async function post(url, body) {
    try { return await jpost(url, body); }
    catch (e) { return { ok: false, error: e.message }; }
  }

  window.AgentHubViews = window.AgentHubViews || {};
  window.AgentHubViews.req = { enter };
})();
