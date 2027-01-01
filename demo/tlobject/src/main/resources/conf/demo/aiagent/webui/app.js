/* AI Agent Web 前端 — 原生 JS，零依赖 */
'use strict';

// ======================== 状态 ========================
const state = {
  userId: null,
  sessionId: localStorage.getItem('tlweb_session') || null,  // 当前显示会话（含义不变）
  streamEnabled: true,
  events: null,          // EventSource
  sessions: Object.create(null),   // sessionId -> 每会话视图（box/uploads/busy/abort/unread/tasks/draft）
                                   // 无原型：sessionId 用户可控（"__proto__"/"constructor" 会命中原型链 → curBox() 拿到坏值）
  currentBox: null,      // 当前会话的 DOM 盒子（挂到 #msgList 上的唯一内容盒子）
  drawer: null,          // 任务详情抽屉当前展示的任务 {tid, sid}；null=未打开
  autoRun: false,        // 当前会话的自动运行（通配授权）状态，由 refreshAutoState 同步
  profile: null,         // 当前用户资料（昵称/头像/角色）；登录或 /api/session 返回
  csrfToken: null,       // 会话级 CSRF token（登录 / /api/session 返回；状态变更请求随 X-CSRF-Token 发送）
  allowRegister: true,   // /api/session 返回；false=管理员关闭了自助注册（登录页隐藏注册页签）
  registerNeedApproval: false,  // 注册后需管理员审核（注册页签展示提示，注册成功不自动登录）
  loginCaptcha: false,   // /api/session 返回；true=登录/注册需要图片验证码
  isAdmin: false,        // 当前登录用户是否管理员（/api/session 返回）
  userPersonalization: false,  // 用户个性化工具集是否开启（/api/session + personalizationPolicy）
  pendingAbandonSessionId: null,  // 断点弹框「放弃/丢弃」目标会话（pending_approval 或普通 checkpoint，见 promptCheckpoint）
  pendingAbandonIsApproval: false // 目标断点是否待批：true=abandonApproval（撤销审批），false=discardCheckpoint（仅丢弃断点）
};

// ======================== 每会话视图（状态分片） ========================
// 每会话一个独立 box：脱离 DOM 仍可写入（后台会话的流不丢），切回时挂上即可
function viewOf(sid) {
  if (!state.sessions[sid]) {
    const box = document.createElement('div');
    // 布局类不能少：box 是 #msgList（flex 列）的唯一 item，少了它 .msg 的
    // align-self/max-width/gap 全部失效（气泡左对齐、满宽、无间距）
    box.className = 'msg-box';
    state.sessions[sid] = {
      box: box,
      uploads: [],           // 已上传文件名（本会话草稿区，切会话各带各的）
      busy: false, abort: null, attach: null, dirty: false, unread: 0, tasks: {}, draft: '',
      kicked: false,         // 被其他设备接管 → 本会话禁输入（切回来也不解锁；点「接管」夺回后清除）
      canSend: true,         // 当前登录是否有发送权（continue 返回；false=只读，接管后置 true）
      todo: null,            // 最近一次任务清单事件（todo 技能推送；null=无清单 → 清单条隐藏）
      todoExpanded: false,   // 清单条展开态（按会话记忆，切回来保持）
      workflowResuming: false // 工作流断点恢复中：放行进度渲染、禁用发送（与 busy 分离，不显示停止）
    };
  }
  return state.sessions[sid];
}
function curBox() { return viewOf(state.sessionId).box; }
/** 切到目标会话视图：暂存草稿 → 摘旧 box → 挂新 box → 恢复草稿/忙碌态 */
function switchSessionView(sid) {
  if (!sid) return;
  const prev = state.sessionId;
  if (prev && state.sessions[prev]) {
    state.sessions[prev].draft = $('#chatInput').value;
  }
  // 摘旧 box 不依赖 prev：换用户登录等场景 sessionId 可能已清空而 box 仍挂在 #msgList 上
  if (state.currentBox && state.currentBox.parentNode)
    state.currentBox.parentNode.removeChild(state.currentBox);
  state.sessionId = sid;
  localStorage.setItem('tlweb_session', sid);
  $('#sessionId').value = sid;
  updateSessionTitleHeader();   // 顶栏显示名称（列表数据未到时回落「新会话」，renderSessionList 会再刷）
  const v = viewOf(sid);
  v.unread = 0;
  state.currentBox = v.box;
  const ml = $('#msgList');
  ml.appendChild(v.box);
  ml.scrollTop = ml.scrollHeight;   // 切回会话直接停在最新消息处
  $('#chatInput').value = v.draft || '';
  // 被接管的会话保持禁输入（旧版无条件启用 → 切回被接管会话仍可输入）；点「接管」后由 claimSession 清除
  $('#chatInput').disabled = !!v.kicked;
  applySendState(v);      // 发送/插话按钮可用性（kicked / canSend）
  setBusy(v.busy);
  renderUploadBar();                // 附件条随会话切换（各会话草稿区附件独立）
  renderTodoBar();                  // 任务清单条同理（各会话各看各的清单/展开态）
  renderSessionList();   // P11 已实现该函数（函数声明，hoisting 保证可用），原 typeof 守卫恒真故直接调用
  reportCurrentSession();
  // 自动运行态随会话走（通配授权按会话隔离）：收口在这里，覆盖全部切会话路径——
  // newSession / 手输 #sessionId / resumeCheckpoint / continueSession / switchSession / 登录。
  // 此前只在 continueSession/switchSession 两处刷，newSession 等路径漏刷 → 新会话误显示 🔓。
  // 函数声明 hoisting 保证本调用先于定义可用；内部有 sid 空守卫与"切走则丢弃迟到响应"守卫
  refreshAutoState();
}
/** 清空某会话内容（新会话/清除上下文用） */
function clearSessionBox(sid) {
  clearWorkflowProgress(sid);   // 面板随内容一起清，避免留下已脱离 DOM 的引用
  clearPlanPanels(sid);
  const v = viewOf(sid);
  v.box.innerHTML = '';
  v.currentHolder = null;
}

// ======================== 基础工具 ========================
const $ = sel => document.querySelector(sel);

function esc(s) {
  return String(s == null ? '' : s)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
}
function fmtTs(ms) {
  if (!ms) return '未知';
  const d = new Date(ms);
  return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' +
         String(d.getDate()).padStart(2, '0') + ' ' +
         String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0');
}
/** 相对时间：刚刚 / N 分钟前 / N 小时前 / N 天前；时间戳缺失/非法 → 未知时间（勿冒充"刚刚"） */
function fmtAgo(ts) {
  const n = Number(ts) || 0;
  if (!n) return '未知时间';
  const s = Math.max(0, Math.floor((Date.now() - n) / 1000));
  if (s < 60) return '刚刚';
  if (s < 3600) return Math.floor(s / 60) + ' 分钟前';
  if (s < 86400) return Math.floor(s / 3600) + ' 小时前';
  return Math.floor(s / 86400) + ' 天前';
}
function toast(msg, kind, opts) {
  const box = $('#toastBox');
  const t = document.createElement('div');
  t.className = 'toast ' + (kind || 'info');
  if (opts && opts.center) t.classList.add('toast-center');   // 屏幕正中央（重要但无需打断操作的提示）
  t.textContent = msg;
  box.appendChild(t);
  setTimeout(() => t.remove(), 4000);
}
function showView(name) {
  $('#loginView').classList.toggle('hidden', name !== 'login');
  $('#chatView').classList.toggle('hidden', name !== 'chat');
}
function renderResult(r, container) {
  container.innerHTML = '';
  if (!r.success) {
    container.innerHTML = '<div class="fail-msg">✗ ' + esc(r.error || r.message || '失败') + '</div>';
    return;
  }
  if (r.message) container.innerHTML = '<div class="ok-msg">✓ ' + esc(r.message) + '</div>';
  return r.data;
}
function renderPre(container, lines) {
  container.innerHTML = '<pre class="out">' + esc(Array.isArray(lines) ? lines.join('\n') : String(lines == null ? '' : lines)) + '</pre>';
}
// ======================== 报告正文（极简 markdown 渲染） ========================
// 只覆盖报告用到的语法：标题 / 列表 / 表格 / 加粗。
// 所有内容先 esc() 再拼——用例名与 LLM 裁判理由都是外部输入，不能当 HTML 用。
function mdEl(tag, text, cls) {
  const el = document.createElement(tag);
  if (cls) el.className = cls;
  el.innerHTML = esc(text).replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>');
  return el;
}
function renderMarkdown(container, md) {
  container.innerHTML = '';
  if (!md) { container.innerHTML = '<div class="empty">（报告为空）</div>'; return; }
  const lines = String(md).split('\n');
  const splitCells = row => row.trim().replace(/^\||\|$/g, '').split('|')
      .map(s => s.trim().replace(/\\\|/g, '|'));
  let i = 0;
  while (i < lines.length) {
    const line = lines[i].trim();
    if (!line) { i++; continue; }
    // 连续的 | 行 = 一张表（第二行是 |---|---| 分隔行，跳过）
    if (line.startsWith('|')) {
      const block = [];
      while (i < lines.length && lines[i].trim().startsWith('|')) { block.push(lines[i]); i++; }
      const headers = splitCells(block[0]);
      const body = block.slice(1).filter(r => !/^\|[\s\-:|]+\|$/.test(r.trim()));
      const rows = body.map(r => {
        const cells = splitCells(r);
        const o = {};
        headers.forEach((h, k) => { o['c' + k] = cells[k] || ''; });
        return o;
      });
      const tableBox = document.createElement('div');
      renderTable(tableBox, headers.map((h, k) => ['c' + k, h]), rows);
      container.appendChild(tableBox);
      continue;
    }
    if (line.startsWith('### ')) { container.appendChild(mdEl('h5', line.slice(4))); i++; continue; }
    if (line.startsWith('## ')) { container.appendChild(mdEl('h4', line.slice(3))); i++; continue; }
    if (line.startsWith('# ')) { container.appendChild(mdEl('h3', line.slice(2))); i++; continue; }
    if (line.startsWith('- ')) { container.appendChild(mdEl('div', '• ' + line.slice(2), 'md-li')); i++; continue; }
    container.appendChild(mdEl('div', line, 'md-p'));
    i++;
  }
}
/* ===== 聊天终答 Markdown =====
 * 与报告用的 renderMarkdown 分开：聊天需要更多语法，且统一"先 esc 再格式化"，
 * 不解析任何裸 HTML；链接只放行 http/https，避免 javascript:/data: 注入。
 * 流式期间不调用（纯文本展示），收尾时一次性渲染，未闭合语法不会中途变形。 */
function mdInline(text) {
  // 入参先转义；再按反引号切片，代码片段内不再做加粗/链接
  const src = esc(String(text == null ? '' : text));
  let out = '';
  src.split(/(`[^`]*`)/g).forEach(part => {
    if (part.length >= 2 && part.startsWith('`') && part.endsWith('`')) {
      out += '<code>' + part.slice(1, -1) + '</code>';
      return;
    }
    let s = part;
    s = s.replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g,
        '<a href="$2" target="_blank" rel="noopener noreferrer">$1</a>');
    s = s.replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');
    s = s.replace(/(^|[^*])\*([^*\n]+)\*/g, '$1<em>$2</em>');
    out += s;
  });
  return out;
}
function splitMdRow(row) {
  return row.trim().replace(/^\||\|$/g, '').split('|')
      .map(s => s.trim().replace(/\\\|/g, '|'));
}
function renderChatMarkdown(md) {
  const lines = String(md == null ? '' : md).replace(/\r\n?/g, '\n').split('\n');
  let html = '';
  let i = 0;
  while (i < lines.length) {
    const line = lines[i].trim();
    if (!line) { i++; continue; }
    // 围栏代码块（未闭合时把剩余部分当代码块；内容只 esc，不做行内格式）
    let m = line.match(/^```([A-Za-z0-9_-]*)\s*$/);
    if (m) {
      const lang = m[1] || '';
      i++;
      const buf = [];
      while (i < lines.length && !/^```\s*$/.test(lines[i].trim())) { buf.push(lines[i]); i++; }
      if (i < lines.length) i++;
      html += '<pre><code' + (lang ? ' class="language-' + lang + '"' : '') + '>'
          + esc(buf.join('\n')) + '</code></pre>';
      continue;
    }
    // 表格：当前行以 | 开头且下一行是 |---| 分隔行
    if (line.startsWith('|') && i + 1 < lines.length
        && /^\|[\s\-:|]+\|$/.test(lines[i + 1].trim())) {
      const header = splitMdRow(line);
      const rows = [];
      i += 2;
      while (i < lines.length && lines[i].trim().startsWith('|')) {
        rows.push(splitMdRow(lines[i].trim()));
        i++;
      }
      html += '<div class="md-table-wrap"><table><thead><tr>'
          + header.map(c => '<th>' + mdInline(c) + '</th>').join('')
          + '</tr></thead><tbody>'
          + rows.map(r => '<tr>' + r.map(c => '<td>' + mdInline(c) + '</td>').join('') + '</tr>').join('')
          + '</tbody></table></div>';
      continue;
    }
    m = line.match(/^(#{1,6})\s+(.*)$/);
    if (m) {
      const lv = m[1].length;
      html += '<h' + lv + '>' + mdInline(m[2]) + '</h' + lv + '>';
      i++; continue;
    }
    if (/^(-{3,}|\*{3,}|_{3,})$/.test(line)) { html += '<hr>'; i++; continue; }
    if (line.startsWith('>')) {
      const buf = [];
      while (i < lines.length && lines[i].trim().startsWith('>')) {
        buf.push(lines[i].trim().replace(/^>\s?/, ''));
        i++;
      }
      html += '<blockquote>' + buf.map(mdInline).join('<br>') + '</blockquote>';
      continue;
    }
    if (/^[-*+]\s+/.test(line)) {
      const items = [];
      while (i < lines.length && /^[-*+]\s+/.test(lines[i].trim())) {
        items.push(lines[i].trim().replace(/^[-*+]\s+/, ''));
        i++;
      }
      html += '<ul>' + items.map(x => '<li>' + mdInline(x) + '</li>').join('') + '</ul>';
      continue;
    }
    if (/^\d+[.)]\s+/.test(line)) {
      const items = [];
      while (i < lines.length && /^\d+[.)]\s+/.test(lines[i].trim())) {
        items.push(lines[i].trim().replace(/^\d+[.)]\s+/, ''));
        i++;
      }
      html += '<ol>' + items.map(x => '<li>' + mdInline(x) + '</li>').join('') + '</ol>';
      continue;
    }
    // 段落：吃到空行或下一个块起始行为止（行内换行保留为 <br>）
    const buf = [];
    while (i < lines.length) {
      const cur = lines[i].trim();
      if (!cur) break;
      if (/^```[A-Za-z0-9_-]*\s*$/.test(cur) || /^#{1,6}\s+/.test(cur)
          || /^[-*+]\s+/.test(cur) || /^\d+[.)]\s+/.test(cur)
          || cur.startsWith('>') || /^(-{3,}|\*{3,}|_{3,})$/.test(cur)) break;
      if (cur.startsWith('|') && i + 1 < lines.length
          && /^\|[\s\-:|]+\|$/.test(lines[i + 1].trim())) break;
      buf.push(cur);
      i++;
    }
    html += '<p>' + buf.map(mdInline).join('<br>') + '</p>';
  }
  return html;
}
/** 把报告正文渲染到 box 末尾（有就显示；接口没带就算了） */
function appendReport(box, d) {
  if (!d || !d.reportMarkdown) return;
  const wrap = document.createElement('div');
  wrap.className = 'md-box';
  box.appendChild(wrap);
  renderMarkdown(wrap, d.reportMarkdown);
}
function renderCell(v) {
  // 支持 {text, sub} 复合单元（如「名称 + 家族名」两行），其余按纯文本转义
  if (v && typeof v === 'object' && !Array.isArray(v)) {
    return esc(v.text == null ? '' : v.text)
        + (v.sub ? '<div class="cell-sub">' + esc(v.sub) + '</div>' : '');
  }
  return v == null ? '' : esc(v);
}
function renderTable(container, headers, rows, curKey) {
  container.innerHTML = '';
  if (!rows || rows.length === 0) {
    container.innerHTML = '<div class="empty">（无数据）</div>';
    return;
  }
  let h = '<table class="tbl"><tr>' + headers.map(x => '<th>' + esc(x[1]) + '</th>').join('') + '</tr>';
  rows.forEach(r => {
    const cur = curKey && r[curKey] === state.sessionId ? ' class="cur"' : '';
    h += '<tr' + cur + '>' + headers.map(x => '<td>' + renderCell(r[x[0]]) + '</td>').join('') + '</tr>';
  });
  container.innerHTML = h + '</table>';
}
function newSession() {
  // 幂等：当前就停在一个"从未发过消息的空白新会话"上时，不再生成新 ID——
  // 连点"新会话"原来会刷出一串悬空 ID（顶栏/localStorage 反复被覆盖，用户以为产生了很多会话）
  const cur = state.sessionId && state.sessions[state.sessionId];
  const isBlankNew = cur && !cur.busy && cur.box.childNodes.length === 0
      && !(lastSessionsData || []).some(x => x.sessionId === state.sessionId);
  if (isBlankNew) {
    $('#chatInput').focus();
    toast('已在新会话中（输入内容发送后才真正创建）', 'ok');
    return;
  }
  const sid = 'webchat_' + state.userId + '_' + Date.now();
  switchSessionView(sid);   // 新 sid 自然是全新空视图，无需清屏
  $('#chatInput').focus();  // 恢复输入（会话被接管时禁用了）并聚焦
  toast('已开新会话: ' + sid, 'ok');
}

// ======================== API ========================
async function apiJson(path, body) {
  const opt = { method: 'POST', headers: { 'Content-Type': 'application/json' } };
  if (state.csrfToken) opt.headers['X-CSRF-Token'] = state.csrfToken;
  if (body !== undefined) opt.body = JSON.stringify(body);
  const resp = await fetch(path, opt);
  let data = null;
  try { data = await resp.json(); } catch (e) { /* 非 JSON 响应 */ }
  if (resp.status === 401) {
    const msg = data && data.error ? data.error : '未登录';
    if (data && data.errorCode === 'account_disabled') {
      localStorage.removeItem('tlweb_userid');
      localStorage.removeItem('tlweb_session');
      localStorage.removeItem('tlweb_loginid');
    }
    showLogin();
    const err = $('#loginErr');
    if (err) {
      err.textContent = msg;
      err.classList.remove('hidden');
    }
    throw new Error(msg);
  }
  if (!resp.ok || data === null) {
    throw new Error(data && data.error ? data.error : ('HTTP ' + resp.status));
  }
  return data;
}

// ======================== 登录 ========================
function showLogin() {
  showView('login');
  closeWorkflowRuns();                                 // 登出/401：关工作流浮层并清轮询定时器
  dismissWorkflowApproval();                           // 审批浮层同理
  wfResumingThreadId = null;
  if (state.events) { state.events.close(); state.events = null; }
  state.drawer = null;                                 // 登出收起任务详情抽屉（否则残留并挡住登录页）
  $('#taskDrawer').classList.add('hidden');
  closeProfile();                                      // 函数声明 hoisting：定义在「个人资料」段
  setAuthMode('login');                                // 回到登录页签（上次停在注册页不能带过来）
  resetPasswordEyes();                                 // 密码框回到密文态（登出/401 后不残留明文显示）
  applyCaptchaPolicy();                                // 回到登录页时换一张验证码
}

/* ===== 密码框「眼睛」：点击切换明文/密文 =====
 * 登录页/注册页的密码输入框右侧按钮（chat.html、mobile.html 同构）。
 * 默认密文；显示时图标带斜杠、title/aria-label 变「隐藏密码」。 */
const PWD_EYE_ICON = '<svg viewBox="0 0 16 16" width="16" height="16" aria-hidden="true" focusable="false">'
    + '<path d="M1.6 8S3.9 4 8 4s6.4 4 6.4 4-2.3 4-6.4 4S1.6 8 1.6 8Z" fill="none" stroke="currentColor" stroke-width="1.3" stroke-linejoin="round"/>'
    + '<circle cx="8" cy="8" r="2" fill="none" stroke="currentColor" stroke-width="1.3"/></svg>';
const PWD_EYE_OFF_ICON = '<svg viewBox="0 0 16 16" width="16" height="16" aria-hidden="true" focusable="false">'
    + '<path d="M1.6 8S3.9 4 8 4s6.4 4 6.4 4-2.3 4-6.4 4S1.6 8 1.6 8Z" fill="none" stroke="currentColor" stroke-width="1.3" stroke-linejoin="round"/>'
    + '<circle cx="8" cy="8" r="2" fill="none" stroke="currentColor" stroke-width="1.3"/>'
    + '<path d="M3 13L13 3" stroke="currentColor" stroke-width="1.3" stroke-linecap="round"/></svg>';
function setPwdEyeState(btn, visible) {
  btn.innerHTML = visible ? PWD_EYE_OFF_ICON : PWD_EYE_ICON;
  const label = visible ? '隐藏密码' : '显示密码';
  btn.title = label;
  btn.setAttribute('aria-label', label);
}
function bindPasswordEyes() {
  document.querySelectorAll('.pwd-eye').forEach(btn => {
    const input = document.getElementById(btn.dataset.pwd);
    if (!input) return;
    setPwdEyeState(btn, false);
    btn.addEventListener('click', () => {
      const toVisible = input.type === 'password';
      input.type = toVisible ? 'text' : 'password';
      setPwdEyeState(btn, toVisible);
      input.focus();
      try { input.setSelectionRange(input.value.length, input.value.length); } catch (e) { /* 忽略 */ }
    });
  });
}
function resetPasswordEyes() {
  document.querySelectorAll('.pwd-eye').forEach(btn => {
    const input = document.getElementById(btn.dataset.pwd);
    if (input) input.type = 'password';
    setPwdEyeState(btn, false);
  });
}
async function initSession() {
  try {
    const r = await fetch('/api/session').then(x => x.json());
    state.allowRegister = r.allowRegister !== false;
    state.registerNeedApproval = !!r.registerNeedApproval;
    state.loginCaptcha = r.loginCaptcha === true;
    state.userPersonalization = r.userPersonalization === true;
    applyRegisterPolicy();
    // 验证码由 showLogin 统一刷新（登录页显示时），避免 init+showLogin 连发两次图请求造成码/图错位
    if (r.loggedIn) {
      state.userId = r.userId;
      state.profile = r.user || null;
      state.isAdmin = !!r.isAdmin;
      state.csrfToken = r.csrfToken || null;
      const prevUser = localStorage.getItem('tlweb_userid');
      const prevSid = localStorage.getItem('tlweb_session');
      // 刷新页面：同用户才恢复上次会话（公共设备切换用户时不把上一用户的会话ID带进来）
      state.sessionId = (prevUser === r.userId) ? prevSid : null;
      if (prevUser && prevUser !== r.userId) {
        localStorage.removeItem('tlweb_session');
      }
      state.loginId = localStorage.getItem('tlweb_loginid');
      enterChat();
    } else {
      showLogin();
    }
  } catch (e) {
    showLogin();
  }
}
let authMode = 'login';

/** 注册策略（/api/session 返回）：关闭注册时隐藏页签；需审核时在注册表单显示提示 */
function applyRegisterPolicy() {
  const allow = state.allowRegister !== false;
  const tab = $('#tabRegister');
  if (tab) tab.classList.toggle('hidden', !allow);
  const hint = $('#regApprovalHint');
  if (hint) hint.classList.toggle('hidden', !state.registerNeedApproval);
  if (!allow && authMode === 'register') setAuthMode('login');
}

/** 验证码策略（/api/session 返回）：关闭时不显示、不要求；开启时拉取新图 */
function applyCaptchaPolicy() {
  const row = $('#captchaRow');
  if (!row) return;
  row.classList.toggle('hidden', !state.loginCaptcha);
  if (state.loginCaptcha) refreshCaptcha();
}

/** 换一张验证码并清空输入（服务端失败即作废，必须换图） */
let captchaTimer = null;
function refreshCaptcha() {
  if (!state.loginCaptcha) return;
  const input = $('#loginCaptcha');
  if (input) input.value = '';
  // 50ms 合并连发（多个 401/初始化重叠）——并发请求会让「显示图」与「session 存码」错位
  clearTimeout(captchaTimer);
  captchaTimer = setTimeout(() => {
    const img = $('#captchaImg');
    if (img) img.src = '/api/captcha?t=' + Date.now();
  }, 50);
}

function setAuthMode(mode) {
  if (mode === 'register' && state.allowRegister === false) mode = 'login';   // 防御：隐藏页签不可进入
  authMode = mode;
  $('#tabLogin').classList.toggle('active', mode === 'login');
  $('#tabRegister').classList.toggle('active', mode === 'register');
  $('#registerFields').classList.toggle('hidden', mode !== 'register');
  $('#loginBtn').textContent = mode === 'register' ? '注 册' : '登 录';
  $('#loginErr').classList.add('hidden');
}

async function doLogin() {
  const userId = $('#loginUser').value.trim();
  const password = $('#loginPwd').value;
  if (!userId) { $('#loginErr').textContent = '请输入用户ID'; $('#loginErr').classList.remove('hidden'); return; }
  const captcha = state.loginCaptcha ? $('#loginCaptcha').value.trim() : '';
  if (state.loginCaptcha && !captcha) {
    $('#loginErr').textContent = '请输入验证码';
    $('#loginErr').classList.remove('hidden');
    return;
  }
  try {
    if (authMode === 'register') {
      const pwd2 = $('#loginPwd2').value;
      if (password !== pwd2) throw new Error('两次输入的密码不一致');
      const regBody = { userId, password, nickname: $('#regNickname').value.trim() };
      if (state.loginCaptcha) regBody.captcha = captcha;
      const reg = await apiJson('/api/register', regBody);
      if (!reg.success) throw new Error(reg.error || '注册失败');
      if (reg.pendingApproval) {
        // 需管理员审核：不自动登录（登录必然 pending_approval），停在登录页提示等待
        setAuthMode('login');   // 内部会清空 loginErr
        const err = $('#loginErr');
        err.textContent = '注册成功，账号正在等待管理员审核';
        err.classList.remove('hidden');
        refreshCaptcha();       // 注册已消费验证码，换新图供后续登录
        return;
      }
    }
    // 注册成功即切回登录页签再自动登录：自动登录失败时用户停在「登录」而非重复注册
    setAuthMode('login');
    const loginBody = { userId, password };
    if (state.loginCaptcha) loginBody.captcha = captcha;
    const r = await apiJson('/api/login', loginBody);
    state.userId = r.userId;
    state.profile = r;
    state.isAdmin = !!r.isAdmin;
    state.csrfToken = r.csrfToken || null;
    // 换用户登录：重置会话与上传状态，避免沿用上一用户的 sessionId / 文件名
    const prevUser = localStorage.getItem('tlweb_userid');
    const prevSid = localStorage.getItem('tlweb_session');
    if (prevUser !== userId) {
      state.sessionId = null;
      localStorage.removeItem('tlweb_session');
      renderUploadBar();
      renderTodoBar();
      state.sessions = Object.create(null);
      lastSessionsData = null;
      lastSessionsError = null;
    } else {
      state.sessionId = prevSid;
    }
    state.loginId = localStorage.getItem('tlweb_loginid');
    if (!state.loginId || prevUser !== userId) {
      state.loginId = 'login_' + userId + '_' + Date.now() + '_' + Math.random().toString(36).slice(2, 8);
      localStorage.setItem('tlweb_loginid', state.loginId);
    }
    localStorage.setItem('tlweb_userid', userId);
    $('#loginErr').classList.add('hidden');
    enterChat();
  } catch (e) {
    $('#loginErr').textContent = e.message;
    $('#loginErr').classList.remove('hidden');
    refreshCaptcha();   // 服务端校验失败即作废验证码，必须换图
  }
}
async function doLogout() {
  try { await apiJson('/api/logout', { loginId: state.loginId || '' }); } catch (e) { /* 忽略 */ }
  state.userId = null;
  state.loginId = null;
  state.csrfToken = null;
  localStorage.removeItem('tlweb_loginid');
  // 登出只退认证，保留会话（localStorage 的 tlweb_session/tlweb_userid）——
  // 重新登录同用户继续之前的会话；换用户由 doLogin 的 prevUser 比较重置
  showLogin();
}
async function enterChat() {
  if (!state.sessionId) newSession();
  renderUserTag();
  switchSessionView(state.sessionId);   // 挂载初始会话视图（登录/刷新）
  appendSysMsg('已登录：' + state.userId + '（管理命令在右侧面板）');
  showView('chat');
  openEvents();
  refreshInboxBadge();      // 登录即拉未读数（离线期间的任务结果会在消息箱提示）
  initPersonalizationUi();  // 查询个性化开关（开启时动态注入「我的工具」Tab）
  // 自动运行开关态不必在此显式刷：上面 switchSessionView 已收口（同 sid，重复发请求）
  await autoResumeLast();   // 先接续最近活跃会话并渲染历史
  promptCheckpoint();       // 再检测断点会话 → 弹窗提示（如命令行启动时的 ⚠ 提示）
  setTimeout(reportCurrentSession, 500);   // 会话恢复是异步的，等 autoResumeLast 落定后上报
}

function renderUserTag() {
  const name = (state.profile && state.profile.nickname) || state.userId || '';
  $('#userName').textContent = name;
  const avatar = state.profile && state.profile.avatar;
  const img = $('#userAvatar');
  const ini = $('#userInitial');
  if (avatar) {
    img.src = avatar;
    img.classList.remove('hidden');
    ini.classList.add('hidden');
  } else {
    img.removeAttribute('src');
    img.classList.add('hidden');
    const chars = Array.from(name.trim() || '?');
    ini.textContent = (chars[0] || '?').toUpperCase();
    ini.classList.remove('hidden');
  }
}

/** 登录后自动接续该用户最近活跃的会话（以最后消息时间 last_active 为准）。
 *  有则恢复上下文并渲染历史；无则提示新开始。
 *  注意：不以本浏览器 localStorage 的旧会话为准（那是"上次 webui 会话"，
 *  控制台等其他界面聊过后它已不是最新）——列表按 last_active 倒序，
 *  取第一条即最近活跃；若它恰好是自身（自身仍最新）行为与之前一致。 */
async function autoResumeLast() {
  try {
    const sessions = await loadSessions();
    // 取列表第一条 = 最近活跃会话（含自身）。
    // 不用 count/state 过滤——msg_count 可能被空轮覆盖为 0 导致误跳过；
    // 会话被删/换用户时（旧自身不在列表）同样自然落到第一条。
    let last = (sessions || []).find(s => s.sessionId);
    if (!last) {
      appendSysMsg('💡 暂无历史会话，直接输入消息即可（当前会话 ' + state.sessionId + '）');
      return;
    }
    const res = await continueSession(last.sessionId, true);   // 内部会清空并渲染历史
    if (res.ok && res.busy) {
      appendSysMsg('💡 已切到正在运行的会话（流式输出进行中，历史可在完成后刷新查看）');
    } else if (res.ok) {
      appendSysMsg('💡 已自动接续最近活跃会话（最后消息 ' + fmtTs(last.savedAt) + '），可在左侧会话栏切换其他历史会话');
    } else {
      appendSysMsg('💡 自动接续失败：' + (res.error || '未知原因') + '。已开始新会话 ' + state.sessionId + '（可在左侧会话栏选一个会话点「接管」）');
    }
  } catch (e) {
    appendSysMsg('💡 历史会话恢复失败（' + e.message + '），已开始新会话 ' + state.sessionId);
  }
}

// ======================== 聊天渲染 ========================
function appendSysMsg(text) {
  const d = document.createElement('div');
  d.className = 'msg system';
  d.textContent = text;
  curBox().appendChild(d);
  scrollChat();
}
/** box 可选：指定目标会话的盒子（后台会话的流式收尾用），缺省 = 当前视图。
 *  markdown=true 时助手正文按聊天 Markdown 渲染（历史回放/非流式终答用）。 */
function appendMsg(role, content, box, withLinks = true, markdown = false) {
  const d = document.createElement('div');
  d.className = 'msg ' + role;
  if (markdown && role === 'ai') {
    d.classList.add('md-rendered');
    const body = document.createElement('div');
    body.className = 'md-body';
    body.innerHTML = renderChatMarkdown(content);
    d.appendChild(body);
  } else {
    d.textContent = content == null ? '' : content;
  }
  if (role === 'ai' && withLinks) linkifyDownloads(d);
  (box || curBox()).appendChild(d);
  if (markdown && role === 'ai') attachActions(d);   // 气泡下方的操作条（复制…）
  scrollChat(box);
  return d;
}

/** 生成文件下载：助手文本里的 workspace 文件路径后面补一个「下载」链接。
 *  只匹配 D:\.../D:/... 或 workspace\.../workspace/... 且以常见文档扩展名结尾；
 *  服务端 /api/download 由 TLDownloadService 校验，只允许本用户 workspace。 */
const DL_PATH_RE = /(?<![A-Za-z0-9_./:\\-])((?:[A-Za-z]:[\\/]|workspace[\\/])[^\s"'<>，。；：、（）()]+?\.(?:html?|png|jpe?g|gif|webp|svg|pdf|docx?|xlsx?|pptx?|md|txt|csv|json|zip|rar|7z))(?=[\s"'`，。；：、（）()]|$)/gi;
function linkifyDownloads(el, skipPaths) {
  if (!el || el.dataset.dlLinked) return;
  el.dataset.dlLinked = '1';
  const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
  const nodes = [];
  while (walker.nextNode()) nodes.push(walker.currentNode);
  nodes.forEach(node => {
    const parent = node.parentNode;
    // 不处理已有链接/折叠的原始输出/代码块（代码里的路径不该变成下载入口）
    if (!parent || parent.closest('a, details, summary, pre, code')) return;
    const text = node.nodeValue || '';
    if (text.length < 8) return;
    DL_PATH_RE.lastIndex = 0;
    let m, last = 0, frag = null;
    while ((m = DL_PATH_RE.exec(text))) {
      // 已在下载框里的文件不再链行内链接（同一文件两处“下载”是重复入口）
      if (skipPaths instanceof Set && skipPaths.has(normPathKey(m[1]))) continue;
      if (!frag) frag = document.createDocumentFragment();
      if (m.index > last) frag.appendChild(document.createTextNode(text.slice(last, m.index)));
      const a = document.createElement('a');
      a.className = 'dl-link';
      a.href = '/api/download?path=' + encodeURIComponent(m[1]);
      a.setAttribute('download', '');
      a.title = m[1];
      a.textContent = '下载';
      frag.appendChild(a);
      last = m.index + m[1].length;
    }
    if (!frag) return;
    if (last < text.length) frag.appendChild(document.createTextNode(text.slice(last)));
    parent.replaceChild(frag, node);
  });
}

/** ===== AI 消息操作条（复制等） =====
 * 挂在 AI 气泡外面、气泡正下方的独立一行（左对齐）——功能按钮不混进模型回复正文，
 * 以后加别的功能（重新生成/导出…）往这一行加按钮即可。
 * 每条回复一个复制按钮：点击复制整条回复的纯文本，1.2s 内图标变 ✓。
 * 剪贴板：安全上下文（https/localhost）走 navigator.clipboard；
 * 局域网 http 没有该 API，回退 textarea + execCommand。 */
const MD_COPY_ICON = '<svg viewBox="0 0 16 16" width="14" height="14" aria-hidden="true" focusable="false">'
    + '<rect x="5.5" y="5.5" width="8.5" height="8.5" rx="1.5" fill="none" stroke="currentColor" stroke-width="1.4"/>'
    + '<path d="M10.5 3.2V3a1.5 1.5 0 0 0-1.5-1.5H3A1.5 1.5 0 0 0 1.5 3v6A1.5 1.5 0 0 0 3 10.5h.3" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round"/></svg>';
const MD_CHECK_ICON = '<svg viewBox="0 0 16 16" width="14" height="14" aria-hidden="true" focusable="false">'
    + '<path d="M3 8.5l3.2 3L13 4.5" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg>';

function attachActions(msgEl) {
  if (!msgEl) return;
  const body = msgEl.querySelector('.md-body');
  if (!body) return;
  let row = msgEl._actionsRow;
  if (!row) {
    row = document.createElement('div');
    row.className = 'msg-actions';
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'msg-copy-btn';
    btn.title = '复制本条回复';
    btn.setAttribute('aria-label', '复制本条回复');
    btn.innerHTML = MD_COPY_ICON;
    btn.addEventListener('click', ev => {
      ev.stopPropagation();
      const text = copyTextOf(body);
      if (!text) return;
      writeClipboard(text).then(ok => {
        if (!ok) { toast('复制失败：剪贴板不可用', 'err'); return; }
        btn.innerHTML = MD_CHECK_ICON;
        btn.classList.add('copied');
        btn.title = '已复制';
        clearTimeout(btn._copyTimer);
        btn._copyTimer = setTimeout(() => {
          btn.innerHTML = MD_COPY_ICON;
          btn.classList.remove('copied');
          btn.title = '复制本条回复';
        }, 1200);
      });
    });
    row.appendChild(btn);
    msgEl._actionsRow = row;
  }
  // 紧跟在本条消息（及其下载框）之后；消息被 keepAnswerLast 挪到末尾时操作条同步跟随
  let anchor = msgEl;
  while (anchor.nextElementSibling && anchor.nextElementSibling.classList.contains('dl-box')) {
    anchor = anchor.nextElementSibling;
  }
  if (anchor.nextElementSibling !== row) anchor.insertAdjacentElement('afterend', row);
}
/** 取回复的纯文本：克隆后剔除操作按钮，行内「下载」链接还原成原始文件路径（复制不该丢信息），
 *  挂到屏外真实布局里取 innerText——列表/换行/表格的换行语义才对。 */
function copyTextOf(block) {
  const clone = block.cloneNode(true);
  clone.querySelectorAll('.msg-copy-btn').forEach(n => n.remove());
  clone.querySelectorAll('a.dl-link').forEach(a => {
    let p = a.textContent || '';
    try { p = new URL(a.href, location.origin).searchParams.get('path') || p; } catch (e) { /* 保持原文 */ }
    a.replaceWith(p);
  });
  const holder = document.createElement('div');
  holder.style.cssText = 'position:fixed;left:-9999px;top:0;white-space:pre-wrap;';
  holder.appendChild(clone);
  document.body.appendChild(holder);
  const text = (clone.innerText || clone.textContent || '').trim();
  holder.remove();
  return text;
}
/** 写剪贴板：返回 Promise<boolean>。https/localhost 用异步 Clipboard API，其它回退 execCommand。 */
function writeClipboard(text) {
  if (navigator.clipboard && window.isSecureContext) {
    return navigator.clipboard.writeText(text).then(() => true, () => legacyCopyText(text));
  }
  return Promise.resolve(legacyCopyText(text));
}
function legacyCopyText(text) {
  const ta = document.createElement('textarea');
  ta.value = text;
  ta.setAttribute('readonly', '');
  ta.style.cssText = 'position:fixed;left:-9999px;top:0;opacity:0;';
  document.body.appendChild(ta);
  ta.select();
  let ok = false;
  try { ok = document.execCommand('copy'); } catch (e) { ok = false; }
  ta.remove();
  return ok;
}

/** 路径规范化键（Windows 路径大小写/斜杠不敏感；下载链接跳过集合用）。 */
function normPathKey(p) {
  return String(p || '').replace(/\\/g, '/').toLowerCase();
}

/** 答复下方的独立下载框（像工具进度框，但保留在聊天流里）。 */
function renderDownloadBox(afterEl, files) {
  if (!afterEl || !afterEl.parentNode || !files || !files.length) return;
  const box = document.createElement('div');
  box.className = 'dl-box';
  const head = document.createElement('div');
  head.className = 'dl-head';
  head.textContent = '生成文件（' + files.length + '） · 点击下载';
  box.appendChild(head);
  files.forEach(path => {
    const row = document.createElement('div');
    row.className = 'dl-row';
    const name = document.createElement('span');
    name.className = 'dl-name';
    name.textContent = String(path).split(/[\\/]/).pop();
    name.title = path;
    const a = document.createElement('a');
    a.href = '/api/download?path=' + encodeURIComponent(path);
    a.setAttribute('download', '');
    a.textContent = '下载';
    row.appendChild(name);
    row.appendChild(a);
    box.appendChild(row);
  });
  afterEl.parentNode.insertBefore(box, afterEl.nextSibling);
  scrollChat(afterEl.parentNode);
}
/** 双击原图：全屏 lightbox 查看，点击遮罩关闭（懒创建单例） */
function showLightbox(src) {
  let lb = document.getElementById('lightbox');
  if (!lb) {
    lb = document.createElement('div');
    lb.className = 'lightbox hidden';
    lb.innerHTML = '<img alt="原图">';
    lb.addEventListener('click', () => lb.classList.add('hidden'));
    document.body.appendChild(lb);
  }
  lb.querySelector('img').src = src;
  lb.classList.remove('hidden');
}
/** 渲染工具结果卡片：原始输出折叠（超长 base64 不刷屏）。
 *  页面截图不在聊天界面渲染（用户要求；agent 转发前已剥离 screenshot_base64，
 *  这里也不再从历史遗留 base64 提图）。
 *  box 可选：后台会话的流式工具卡片要落回它自己的盒子，缺省 = 当前视图 */
const TOOL_PROGRESS_TEXT = {
  starting: '运行中…', done: '完成', rejected: '已拒绝', pending: '等待审批',
  timeout: '超时', aborted: '已中断', error: '失败', skipped: '未执行', clarified: '需要澄清'
};
const TOOL_PROGRESS_ICON = {
  starting: '⚙', done: '✓', rejected: '✗', pending: '⏸',
  timeout: '✗', aborted: '⏹', error: '✗', skipped: '⏭', clarified: '❓'
};
const TOOL_PROGRESS_TERMINAL = new Set([
  'done', 'rejected', 'pending', 'timeout', 'aborted', 'error', 'skipped', 'clarified'
]);

/** 工具实时进度：按 executionId 分组、按 toolCallId upsert 的瞬时清单（不显示工具输出） */
function applyToolProgress(evt) {
  let sid = evt.sessionId;
  if (!sid) return;
  const knownSid = (s) => s === state.sessionId || !!(state.sessions && state.sessions[s]);
  // 派生业务会话（biz:<sid>）的进度：按 rootSessionId 归到人类会话视图
  if (!knownSid(sid) && evt.rootSessionId && knownSid(evt.rootSessionId)) sid = evt.rootSessionId;
  // 只渲染已知会话：当前会话或本标签页已打开的视图。不为侧栏/后台任务创建视图——
  // 否则空 box 里先塞进进度清单会让 switchSession 误判"已有内容"而跳过历史加载。
  const known = knownSid(sid);
  if (!known) return;
  const v = viewOf(sid);
  // 动态计划：节点派生会话的工具进度 → 归到对应子任务卡片的展开步骤（不进通用工具面板）
  if (v.planNodeSessions && evt.sessionId && v.planNodeSessions[evt.sessionId]) {
    if (applyPlanNodeToolProgress(v, evt)) return;
  }
  // 只渲染本标签页正在运行的会话：/stop 的迟到 aborted、其他标签页、后台注入轮都不重建清单。
  if (!v.box || !v.busy) return;

  let panel = v.toolProgressEl;
  if (!panel || !panel.parentNode) {   // 不能用 isConnected：后台会话 box 本来就脱离 DOM
    panel = document.createElement('div');
    panel.className = 'tool-progress';
    v.box.appendChild(panel);
    v.toolProgressEl = panel;
    panel._rows = {};
    panel._done = 0;
    panel._total = 0;
    panel._executionId = '';
  }
  if (panel._executionId !== (evt.executionId || '')) {
    panel._executionId = evt.executionId || '';
    panel.innerHTML = '';
    panel._rows = {};
    panel._done = 0;
    panel._total = evt.total || 0;
    const head = document.createElement('div');
    head.className = 'tp-head';
    panel.appendChild(head);
    panel._head = head;
  }
  panel._total = evt.total || panel._total || 0;

  const id = evt.toolCallId || ((evt.toolName || 'tool') + '_' + evt.index);
  let row = panel._rows[id];
  if (!row) {
    row = document.createElement('div');
    row.className = 'tp-row';
    panel.appendChild(row);
    panel._rows[id] = row;
    row._terminal = false;
  }
  const terminal = TOOL_PROGRESS_TERMINAL.has(evt.status);
  if (row._terminal && !terminal) return;   // 终态优先：迟到的 starting 不降级
  if (terminal && !row._terminal) { row._terminal = true; panel._done++; }

  const icon = TOOL_PROGRESS_ICON[evt.status] || '·';
  const text = TOOL_PROGRESS_TEXT[evt.status] || evt.status || '';
  const dur = evt.durationMs > 0
      ? (evt.durationMs >= 1000 ? (evt.durationMs / 1000).toFixed(1) + 's' : evt.durationMs + 'ms')
      : '';
  const msg = evt.message ? ' · ' + evt.message : '';
  row.className = 'tp-row ' + (terminal
      ? ((evt.status === 'done' || evt.status === 'skipped') ? 'tp-done' : 'tp-error')
      : 'tp-running');
  row.title = evt.toolName || 'tool';
  const toolLabel = evt.toolDisplayName || evt.toolName || 'tool';
  row.textContent = icon + ' ' + toolLabel + ' ' + text
      + (dur ? ' ' + dur : '') + msg;
  if (panel._head) panel._head.textContent = '工具执行 ' + panel._done + '/' + panel._total;
  scrollChat(v.box);
}

/** 对话结束（正常/错误/停止）时移除该会话的瞬时清单 */
function clearToolProgress(sid) {
  const v = state.sessions && state.sessions[sid];   // 不 viewOf：未知会话不凭空建视图
  if (v && v.toolProgressEl) {
    v.toolProgressEl.remove();
    v.toolProgressEl = null;
  }
}

// ======================== 工作流节点进度 ========================
const WORKFLOW_TERMINAL = new Set(['DONE', 'SKIPPED', 'TRUE', 'FALSE', 'INTERRUPTED', 'WORKFLOW_TIMEOUT']);
function isWorkflowTerminal(status) {
  if (!status) return false;
  return status.startsWith('FAILED:') || WORKFLOW_TERMINAL.has(status);
}
function workflowStatusText(status) {
  if (!status) return '';
  if (status.startsWith('RETRY:')) return '重试 ' + status.slice(6);
  if (status.startsWith('FAILED:')) {
    let s = status.slice(7);
    if (s === 'retry(exhausted)') s = '重试耗尽';
    return '失败' + (s ? '（' + s + '）' : '');
  }
  switch (status) {
    case 'RUNNING': return '运行中';
    case 'DONE': return '完成';
    case 'SKIPPED': return '跳过';
    case 'TRUE': return '条件 true';
    case 'FALSE': return '条件 false';
    case 'FALLBACK_READY': return '降级就绪';
    case 'INTERRUPTED': return '已中断';
    case 'WORKFLOW_TIMEOUT': return '超时';
    default: return status;
  }
}
function workflowStatusIcon(status) {
  if (!status) return '·';
  if (status.startsWith('RETRY:')) return '↻';
  if (status.startsWith('FAILED:')) return '✗';
  switch (status) {
    case 'RUNNING': return '⚙';
    case 'DONE': return '✓';
    case 'SKIPPED': return '⏭';
    case 'TRUE': case 'FALSE': return '◇';
    case 'FALLBACK_READY': return '⤵';
    case 'INTERRUPTED': return '⏹';
    case 'WORKFLOW_TIMEOUT': return '⏱';
    default: return '·';
  }
}
/**
 * 工作流节点进度：每个 runId 一个瞬时面板，节点行按 nodeId 原地更新。
 * 与工具进度分开，避免父子 executionId 交替清屏；只在这条链路 busy 的已知会话渲染。
 */
function applyWorkflowProgress(evt) {
  if (!evt) return;
  // dynamic_agent 层级计划/嵌入式计划：走截图式三块动态计划面板（任务清单/分工/运行状态行）
  if (evt.planId) { applyPlanWorkflowProgress(evt); return; }
  const isGroup = evt.source === 'group';
  const attempt = evt.attempt || 1;
  const known = s => s && (s === state.sessionId || !!(state.sessions && state.sessions[s]));
  // 工作流节点可能用合成会话（wf_nid:父sid）；rootSessionId 才是父会话时用它兜底
  const sid = known(evt.sessionId) ? evt.sessionId
      : (known(evt.rootSessionId) ? evt.rootSessionId : '');
  if (!sid) return;
  const v = viewOf(sid);
  // 工作流断点恢复时 busy 为 false（不是聊天轮）：用 workflowResuming 放行节点进度渲染
  if (!v.box || (!v.busy && !v.workflowResuming)) return;

  const runId = evt.runId || evt.workflowName || 'workflow';
  v.workflowPanels = v.workflowPanels || {};
  let panel = v.workflowPanels[runId];
  if (!panel || !panel.parentNode) {
    panel = document.createElement('div');
    panel.className = 'workflow-progress';
    panel._rows = {};
    panel._done = 0;
    panel._total = evt.totalNodes || 0;
    panel._wfStatus = '';
    panel._head = document.createElement('div');
    panel._head.className = 'tp-head';
    panel.appendChild(panel._head);
    // 插在本次助手气泡前（进程在结果上方）；没有 holder（后台/异常）就追加到末尾
    const holderEl = v.currentHolder && v.currentHolder.el;
    if (holderEl && holderEl.parentNode === v.box) v.box.insertBefore(panel, holderEl);
    else v.box.appendChild(panel);
    v.workflowPanels[runId] = panel;
  }
  if (evt.totalNodes) panel._total = evt.totalNodes;

  if (evt.nodeId === '_workflow' || (isGroup && evt.nodeId === '_group')) {
    panel._wfStatus = evt.status || '';
  } else {
    const nodeId = evt.nodeId || 'node';
    let row = panel._rows[nodeId];
    if (!row) {
      row = document.createElement('div');
      row.className = 'tp-row';
      panel.appendChild(row);
      panel._rows[nodeId] = row;
      row._terminal = false;
      row._attempt = 1;
    }
    if (attempt > (row._attempt || 1)) {
      if (row._terminal) {   // 重跑：允许终态行复位，计数回退
        row._terminal = false;
        panel._done = Math.max(0, (panel._done || 0) - 1);
      }
      row._attempt = attempt;
    }
    const terminal = isWorkflowTerminal(evt.status);
    if (!(row._terminal && !terminal)) {   // 终态优先：迟到的非终态不降级
      if (terminal && !row._terminal) { row._terminal = true; panel._done++; }
      const dur = evt.durationMs > 0
          ? (evt.durationMs >= 1000 ? (evt.durationMs / 1000).toFixed(1) + 's' : evt.durationMs + 'ms')
          : '';
      const error = evt.status && (evt.status.startsWith('FAILED:')
          || evt.status === 'INTERRUPTED' || evt.status === 'WORKFLOW_TIMEOUT');
      row.className = 'tp-row ' + (terminal ? (error ? 'tp-error' : 'tp-done') : 'tp-running');
      row.title = nodeId;
      const customNodeName = evt.nodeDisplayName && evt.nodeDisplayName !== nodeId
          ? evt.nodeDisplayName : '';
      const label = customNodeName
          ? customNodeName
          : ((isGroup && evt.nodeType === 'SUPERVISOR') ? '监理 ' + nodeId : nodeId);
      const statusText = (isGroup && evt.nodeType === 'SUPERVISOR' && evt.status === 'RUNNING')
          ? '审核中（第' + attempt + '轮）'
          : workflowStatusText(evt.status);
      const attemptText = (isGroup && attempt > 1
          && !(evt.nodeType === 'SUPERVISOR' && evt.status === 'RUNNING'))
          ? '（第' + attempt + '次）' : '';
      row.textContent = workflowStatusIcon(evt.status) + ' ' + label + ' '
          + statusText + (dur ? ' ' + dur : '') + attemptText;
    }
  }

  if (panel._head) {
    const rawHeadName = evt.groupName || evt.workflowName || 'workflow';
    const headName = evt.groupDisplayName || evt.workflowDisplayName || rawHeadName;
    let head = (isGroup ? '⇄ Agent 组 ' : '⇄ 工作流 ') + headName;
    if (panel._total > 0) head += ' · ' + panel._done + '/' + panel._total;
    const wfText = { DONE: '完成', PARTIAL: '部分完成', FAILED: '失败',
      INTERRUPTED: '已中断', WORKFLOW_TIMEOUT: '超时', CYCLE_DETECTED: '检测到环' }[panel._wfStatus];
    if (wfText) head += ' · ' + wfText;
    panel._head.textContent = head;
    panel._head.title = rawHeadName;
  }
  scrollChat(v.box);
}

/** 对话结束（正常/错误/停止）时移除该会话的全部工作流瞬时面板 */
function clearWorkflowProgress(sid) {
  const v = state.sessions && state.sessions[sid];
  if (!v || !v.workflowPanels) return;
  Object.values(v.workflowPanels).forEach(p => { if (p && p.parentNode) p.remove(); });
  v.workflowPanels = null;
}

// ======================== 动态计划面板（dynamic_agent：任务清单 / 分工 / 运行状态行） ========================
const PLAN_MARK = { pending: '○', running: '~', done: '✓', failed: '✗', skipped: '⊘' };
function planMarkClass(st) {
  if (st === 'done') return 'tk-x';
  if (st === 'running') return 'tk-prog';
  if (st === 'failed' || st === 'skipped') return 'tk-fail';
  return 'tk-pend';
}
function fmtPlanDur(ms) {
  ms = Math.max(0, Number(ms) || 0);
  const s = Math.floor(ms / 1000);
  if (s < 60) return s + '秒';
  const m = Math.floor(s / 60), r = s % 60;
  if (m < 60) return m + '分' + String(r).padStart(2, '0') + '秒';
  return Math.floor(m / 60) + '时' + String(m % 60).padStart(2, '0') + '分';
}
function clearPlanPanels(sid) {
  const v = state.sessions && state.sessions[sid];
  if (!v) return;
  if (v.planPanels) {
    Object.values(v.planPanels).forEach(p => {
      if (p) stopPlanTimer(p);
      if (p && p.el && p.el.parentNode) p.el.remove();
    });
  }
  v.planPanels = null;
  v.planNodeSessions = null;
}
function stopPlanTimer(panel) {
  if (panel && panel.timer) { clearInterval(panel.timer); panel.timer = null; }
}
function ensurePlanPanel(v, planId) {
  if (!v || !planId) return null;
  v.planPanels = v.planPanels || {};
  let panel = v.planPanels[planId];
  if (panel && panel.el) return panel;
  if (panel) stopPlanTimer(panel);
  const el = document.createElement('div');
  el.className = 'plan-panel';
  el.innerHTML =
      '<div class="plan-card plan-todo-card">'
    +   '<div class="plan-card-title">任务清单</div>'
    +   '<div class="plan-todo-list"></div>'
    + '</div>'
    + '<div class="plan-card plan-fen-card">'
    +   '<div class="plan-card-head plan-fen-head"><span class="plan-card-title-inline">分工</span>'
    +   '<span class="plan-fen-count"></span><span class="plan-collapse">▾</span></div>'
    +   '<div class="plan-fen-list"></div>'
    + '</div>'
    + '<div class="plan-status-row">'
    +   '<div class="plan-status-head"><span class="ps-dot">●</span><span class="ps-text"></span>'
    +   '<span class="plan-collapse">▾</span></div>'
    +   '<div class="plan-status-extra hidden"></div>'
    + '</div>';
  panel = {
    view: v, planId: planId, plan: null, planRevision: null,
    startedAt: Date.now(), wfStatus: '', status: 'active', terminal: false,
    leafState: {}, steps: {}, activeTool: {}, expanded: {}, todoExpanded: {},
    subplans: {}, itemById: {}, rootItems: [],
    todoCollapsed: false, fenCollapsed: false, statusCollapsed: true,
    el: el,
    todoListEl: el.querySelector('.plan-todo-list'),
    fenHeadEl: el.querySelector('.plan-fen-head'),
    fenCountEl: el.querySelector('.plan-fen-count'),
    fenListEl: el.querySelector('.plan-fen-list'),
    statusRowEl: el.querySelector('.plan-status-row'),
    statusHeadEl: el.querySelector('.plan-status-head'),
    psTextEl: el.querySelector('.ps-text'),
    statusExtraEl: el.querySelector('.plan-status-extra')
  };
  panel.fenHeadEl.onclick = () => { panel.fenCollapsed = !panel.fenCollapsed; renderPlanPanel(panel); };
  panel.statusHeadEl.onclick = () => { panel.statusCollapsed = !panel.statusCollapsed; renderPlanPanel(panel); };
  panel.todoListEl.onclick = (e) => {
    const row = e.target && e.target.closest ? e.target.closest('.plan-todo-item[data-expandable="1"]') : null;
    if (!row || !row.dataset.taskId) return;
    panel.todoExpanded[row.dataset.taskId] = !panel.todoExpanded[row.dataset.taskId];
    renderPlanPanel(panel);
  };
  panel.fenListEl.onclick = (e) => {
    const row = e.target && e.target.closest ? e.target.closest('.plan-leaf-row') : null;
    if (!row || !row.dataset.taskId) return;
    panel.expanded[row.dataset.taskId] = !panel.expanded[row.dataset.taskId];
    renderPlanPanel(panel);
  };
  // 插到当前助手气泡之前（与既有工作流面板同位置）；无 holder 追加末尾
  const holderEl = v.currentHolder && v.currentHolder.el;
  if (holderEl && holderEl.parentNode === v.box) v.box.insertBefore(el, holderEl);
  else v.box.appendChild(el);
  v.planPanels[planId] = panel;
  panel.timer = setInterval(() => { if (!panel.terminal) updatePlanStatusRow(panel); }, 1000);
  return panel;
}
function applyPlanTodoEvent(v, evt) {
  const plan = evt.plan;
  if (!plan || !plan.planId) return;
  const panel = ensurePlanPanel(v, plan.planId);
  if (!panel) return;
  panel.plan = plan;
  if (plan.revision != null) panel.planRevision = plan.revision;
  panel.status = plan.status || panel.status;
  const parentPlanId = plan.parentPlanId || evt.parentPlanId || '';
  const parentTaskId = plan.parentTaskId || evt.parentTaskId || '';
  const flat = [];
  const walk = (items) => (items || []).forEach(it => {
    if (!it) return;
    flat.push(it);
    if (it.children) walk(it.children);
  });
  walk(plan.items);
  flat.forEach(item => {
    panel.itemById[item.id] = item;
    if (item.kind === 'group') return;
    const cur = panel.leafState[item.id] || {};
    const next = Object.assign({}, cur, {
      status: item.status || cur.status || 'pending',
      title: item.title || cur.title || item.id,
      agentLabel: item.agentLabel || cur.agentLabel || ''
    });
    panel.leafState[item.id] = next;
  });
  panel.rootItems = plan.items || [];
  if (plan.status === 'done' || plan.status === 'failed' || plan.status === 'partial') {
    panel.terminal = true;
    stopPlanTimer(panel);
  }
  // 嵌套计划：挂到父任务卡片展开区的子计划块（双向链接；父面板后到时由父 todoEvent 补链）
  if (parentPlanId && parentTaskId) {
    panel.parentPlanId = parentPlanId;
    panel.parentTaskId = parentTaskId;
    const parent = v.planPanels && v.planPanels[parentPlanId];
    if (parent) {
      parent.subplans = parent.subplans || {};
      parent.subplans[parentTaskId] = plan.planId;
      parent.expanded[parentTaskId] = true;
      renderPlanPanel(parent);
    }
  }
  if (v.planPanels) {
    Object.values(v.planPanels).forEach(p => {
      if (!p || p === panel || !p.plan) return;
      const pp = p.plan.parentPlanId || '';
      if (pp === plan.planId && p.plan.parentTaskId) {
        panel.subplans = panel.subplans || {};
        panel.subplans[p.plan.parentTaskId] = p.plan.planId;
        panel.expanded[p.plan.parentTaskId] = true;
      }
    });
  }
  renderPlanPanel(panel);
}
function applyPlanWorkflowProgress(evt) {
  const known = s => s && (s === state.sessionId || !!(state.sessions && state.sessions[s]));
  const sid = known(evt.sessionId) ? evt.sessionId : (known(evt.rootSessionId) ? evt.rootSessionId : '');
  if (!sid) return;
  const v = viewOf(sid);
  if (!v.box) return;
  if (!v.busy && !v.workflowResuming && !(v.planPanels && v.planPanels[evt.planId])) return;
  const panel = ensurePlanPanel(v, evt.planId);
  if (!panel) return;
  if (evt.planRevision != null) {
    const rev = Number(evt.planRevision);
    if (panel.planRevision != null && rev < panel.planRevision) return;   // 迟到旧版本进度：忽略
    if (panel.planRevision == null) panel.planRevision = rev;
  }
  if (evt.nodeId === '_workflow') {
    panel.wfStatus = evt.status || '';
    if (['DONE', 'PARTIAL', 'INTERRUPTED', 'WORKFLOW_TIMEOUT', 'CYCLE_DETECTED',
         'FAILED', 'WORKFLOW_ERROR', 'WORKFLOW_TERMINAL'].includes(panel.wfStatus)) {
      panel.terminal = true;
      stopPlanTimer(panel);
    }
    renderPlanPanel(panel);
    return;
  }
  if (evt.taskId) {
    const ls = panel.leafState[evt.taskId] || {};
    const item = panel.itemById[evt.taskId];
    if (!ls.title) ls.title = (item && item.title) || evt.nodeDisplayName || evt.taskId;
    if (evt.agentLabel) ls.agentLabel = evt.agentLabel;
    const st = evt.status || '';
    if (st === 'RUNNING') {
      if (!ls.status || ls.status === 'pending') ls._startedAt = Date.now();
      ls.status = 'running';
    } else if (st.startsWith('FAILED') || st === 'INTERRUPTED' || st === 'WORKFLOW_TIMEOUT') {
      ls.status = 'failed';
      if (evt.durationMs) ls.durationMs = evt.durationMs;
    } else if (st === 'DONE') {
      ls.status = 'done';
      if (evt.durationMs) ls.durationMs = evt.durationMs;
    } else if (st === 'SKIPPED') {
      ls.status = 'skipped';
    } else if (st.startsWith('RETRY')) {
      ls.status = 'running';
    } else if (st === 'FALLBACK_READY') {
      ls.status = 'pending';
    }
    if (ls.status === 'done' || ls.status === 'failed' || ls.status === 'skipped') {
      if (panel.activeTool) delete panel.activeTool[evt.taskId];
    }
    panel.leafState[evt.taskId] = ls;
    if (evt.nodeSessionId) {
      v.planNodeSessions = v.planNodeSessions || {};
      v.planNodeSessions[evt.nodeSessionId] = { planId: evt.planId, taskId: evt.taskId };
    }
    syncTodoBarFromPlanProgress(v, panel);
  }
  renderPlanPanel(panel);
}
function applyPlanNodeToolProgress(v, evt) {
  const ref = v.planNodeSessions && v.planNodeSessions[evt.sessionId];
  if (!ref) return false;
  const panel = v.planPanels && v.planPanels[ref.planId];
  if (!panel) return false;
  const tid = ref.taskId;
  panel.steps = panel.steps || {};
  panel.steps[tid] = panel.steps[tid] || {};
  const key = evt.toolCallId || ((evt.toolName || 'tool') + '_' + (evt.index || 0));
  const prev = panel.steps[tid][key] || {};
  const name = evt.toolDisplayName || evt.toolName || prev.name || '工具';
  panel.steps[tid][key] = {
    name: name,
    status: evt.status || prev.status || '',
    durationMs: evt.durationMs || prev.durationMs || 0
  };
  panel.activeTool = panel.activeTool || {};
  if (evt.status === 'starting' || evt.status === 'running') {
    panel.activeTool[tid] = name;
  } else if (['done', 'error', 'timeout', 'aborted', 'skipped', 'rejected'].includes(evt.status)) {
    if (panel.activeTool[tid] === name) delete panel.activeTool[tid];
  }
  renderPlanPanel(panel);
  return true;
}
function collectPlanLeavesFromTree(items, out) {
  out = out || [];
  (items || []).forEach(it => {
    if (!it) return;
    if (it.kind === 'group') collectPlanLeavesFromTree(it.children, out);
    else out.push(it);
  });
  return out;
}
function planTodoItemsHtml(panel, items) {
  return (items || []).map(it => {
    if (!it) return '';
    const isGroup = it.kind === 'group';
    const ls = !isGroup ? (panel.leafState[it.id] || {}) : null;
    const status = ls && ls.status ? ls.status : (it.status || 'pending');
    const cnt = it.counts || {};
    const mark = isGroup
      ? (it.status === 'done' ? '✓' : (it.status === 'running' ? '~' : (it.status === 'failed' ? '✗' : '○')))
      : (PLAN_MARK[status] || '○');
    const expandable = !isGroup && (it.result || it.error);
    const expanded = expandable && !!(panel.todoExpanded && panel.todoExpanded[it.id]);
    let html = '<div class="plan-todo-item ' + planMarkClass(status) + (isGroup ? ' plan-todo-group' : '')
      + '" data-task-id="' + esc(it.id) + '"' + (expandable ? ' data-expandable="1"' : '') + '>'
      + '<span class="plan-mark">' + (expandable ? (expanded ? '▾ ' : '▸ ') : '') + esc(mark) + '</span>'
      + '<span class="plan-title">' + esc(it.title || it.id) + '</span>'
      + (isGroup ? ' <span class="plan-counts">(' + (cnt.done || 0) + '/' + (cnt.total || 0) + ')</span>' : '')
      + '</div>';
    if (isGroup) html += '<div class="plan-todo-children">' + planTodoItemsHtml(panel, it.children) + '</div>';
    if (expandable && expanded)
      html += '<div class="plan-todo-detail">' + esc(it.error || it.result || '') + '</div>';
    return html;
  }).join('');
}
function planFenLeafHtml(panel, it) {
  const ls = panel.leafState[it.id] || {};
  const status = ls.status || it.status || 'pending';
  const expanded = !!panel.expanded[it.id];
  const active = panel.activeTool ? panel.activeTool[it.id] : '';
  let stateText;
  if (status === 'running') stateText = '进行中 · 正在：' + esc(active || '思考中…');
  else if (status === 'done') stateText = '已完成' + (ls.durationMs ? ' · ' + fmtPlanDur(ls.durationMs) : '');
  else if (status === 'failed') stateText = '失败';
  else if (status === 'skipped') stateText = '跳过';
  else stateText = '待执行';
  const label = ls.agentLabel || it.agentLabel || '';
  const icon = status === 'done' ? '✓' : (status === 'failed' ? '✗' : (status === 'running' ? '◔' : '○'));
  let html = '<div class="plan-leaf-row ' + planMarkClass(status) + '" data-task-id="' + esc(it.id) + '">'
    + '<span class="plan-leaf-icon">' + icon + '</span>'
    + '<span class="plan-leaf-title">' + esc(ls.title || it.title || it.id) + '</span>'
    + '<span class="plan-leaf-state">' + (label ? esc(label) + ' · ' : '') + stateText + '</span>'
    + '<span class="plan-leaf-caret">' + (expanded ? '▾' : '▸') + '</span>'
    + '</div>';
  if (expanded) html += planLeafStepsHtml(panel, it.id);
  return html;
}
function planLeafStepsHtml(panel, taskId) {
  const steps = (panel.steps && panel.steps[taskId]) || {};
  const keys = Object.keys(steps);
  let html = '<div class="plan-steps">';
  if (!keys.length) html += '<div class="plan-step-empty">（暂无子任务步骤）</div>';
  keys.forEach(k => {
    const s = steps[k];
    const done = s.status === 'done';
    const err = ['error', 'timeout', 'aborted', 'skipped', 'rejected'].includes(s.status);
    const running = s.status === 'starting' || s.status === 'running' || !s.status;
    const ic = done ? '✓' : (err ? '✗' : (running ? '◔' : '○'));
    const cls = done ? 'tp-done' : (err ? 'tp-error' : 'tp-running');
    const dur = s.durationMs ? ' ' + fmtPlanDur(s.durationMs) : '';
    html += '<div class="plan-step ' + cls + '"><span class="ps-ic">' + ic + '</span>'
      + '<span class="plan-step-name">' + esc(s.name || '工具') + '</span>'
      + '<span class="plan-step-st"> ' + esc(s.status || '') + dur + '</span></div>';
  });
  const subPlanId = panel.subplans && panel.subplans[taskId];
  if (subPlanId) html += '<div class="plan-subplan-slot" data-subplan="' + esc(subPlanId) + '"></div>';
  html += '</div>';
  return html;
}
function planFenListHtml(panel) {
  const rows = [];
  const walk = (items) => (items || []).forEach(it => {
    if (!it) return;
    if (it.kind === 'group') {
      const cnt = it.counts || {};
      rows.push('<div class="plan-fen-group ' + planMarkClass(it.status || 'pending') + '">'
        + '<span class="plan-group-title">' + esc(it.title || it.id) + '</span>'
        + '<span class="plan-counts"> ' + (cnt.done || 0) + '/' + (cnt.total || 0) + '</span></div>');
      walk(it.children);
    } else {
      rows.push(planFenLeafHtml(panel, it));
    }
  });
  walk(panel.rootItems || (panel.plan && panel.plan.items) || []);
  return rows.join('');
}
function updatePlanStatusRow(panel) {
  if (!panel || !panel.psTextEl) return;
  const leaves = collectPlanLeavesFromTree(panel.rootItems || []);
  const running = leaves.filter(it => ((panel.leafState[it.id] || {}).status || it.status || 'pending') === 'running');
  const doneCnt = leaves.filter(it => ((panel.leafState[it.id] || {}).status || it.status) === 'done').length;
  const failedCnt = leaves.filter(it => {
    const st = (panel.leafState[it.id] || {}).status || it.status;
    return st === 'failed' || st === 'skipped';
  }).length;
  let stepCount = 0;
  Object.keys(panel.steps || {}).forEach(tid => { stepCount += Object.keys(panel.steps[tid] || {}).length; });
  const elapsed = panel.elapsedFinal != null ? panel.elapsedFinal : (Date.now() - panel.startedAt);
  let text;
  if (!panel.terminal && running.length > 0) {
    const cur = running.find(it => panel.activeTool && panel.activeTool[it.id]) || running[running.length - 1];
    const ls = panel.leafState[cur.id] || {};
    const who = ls.agentLabel ? '分派给 ' + ls.agentLabel + '：' : '';
    text = '进行中 ' + fmtPlanDur(elapsed) + ' · ' + stepCount + ' 步 · 正在：' + who
      + (ls.title || cur.title || cur.id) + (running.length > 1 ? '（等 ' + running.length + ' 项）' : '');
  } else if (!panel.terminal) {
    text = '进行中 ' + fmtPlanDur(elapsed) + ' · ' + stepCount + ' 步';
  } else {
    let stText = '已完成';
    if (panel.wfStatus === 'INTERRUPTED') stText = '已中断';
    else if (panel.wfStatus === 'WORKFLOW_TIMEOUT') stText = '超时';
    else if (failedCnt > 0 || panel.status === 'failed' || panel.status === 'partial')
      stText = (doneCnt > 0 ? '部分完成' : '失败');
    text = stText + ' ' + fmtPlanDur(elapsed) + ' · ' + stepCount + ' 步'
      + (leaves.length ? ' · 完成 ' + doneCnt + '/' + leaves.length : '');
  }
  panel.psTextEl.textContent = text;
  panel.statusRowEl.classList.toggle('plan-done', !!panel.terminal);
}
function renderPlanPanel(panel) {
  if (!panel || !panel.el || !panel.el.parentNode) return;
  // 任务清单卡片
  const items = panel.rootItems || (panel.plan && panel.plan.items) || [];
  panel.todoListEl.innerHTML = items.length ? planTodoItemsHtml(panel, items) : '';
  // 分工卡片：N 项，M 项进行中
  const leaves = collectPlanLeavesFromTree(items);
  const inProg = leaves.filter(it => ((panel.leafState[it.id] || {}).status || it.status || 'pending') === 'running').length;
  const doneCnt = leaves.filter(it => ((panel.leafState[it.id] || {}).status || it.status) === 'done').length;
  let head;
  if (inProg > 0) head = leaves.length + ' 项，' + inProg + ' 项进行中';
  else if (leaves.length && doneCnt === leaves.length) head = leaves.length + ' 项，全部完成';
  else if (leaves.length) head = leaves.length + ' 项，完成 ' + doneCnt;
  else head = '0 项';
  panel.fenCountEl.textContent = head;
  panel.fenListEl.classList.toggle('hidden', !!panel.fenCollapsed);
  panel.fenListEl.innerHTML = planFenListHtml(panel);
  // 嵌套子计划面板：挂到父任务卡片的展开槽
  panel.fenListEl.querySelectorAll('.plan-subplan-slot').forEach(slot => {
    const subId = slot.getAttribute('data-subplan');
    const sub = panel.view && panel.view.planPanels && panel.view.planPanels[subId];
    if (sub && sub.el) slot.appendChild(sub.el);
  });
  // 运行状态行
  panel.statusExtraEl.classList.toggle('hidden', panel.statusCollapsed);
  if (!panel.statusCollapsed) {
    const lines = [];
    Object.keys(panel.steps || {}).forEach(tid => {
      const t = (panel.leafState[tid] && panel.leafState[tid].title) || tid;
      const names = Object.keys(panel.steps[tid] || {}).map(k => panel.steps[tid][k].name);
      if (names.length) lines.push(t + '：' + names.join('、'));
    });
    panel.statusExtraEl.textContent = lines.length ? lines.join('\n') : '（暂无步骤）';
  }
  updatePlanStatusRow(panel);
}

function renderToolResult(toolName, output, box, toolDisplayName) {
  const d = document.createElement('div');
  d.className = 'msg tool-result';
  const title = document.createElement('div');
  title.className = 'tool-title';
  const label = (toolDisplayName && String(toolDisplayName).trim()) || toolName || '工具';
  title.textContent = '🔧 ' + label + ' 完成';
  if (toolName) title.title = toolName;
  d.appendChild(title);
  const det = document.createElement('details');
  det.className = 'tool-detail';
  det.innerHTML = '<summary>输出</summary>' + esc(output);
  d.appendChild(det);
  (box || curBox()).appendChild(d);
  scrollChat(box);
  return d;
}
/** 消息附件缩略图：图片渲染 <img>（双击 lightbox），其它文件渲染下载链接。
 *  a 为服务端 toJsonable(TLAttachmentRef) 结构：{kind,name,mime,url,size,meta} */
function appendAttachmentThumbs(el, attachments) {
  if (!el || !attachments || !attachments.length) return;
  const box = document.createElement('div');
  box.className = 'attach-thumbs';
  attachments.forEach(a => {
    if (!a || !a.url) return;
    const imgLike = a.kind === 'IMAGE' || a.kind === 'URL'
      || /^image\//.test(a.mime || '') || /\.(png|jpe?g|gif|webp|bmp|tiff?)$/i.test(a.name || '');
    if (imgLike) {
      const img = document.createElement('img');
      img.className = 'browser-shot';
      img.src = a.url;
      img.loading = 'lazy';
      img.alt = a.name || '附件图片';
      img.title = (a.name || '') + '（双击查看原图）';
      img.addEventListener('dblclick', () => showLightbox(img.src));
      box.appendChild(img);
    } else {
      const link = document.createElement('a');
      link.className = 'attach-file';
      link.href = a.url;
      link.textContent = '📎 ' + (a.name || '附件');
      link.title = a.name || '';
      box.appendChild(link);
    }
  });
  if (box.childNodes.length) el.appendChild(box);
}
/** 终答气泡始终排在最新过程元素（工具卡/旁白）之后 */
function keepAnswerLast(holder) {
  if (holder && holder.el && holder.el.parentNode) holder.el.parentNode.appendChild(holder.el);
}
/** 收尾统一渲染 Markdown：流式期间保持纯文本，避免未闭合列表/代码块中途变形 */
function renderAnswerNow(holder) {
  if (!holder) return;
  if (holder.md) holder.md.innerHTML = renderChatMarkdown(holder.raw || '');
  holder.el.classList.add('md-rendered');
  keepAnswerLast(holder);
  attachActions(holder.el);     // 先定好气泡位置再挂操作条，保证它始终在气泡下方
  scrollChat(holder.box);
}
function applyAnswerChunk(holder, text) {
  holder.raw = (holder.raw || '') + text;
  if (holder.md) holder.md.textContent = holder.raw;
  scrollChat(holder.box);
}
function applyAnswerReplace(holder, text) {
  holder.raw = text == null ? '' : text;
  if (holder.md) holder.md.textContent = holder.raw;
  scrollChat(holder.box);
}
/** 空闲提示（4s 无帧显示"⏳ 思考中"）：chatStream 与 attachStream 共用 */
function makeIdle(holder) {
  let timer = null, span = null;
  const show = () => {
    if (!span && holder.el.parentNode) {
      span = document.createElement('span');
      span.className = 'thinking';
      span.textContent = ' ⏳ 思考中';
      holder.el.appendChild(span);
      scrollChat(holder.box);
    }
  };
  const clear = () => {
    if (timer) { clearTimeout(timer); timer = null; }
    if (span) { span.remove(); span = null; }
  };
  const arm = () => { clear(); timer = setTimeout(show, 4000); };
  return { show, clear, arm };
}
/** 处理一帧流事件；返回 true=done（调用方应结束收流） */
function applyStreamEvt(holder, evt, st) {
  if (!evt || evt.hb) return false;
  if (evt.replace) {
    applyAnswerReplace(holder, evt.replace);
  } else if (evt.chunk) {
    applyAnswerChunk(holder, evt.chunk);
  }
  if (evt.toolEvent) {
    renderToolResult(evt.toolName, evt.toolOutput, holder.box, evt.toolDisplayName);
    keepAnswerLast(holder);
  }
  if (evt.narration) applyNarration(holder, evt);
  if (evt.userSteer) {   // 插话气泡（attach 端/发送方 hub 帧；按 steerId 去重）
    appendSteerBubble(holder.sid || state.sessionId, evt.message, evt.steerId);
    keepAnswerLast(holder);
  }
  if (evt.reasoning) st.reasoningBuf = evt.reasoning;
  if (evt.done) {
    evt.ms = Date.now() - st.t0;
    if (!evt.reasoning && st.reasoningBuf) evt.reasoning = st.reasoningBuf;
    finishAssistantMsg(holder, evt);
    if (evt.error) appendMsg('system', '[流式错误] ' + evt.error, holder.box);
    return true;
  }
  return false;
}
/** 过程旁白：持久留在聊天流里的"正在…"行（纯文本，不生成下载链接） */
function appendNarration(text, box) {
  if (!text) return null;
  const d = document.createElement('div');
  d.className = 'msg narration';
  d.textContent = text;
  (box || curBox()).appendChild(d);
  scrollChat(box);
  return d;
}
/** 首轮流式正文已经写进当前气泡：把它封印为过程旁白，终答另起一个气泡 */
function sealAssistantAsNarration(holder, text) {
  const t = (text && text.trim()) ? text : (holder.raw || '');
  if (!t || !t.trim()) return;   // 两者都空：保留空气泡继续接终答
  holder.el.className = 'msg narration';
  holder.el.textContent = t;
  holder.raw = '';
  const d = document.createElement('div');
  d.className = 'msg ai';
  const body = document.createElement('div');
  body.className = 'md-body';
  const cursor = document.createElement('span');
  cursor.className = 'cursor';
  d.appendChild(body);
  d.appendChild(cursor);
  holder.el = d;
  holder.md = body;
  holder.cursor = cursor;
  (holder.box || curBox()).appendChild(d);
  scrollChat(holder.box);
}
function applyNarration(holder, evt) {
  const text = evt.narration || '';
  if (!text) return;
  if (evt.narrationStreamed) sealAssistantAsNarration(holder, text);
  else { appendNarration(text, holder.box); keepAnswerLast(holder); }
}
function startAssistantMsg() {
  const d = document.createElement('div');
  d.className = 'msg ai';
  const body = document.createElement('div');
  body.className = 'md-body';
  const cursor = document.createElement('span');
  cursor.className = 'cursor';
  d.appendChild(body);
  d.appendChild(cursor);
  // holder.box：本次流所属会话的盒子——后台会话流式期间切走了，收尾也知道该写回哪个 box
  // holder.raw：终答原文（流式期间纯文本展示，收尾一次性渲染 Markdown）
  const holder = { el: d, md: body, cursor, raw: '', box: state.currentBox };
  // 工作流面板插在助手气泡之前：进程在上、结果在下，回答结尾始终在滚动底部
  const v = state.sessions[state.sessionId];
  if (v) v.currentHolder = holder;
  curBox().appendChild(d);
  scrollChat();
  return holder;
}
function appendReasoning(el, reasoning) {
  if (!reasoning) return;
  const lines = reasoning.split('\n');
  const steps = lines.filter(l => l.trim().startsWith('💭')).length || lines.length;
  const det = document.createElement('details');
  det.className = 'reasoning';
  det.innerHTML = '<summary>💭 推理过程 (' + steps + '步) 点击展开</summary>' + esc(reasoning);
  det.open = false;
  el.insertBefore(det, el.firstChild);
}
/** 耗时（毫秒）→ 人读：<1s → N 毫秒；<60s → X.X 秒；≥60s → X 分 Y 秒；≥1h → X 时 Y 分 */
function fmtElapsedMs(ms) {
  ms = Number(ms) || 0;
  if (ms < 0) ms = 0;
  if (ms < 1000) return Math.round(ms) + ' 毫秒';
  if (ms < 60000) return (ms / 1000).toFixed(1) + ' 秒';
  const totalSec = Math.round(ms / 1000);
  const m = Math.floor(totalSec / 60), s = totalSec % 60;
  if (m < 60) return m + ' 分 ' + s + ' 秒';
  return Math.floor(m / 60) + ' 时 ' + (m % 60) + ' 分';
}
function finishAssistantMsg(holder, evt) {
  // 收尾统一渲染 Markdown（流式期间保持纯文本），再移除光标
  if (holder.renderTimer) { clearTimeout(holder.renderTimer); holder.renderTimer = null; }
  renderAnswerNow(holder);
  if (holder.cursor && holder.cursor.parentNode) holder.cursor.remove();
  // 工具循环里工具卡片/旁白追加在助手气泡后面，而终答仍写在早先的助手气泡里；
  // 自动滚到底部只看得到过程元素，用户会以为"执行一下就停了"。
  // 终答气泡移到所有过程元素之后，保证最后看到的是回答。
  const parent = holder.el.parentNode;
  if (parent) {
    let hasProcessAfter = false;
    for (let n = holder.el.nextSibling; n; n = n.nextSibling) {
      if (n.classList && (n.classList.contains('tool-result') || n.classList.contains('narration'))) {
        hasProcessAfter = true; break;
      }
    }
    if (hasProcessAfter) parent.appendChild(holder.el);
  }
  // 结构化文件报告由后端随 done 帧下发（files=生成文件下载列表，deletedFiles=已删除文件）；
  // 前端不再从工具输出/终答文本猜文件或删除
  const files = Array.isArray(evt.files) ? evt.files : [];
  const deletedFiles = Array.isArray(evt.deletedFiles) ? evt.deletedFiles : [];
  // 进下载框的文件与已删除文件都不链行内“下载”（避免重复入口/失效死链）
  const skipKeys = new Set(files.map(normPathKey));
  deletedFiles.forEach(p => skipKeys.add(normPathKey(p)));
  linkifyDownloads(holder.el, skipKeys);
  if (evt.reasoning) appendReasoning(holder.el, evt.reasoning);
  const meta = document.createElement('div');
  meta.className = 'meta';
  const t = evt.tokens || {};
  const metaParts = [];
  if (evt.ms) metaParts.push('耗时 ' + fmtElapsedMs(evt.ms));
  if (t.sessionTotal || t.processTotal) {
    metaParts.push('会话累计 tokens ' + (t.sessionTotal || 0)
        + '，总累计 tokens ' + (t.processTotal || 0));
  }
  meta.textContent = metaParts.length ? '(' + metaParts.join('，') + ')' : '';
  holder.el.appendChild(meta);
  if (files.length) renderDownloadBox(holder.el, files);
  attachActions(holder.el);     // 气泡可能被移到末尾、下载框刚插入——操作条跟到最后
  scrollChat(holder.box);
}
function scrollChat(box) {
  box = box || state.currentBox;
  if (box !== state.currentBox) return;         // 后台会话不打扰当前视图
  const l = $('#msgList');
  l.scrollTop = l.scrollHeight;
}

// ======================== 聊天发送（流式/非流式）=======================
async function sendMessage() {
  const input = $('#chatInput');
  const msg = input.value.trim();
  const sid = state.sessionId;
  const view = viewOf(sid);
  if (!msg) return;
  if (view.kicked) { toast('该会话正被其他设备使用，请开新会话，或点该会话的「接管」夺回', 'err'); return; }
  if (view.canSend === false) { toast('该会话为只读（其他登录正在使用），点该会话「接管」后可发送', 'err'); return; }
  if (view.workflowResuming) { toast('工作流恢复中，此会话暂不能发送', 'err'); return; }
  if (view.busy) return steerMessage(msg);   // 轮内插话：不新开一轮，等安全点注入
  // 后台执行开关：本条消息不阻塞对话，挂到后台任务（结果稍后以事件/卡片回本会话）。
  // 在这个位置处理：输入已校验、kicked 守卫已过，尚未渲染用户气泡（后台任务不走对话流）。
  // 注意：本分支忽略本会话已上传的附件（附件与后台开关互斥，先不做混合语义）
  if ($('#bgToggle') && $('#bgToggle').checked) {
    input.value = '';
    $('#bgToggle').checked = false;
    const r = await apiCommand('createBackgroundTask', {
      prompt: msg, name: msg.slice(0, 20), sessionId: state.sessionId
    });
    if (r.success) appendSysMsg('🚀 已挂后台：' + (r.message || msg.slice(0, 20)));
    else appendSysMsg('[错误] ' + (r.error || r.message || '创建后台任务失败'));
    refreshSessionList();   // 任务创建会改变会话内容（结果稍后注入），刷新侧栏
    return;
  }
  input.value = '';   // 发送即清空输入框（放在守卫之后：被 busy/kicked 拒绝时不丢草稿）
  const userBubble = appendMsg('user', msg);
  // 本地即时缩略图：url 与服务端 toJsonable 生成同构（doImage 把相对路径解析到 data/{userId}/）
  if (view.uploads.length) {
    appendAttachmentThumbs(userBubble, view.uploads.map(u => ({
      name: u.name, url: '/api/image?path=' + encodeURIComponent('uploads/' + u.saved)
    })));
  }
  if (state.streamEnabled) await streamChat(msg);
  else await plainChat(msg);
  // 附件已随本条消息发出（或发送失败），清空 chip 条避免下次重复携带。
  // 按发送时会话清（等待期间可能已切走）；renderUploadBar 只渲染当前视图，不受影响
  viewOf(sid).uploads = [];
  renderUploadBar();
}
/** 轮内插话：本轮运行中发送，不取消在途调用；接受后在气泡里标「已插话」。 */
async function steerMessage(msg) {
  const sid = state.sessionId;
  try {
    const r = await apiJson('/api/steer', {
      message: msg, sessionId: sid, loginId: state.loginId || ''
    });
    if (r && r.success && r.accepted) {
      $('#chatInput').value = '';
      appendSteerBubble(sid, msg, r.steerId);
      toast('已插话，当前步骤完成后生效', 'ok');
      return;
    }
    const code = (r && r.errorCode) || '';
    if (code === 'not_running') { toast('本轮已结束，请重新发送', 'err'); return; }   // 输入保留
    if (code === 'occupied') { toast('该会话正被另一登录使用，点该会话「接管」后再插话', 'err'); return; }
    if (code === 'pending_approval') { toast(r.error || '会话有待处理审批，请先处理', 'err'); return; }
    toast((r && r.error) || '插话失败', 'err');
  } catch (e) {
    toast('插话失败：' + e.message, 'err');
  }
}
/** 插话用户气泡（发送方本地渲染 / attach 帧共用）：按 steerId 去重，并保持助手气泡在最后。 */
function appendSteerBubble(sid, text, steerId) {
  if (!text) return null;
  const box = viewOf(sid).box;
  if (steerId) {
    const dup = Array.from(box.querySelectorAll('.msg.user[data-steer-id]'))
        .find(el => el.dataset.steerId === steerId);
    if (dup) return dup;
  }
  const el = appendMsg('user', text, box);
  if (steerId) el.dataset.steerId = steerId;
  const meta = document.createElement('div');
  meta.className = 'steer-meta';
  meta.textContent = '已插话 · 当前步骤完成后生效';
  el.appendChild(meta);
  const holder = viewOf(sid).currentHolder;
  if (holder && holder.el && holder.el.parentNode === box) box.appendChild(holder.el);
  scrollChat(box);
  return el;
}
async function plainChat(msg) {
  let sid = state.sessionId;   // 发送时总是当前会话（服务端纠正归属时会更新）
  // 立即创建占位气泡（等待期间有可见反馈），完成后填充
  const holder = startAssistantMsg();
  holder.cursor.remove();
  const thinking = document.createElement('span');
  thinking.className = 'thinking';
  thinking.textContent = '🤔 思考中';
  holder.el.appendChild(thinking);
  setBusy(true, sid);
  try {
    const r = await apiJson('/api/chat', {
      message: msg, sessionId: sid, loginId: state.loginId || '',
      attachments: viewOf(sid).uploads.map(u => ({ path: 'uploads/' + u.saved, name: u.name, origin: 'user' }))
    });
    // 服务端纠正了会话ID（如换用户残留会话）：把已渲染内容整体挪到新会话 box 再切视图。
    // 不能只切视图——旧 box（含本轮用户气泡与正在填充的助手气泡）会被摘掉成孤儿，用户只看到空白
    if (r.sessionId && r.sessionId !== sid) {
      const oldBox = viewOf(sid).box;
      setBusy(false, sid);                 // 旧视图交还忙碌态（否则以后切回会误显示"停止"）
      switchSessionView(r.sessionId);
      while (oldBox.firstChild) state.currentBox.appendChild(oldBox.firstChild);
      holder.box = state.currentBox;       // 后续填充/滚动都落回新 box
      setBusy(true, r.sessionId);          // 忙碌态转移到新视图，由 finally 统一收尾
      sid = r.sessionId;
    }
    if (r.success) {
      thinking.remove();
      if (r.reasoning) appendReasoning(holder.el, r.reasoning);
      holder.raw = r.response || '';
      renderAnswerNow(holder);   // 非流式终答同样按 Markdown 渲染
      // 结构化文件报告由后端下发（files / deletedFiles），前端不做文本猜测
      const answerFiles = Array.isArray(r.files) ? r.files : [];
      const deletedFiles = Array.isArray(r.deletedFiles) ? r.deletedFiles : [];
      const skipKeys = new Set(answerFiles.map(normPathKey));
      deletedFiles.forEach(p => skipKeys.add(normPathKey(p)));
      linkifyDownloads(holder.el, skipKeys);
      if (answerFiles.length) renderDownloadBox(holder.el, answerFiles);
      if (r.tokens && r.tokens.total) {
        const meta = document.createElement('div');
        meta.className = 'meta';
        meta.textContent = 'tokens 输入 ' + r.tokens.prompt + ' / 输出 ' + r.tokens.completion + ' / 合计 ' + r.tokens.total;
        holder.el.appendChild(meta);
      }
      attachActions(holder.el);   // 非流式终答：气泡下方的操作条
      scrollChat(holder.box);
    } else {
      holder.el.remove();
      appendMsg('system', '[错误] ' + (r.error || r.response || '无响应'), holder.box);
    }
  } catch (e) {
    holder.el.remove();
    appendMsg('system', '[错误] ' + e.message, holder.box);
  } finally {
    clearToolProgress(sid);
    // 工作流节点面板不清：它是聊天内容的一部分，保留在滚动流里（清上下文/重建视图时才清）
    setBusy(false, sid);
  }
}
async function streamChat(msg, opts) {
  opts = opts || {};
  // 目标会话优先 opts.sessionId（resume 目标）；busy/abort/uploads 都必须记在真正收流的会话上
  const sid = opts.sessionId || state.sessionId;
  // 防御：opts 指定了会话但当前视图不一致时先切过去，否则 holder.el 会落进错误的 box
  if (opts.sessionId && opts.sessionId !== state.sessionId) switchSessionView(opts.sessionId);
  const holder = startAssistantMsg();
  holder.sid = sid;
  setBusy(true, sid);
  const ctrl = new AbortController();
  viewOf(sid).abort = ctrl;
  // 空闲检测（4s 无帧显示"⏳ 思考中"）与帧处理与 attachStream 共用
  const idle = makeIdle(holder);
  const st = { reasoningBuf: '', t0: Date.now() };
  try {
    const resp = await fetch('/api/chatStream', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...(state.csrfToken ? { 'X-CSRF-Token': state.csrfToken } : {})
      },
      body: JSON.stringify({
        message: msg,
        sessionId: sid,
        loginId: state.loginId || '',
        resume: !!opts.resume,   // 断点恢复：以断点时的用户消息继续执行（流式）
        attachments: viewOf(sid).uploads.map(u => ({ path: 'uploads/' + u.saved, name: u.name, origin: 'user' }))
      }),
      signal: ctrl.signal
    });
    if (resp.status === 401) { holder.el.remove(); showLogin(); return; }
    if (!resp.ok) {
      let err = 'HTTP ' + resp.status;
      try { const j = await resp.json(); err = j.error || err; } catch (e) { /* ignore */ }
      holder.el.remove();
      appendMsg('system', '[错误] ' + err, holder.box);
      return;
    }
    // 非 SSE 响应（JSON 错误，如"会话被占用"拒绝）→ 读 JSON 显示错误，不走流解析
    const ct = resp.headers.get('content-type') || '';
    if (!ct.includes('text/event-stream')) {
      let err = '';
      try { const j = await resp.json(); err = j.error || j.message || ''; } catch (e) { /* ignore */ }
      holder.el.remove();
      appendMsg('system', '[错误] ' + (err || '请求被拒绝'), holder.box);
      return;
    }
    const reader = resp.body.getReader();
    const dec = new TextDecoder('utf-8');
    let buf = '';
    // 提交后立即显示"思考中"（不等 4 秒），chunk 到来时消失；长等待（>4s 无 chunk）再次出现
    idle.show();
    idle.arm();
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      buf += dec.decode(value, { stream: true });
      let idx;
      while ((idx = buf.indexOf('\n\n')) >= 0) {
        const frame = buf.slice(0, idx);
        buf = buf.slice(idx + 2);
        for (const line of frame.split('\n')) {
          if (!line.startsWith('data: ')) continue;
          let evt;
          try { evt = JSON.parse(line.slice(6)); } catch (e) { continue; }
          if (evt.hb) continue;
          idle.clear();
          if (applyStreamEvt(holder, evt, st)) return;
          idle.arm();
        }
      }
    }
    // 流意外结束
    idle.clear();
    buf += dec.decode();  // 冲刷流尾可能残留的半字符
    finishAssistantMsg(holder, { ms: Date.now() - st.t0 });
  } catch (e) {
    if (e.name === 'AbortError') {
      if (holder.cursor && holder.cursor.parentNode) holder.cursor.remove();
      renderAnswerNow(holder);   // 已收到的部分也按 Markdown 收口
      const stopped = document.createElement('div');
      stopped.className = 'stopped';
      stopped.textContent = '（已停止）';
      holder.el.appendChild(stopped);
      attachActions(holder.el);   // 抢停的回复也保留操作条（复制已收到的部分）
      scrollChat(holder.box);
    } else {
      holder.el.remove();
      appendMsg('system', '[错误] ' + e.message, holder.box);
    }
  } finally {
    idle.clear();   // AbortError/异常路径也要清"思考中"，否则停止后残留
    clearToolProgress(sid);
    // 工作流节点面板不清：它是聊天内容的一部分，保留在滚动流里（清上下文/重建视图时才清）
    setBusy(false, sid);
    viewOf(sid).abort = null;
  }
}
async function stopChat() {
  const sid = state.sessionId;
  try { await apiJson('/api/stopChat', { sessionId: sid }); } catch (e) { /* ignore */ }
  const v = viewOf(sid);
  if (v.abort) v.abort.abort();
  if (v.attach) v.attach.abort();   // 只读观看也能停（服务端 stopChat 关 hub，所有客户端收 stopped）
  setBusy(false, sid);
}
function setBusy(b, sid) {
  sid = sid || state.sessionId;
  const v = viewOf(sid);
  v.busy = b;
  scheduleRenderSessionList();                  // 侧栏 ● 运行中刷新（节流合并，后台会话也要更新）
  if (!b) ensureSessionListed(sid);             // 轮次结束：会话不在侧栏缓存（新会话首轮）→ 拉一次列表
  if (sid !== state.sessionId) return;          // 后台会话只记状态，不动当前 UI
  // 运行中发送按钮不隐藏：文案改「插话」，旁边保留「停止」
  $('#sendBtn').classList.remove('hidden');
  $('#sendBtn').textContent = b ? '插话' : '发送';
  $('#stopBtn').classList.toggle('hidden', !b);
  applySendState(v);
}
/** 发送按钮可用性：被接管或只读观看（canSend=false）时禁用；文案与忙碌态由 setBusy 管。 */
function applySendState(v) {
  if (v.workflowResuming) {   // 工作流断点恢复中：本会话暂不能发送（不影响其他会话）
    $('#sendBtn').disabled = true;
    $('#sendBtn').title = '工作流恢复中…';
    return;
  }
  const canSend = !v.kicked && v.canSend !== false;
  $('#sendBtn').disabled = !canSend;
  $('#sendBtn').title = canSend ? '' : '只读（接管后可插话）';
}
/** 该会话不在侧栏缓存列表里时拉一次列表（否则它会一直不出现，直到手动刷新） */
function ensureSessionListed(sid) {
  if (!lastSessionsData || !sid) return;
  if (!lastSessionsData.some(x => x.sessionId === sid)) refreshSessionList();
}

// ======================== 文件上传 ========================
const UPLOAD_MAX_MB = 50;   // 与后端 uploadSizeMaxMB 保持一致
/** 上传一批文件。opts.sid 指定归属会话（拖拽分批时固定发起时会话）；opts.silentOk 不弹成功提示。
 *  返回本次成功保存的文件数（失败 0）。 */
async function uploadFiles(files, opts) {
  opts = opts || {};
  const sid = opts.sid || state.sessionId;   // 附件归上传发起时的会话（上传期间切走也不会串到别的会话）
  // 本地立即校验大小：超限文件不发请求，直接提示（大文件不上传，省流量）
  const over = files.filter(f => f.size > UPLOAD_MAX_MB * 1024 * 1024);
  const okFiles = files.filter(f => f.size <= UPLOAD_MAX_MB * 1024 * 1024);
  if (over.length) {
    toast('以下文件超过 ' + UPLOAD_MAX_MB + 'MB 限制，已跳过：' + over.map(f => f.name).join('、'), 'err');
  }
  if (!okFiles.length) return 0;
  const fd = new FormData();
  // 不同字段名 file_0/file_1...：uploadFile 的 filenames 是 Map<fieldName, savedName>，同 key 会互相覆盖
  okFiles.forEach((f, i) => fd.append('file_' + i, f));
  let resp;
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), 120000);   // 上传超时兜底（大文件慢速传输）
  try {
    resp = await fetch('/api/upload', {
      method: 'POST', body: fd, signal: ctrl.signal,
      headers: state.csrfToken ? { 'X-CSRF-Token': state.csrfToken } : undefined   // 不设 Content-Type，浏览器自动带 boundary
    });
  } catch (e) {
    toast('上传失败：' + (e.name === 'AbortError' ? '上传超时（120秒）' : e.message), 'err');
    return 0;
  } finally { clearTimeout(timer); }
  let data = null;
  try { data = await resp.json(); } catch (e) { /* 非 JSON 响应 */ }
  if (resp.status === 401) { showLogin(); toast('未登录', 'err'); return 0; }
  if (!resp.ok || !data || data.success !== true) {
    const errMsg = (data && data.error) || ('上传失败 HTTP ' + resp.status);
    // 文件数超限（服务端 uploadMaxFiles）用居中提示，和前端超量提示一致
    toast(errMsg, 'err', /一次最多上传/.test(errMsg) ? { center: true } : undefined);
    return 0;
  }
  const saved = data.filenames || [];
  okFiles.forEach((f, i) => { if (saved[i] != null) viewOf(sid).uploads.push({ name: f.name, saved: saved[i] }); });
  renderUploadBar();
  if (!opts.silentOk) toast('上传成功 ' + saved.length + ' 个文件', 'ok');
  return saved.length;
}

/** ===== 拖拽上传：拖文件到页面任意位置松开即上传 =====
 * 一次最多 50 个（超出取前 50 并提示，不拒绝整批）；按批 10 个发请求——单个 multipart
 * 不会过大、也避开 120s 上传超时；整批归属发起时的会话。子浮层动态创建，
 * chat/mobile 两页共用 app.js 自动生效；未登录不显示提示也不接收。 */
const DROP_MAX_FILES = 50;
const DROP_BATCH_SIZE = 10;
let dropDepth = 0;                 // dragenter/leave 计数：子元素间移动不闪
let dropHideTimer = null;          // 兜底：1.2s 没有新的 dragover 就收起（拖出窗口漏 dragleave 时不卡浮层）
function armDropHide() {
  clearTimeout(dropHideTimer);
  dropHideTimer = setTimeout(() => { dropDepth = 0; showDropOverlay(false); }, 1200);
}
function dragHasFiles(e) {
  const t = e.dataTransfer && e.dataTransfer.types;
  return !!t && Array.prototype.indexOf.call(t, 'Files') >= 0;
}
function inChatView() {
  const v = $('#chatView');
  return !!v && !v.classList.contains('hidden');
}
function showDropOverlay(on) {
  let ov = $('#dropOverlay');
  if (!ov) {
    ov = document.createElement('div');
    ov.id = 'dropOverlay';
    ov.className = 'drop-overlay hidden';
    ov.innerHTML = '<div class="drop-hint"><div class="drop-icon">📥</div>'
        + '<div class="drop-title">松开鼠标上传文件</div>'
        + '<div class="drop-sub">一次最多 ' + DROP_MAX_FILES + ' 个 · 单个文件 ≤ ' + UPLOAD_MAX_MB + 'MB</div></div>';
    document.body.appendChild(ov);
  }
  ov.classList.toggle('hidden', !on);
}
/** 一次选/拖多个文件的统一入口（拖拽与 📎 选文件共用）：50 上限 + 分批上传 + 居中超量提示。 */
async function uploadManyFiles(files) {
  const sid = state.sessionId;       // 分批期间切会话也不串号
  let list = files;
  if (list.length > DROP_MAX_FILES) {
    // 居中提示：视线在页面中间，右上角 toast 容易错过
    toast('一次最多上传 ' + DROP_MAX_FILES + ' 个文件，已取前 ' + DROP_MAX_FILES + ' 个', 'info',
        { center: true });
    list = list.slice(0, DROP_MAX_FILES);
  }
  let ok = 0;
  for (let i = 0; i < list.length; i += DROP_BATCH_SIZE) {
    ok += (await uploadFiles(list.slice(i, i + DROP_BATCH_SIZE), { sid, silentOk: true })) || 0;
  }
  if (ok) toast('上传成功 ' + ok + ' 个文件', 'ok');
  else toast('没有文件上传成功', 'err');
}
function bindFileDrop() {
  window.addEventListener('dragenter', e => {
    if (!dragHasFiles(e)) return;
    e.preventDefault();
    if (!inChatView()) return;
    dropDepth++;
    showDropOverlay(true);
    armDropHide();
  });
  window.addEventListener('dragover', e => {
    if (!dragHasFiles(e)) return;
    e.preventDefault();                    // 必须拦：否则放手时浏览器直接打开文件
    if (e.dataTransfer) e.dataTransfer.dropEffect = 'copy';
    if (inChatView()) armDropHide();
  });
  window.addEventListener('dragleave', e => {
    if (!dragHasFiles(e)) return;
    dropDepth = Math.max(0, dropDepth - 1);
    if (!dropDepth) { clearTimeout(dropHideTimer); showDropOverlay(false); }
  });
  window.addEventListener('drop', e => {
    if (!dragHasFiles(e)) return;
    e.preventDefault();                    // 阻止默认打开文件
    dropDepth = 0;
    clearTimeout(dropHideTimer);
    showDropOverlay(false);
    const files = (e.dataTransfer && e.dataTransfer.files) ? Array.from(e.dataTransfer.files) : [];
    if (!files.length) return;
    if (!inChatView()) { toast('请先登录再上传文件', 'err'); return; }
    uploadManyFiles(files);
  });
}
function renderUploadBar() {
  const bar = $('#uploadBar');
  if (!state.sessionId) { bar.classList.add('hidden'); return; }
  const ups = viewOf(state.sessionId).uploads;
  if (!ups.length) { bar.classList.add('hidden'); return; }
  bar.classList.remove('hidden');
  $('#uploadChips').innerHTML = ups
    .map(u => '<span class="ub-chip" title="' + esc(u.name) + '">' + esc(u.name) + '</span>').join('');
}
function bindUpload() {
  $('#attachBtn').onclick = () => $('#fileInput').click();
  $('#fileInput').addEventListener('change', () => {
    const files = Array.from($('#fileInput').files || []);
    $('#fileInput').value = '';          // 允许连续选择同一文件
    // 与拖拽同一套：50 上限 + 分批 + 居中超量提示（选超了不会整批被服务端拒绝）
    if (files.length) uploadManyFiles(files);
  });
  $('#clearUploads').onclick = () => { viewOf(state.sessionId).uploads = []; renderUploadBar(); };
  bindFileDrop();                        // 拖文件到页面任意位置即上传（一次最多 50 个）
}

// ======================== 任务清单条（todo 技能 → msgBus todoEvent → SSE） ========================
// 按会话隔离（同附件草稿）：事件落 state.sessions[sid].todo，切会话各看各的；无清单整条隐藏。
/** 标记 → 着色 class（与 todo 技能的渲染标记同一套：[x] 完成 / [~] 进行中 / [ ] 待执行 / [✗] 失败） */
function todoMarkClass(mark) {
  if (mark === 'x') return 'tk-x';
  if (mark === '~') return 'tk-prog';
  if (mark === '✗') return 'tk-fail';
  return 'tk-pend';
}
/** 清单文本行 → 展开区 HTML（只认 "- [m] 文本" 行；首行"任务清单（…）："表头不匹配自然被滤掉） */
function todoItemsHtml(text) {
  return String(text == null ? '' : text).split('\n')
    .map(line => /^- \[(.)\]\s?(.*)$/.exec(line.trim()))
    .filter(Boolean)
    .map(m => '<div class="todo-item ' + todoMarkClass(m[1]) + '">'
      + '<span class="tk-mark">[' + esc(m[1]) + ']</span><span class="tk-text">' + esc(m[2]) + '</span></div>')
    .join('');
}
/** 结构化 plan 树 → 清单条 HTML（层级缩进；容器行带 (done/total)；无 plan 时回退旧文本解析）。 */
function todoPlanItemsHtml(items) {
  return (items || []).map(it => {
    if (!it) return '';
    const isGroup = it.kind === 'group';
    const st = it.status || 'pending';
    const mark = isGroup
      ? (st === 'done' ? 'x' : (st === 'running' ? '~' : (st === 'failed' ? '✗' : ' ')))
      : ({ pending: ' ', running: '~', done: 'x', failed: '✗', skipped: '✗' }[st] || ' ');
    const cnt = it.counts || {};
    let html = '<div class="todo-item ' + todoMarkClass(mark) + (isGroup ? ' todo-group' : '') + '">'
      + '<span class="tk-mark">[' + esc(mark) + ']</span><span class="tk-text">' + esc(it.title || it.id)
      + (isGroup ? ' (' + (cnt.done || 0) + '/' + (cnt.total || 0) + ')' : '') + '</span></div>';
    if (isGroup) html += '<div class="todo-children">' + todoPlanItemsHtml(it.children) + '</div>';
    return html;
  }).join('');
}
function renderTodoBar() {
  const bar = $('#todoBar');
  if (!bar) return;
  const v = state.sessionId ? state.sessions[state.sessionId] : null;
  if (!v || !v.todo) { bar.classList.add('hidden'); return; }
  bar.classList.remove('hidden');
  const t = v.todo;
  const completed = Number(t.completedCount) || 0;
  const total = completed + (Number(t.inProgressCount) || 0)
      + (Number(t.pendingCount) || 0) + (Number(t.failedCount) || 0);
  const plan = (t.plan && Array.isArray(t.plan.items)) ? t.plan : null;
  $('#todoSummary').textContent = '任务清单（' + completed + '/' + total + ' 完成）';
  $('#todoToggle').textContent = v.todoExpanded ? '▾' : '▸';
  const items = $('#todoItems');
  // 折叠时清空：长清单不必留在 DOM 里（展开再按最新事件重渲染，内容不会过期）
  if (!v.todoExpanded) { items.classList.add('hidden'); items.innerHTML = ''; return; }
  items.classList.remove('hidden');
  items.innerHTML = plan ? todoPlanItemsHtml(plan.items) : todoItemsHtml(t.text);
}
/** 动态计划运行中：todoEvent 只在计划开始/结束落盘时推送，运行中 plan 快照仍是全 pending；
 *  用分工卡片由 workflowProgress 实时维护的 panel.leafState 回填底部任务清单条（仅匹配当前根计划；
 *  嵌套子计划不覆盖根 todoBar），完成后端最终 todoEvent 会覆盖为权威状态。 */
function syncTodoBarFromPlanProgress(v, panel) {
  if (!v || !panel || !panel.plan) return;
  const t = v.todo;
  if (!t || !t.plan || !Array.isArray(t.plan.items)) return;
  if (t.plan.planId !== panel.planId) return;
  const lsMap = panel.leafState || {};
  let changed = false;
  const applyLeaves = (items) => (items || []).forEach(it => {
    if (!it) return;
    if (it.kind === 'group') { applyLeaves(it.children); return; }
    const ls = lsMap[it.id];
    if (ls && ls.status && ls.status !== it.status) {
      it.status = ls.status;
      changed = true;
    }
  });
  applyLeaves(t.plan.items);
  const rollGroups = (items) => (items || []).forEach(it => {
    if (!it || it.kind !== 'group') return;
    rollGroups(it.children);
    const leaves = collectPlanLeavesFromTree(it.children || []);
    let done = 0, run = 0, fail = 0, pend = 0;
    leaves.forEach(x => {
      const st = x.status || 'pending';
      if (st === 'done') done++;
      else if (st === 'running') run++;
      else if (st === 'failed' || st === 'skipped') fail++;
      else pend++;
    });
    const nextStatus = (pend === 0 && run === 0)
        ? (fail > 0 ? 'failed' : 'done') : (run > 0 ? 'running' : 'pending');
    const prevCnt = it.counts || {};
    if (it.status !== nextStatus || prevCnt.done !== done || prevCnt.total !== leaves.length) {
      it.status = nextStatus;
      it.counts = { done: done, total: leaves.length };
      changed = true;
    }
  });
  rollGroups(t.plan.items);
  if (!changed) return;
  const leaves = collectPlanLeavesFromTree(t.plan.items);
  let done = 0, run = 0, fail = 0, pend = 0;
  leaves.forEach(it => {
    const st = it.status || 'pending';
    if (st === 'done') done++;
    else if (st === 'running') run++;
    else if (st === 'failed' || st === 'skipped') fail++;
    else pend++;
  });
  t.completedCount = done;
  t.inProgressCount = run;
  t.pendingCount = pend;
  t.failedCount = fail;
  const cur = state.sessionId ? (state.sessions && state.sessions[state.sessionId]) : null;
  if (cur === v) renderTodoBar();
}
/** 落一条 todo 事件到其所属会话视图；命中当前显示会话才立即重渲染（非当前会话切过去时由
 *  switchSessionView 渲染；viewOf 对未知 sid 会建空视图——与 kicked 事件同一既有约定） */
function applyTodoEvent(evt) {
  if (!evt) return;
  let sid = evt.sessionId;
  const knownSid = (s) => s && (s === state.sessionId || !!(state.sessions && state.sessions[s]));
  // 派生业务会话（biz:<sid>）的清单事件按 rootSessionId 归到人类会话视图
  if (!knownSid(sid) && evt.rootSessionId && knownSid(evt.rootSessionId)) sid = evt.rootSessionId;
  if (!sid) return;
  const v = viewOf(sid);
  const plan = evt.plan || null;
  const parentPlanId = plan ? (plan.parentPlanId || evt.parentPlanId || '') : (evt.parentPlanId || '');
  if (plan && plan.planId) {
    applyPlanTodoEvent(v, evt);
    // 嵌套计划：渲染在父任务卡片展开区的子计划块，不覆盖根计划 todoBar 单槽
    if (parentPlanId) return;
  }
  v.todo = evt;
  if (sid === state.sessionId) renderTodoBar();
}
function bindTodoBar() {
  $('#todoBar .todo-head').onclick = () => {
    const v = state.sessionId ? state.sessions[state.sessionId] : null;
    if (!v || !v.todo) return;          // 无清单时整条不可见，防误触
    v.todoExpanded = !v.todoExpanded;
    renderTodoBar();
  };
}

// 上报当前打开的会话（定时任务执行期需要知道"用户现在在看哪个会话"）
function reportCurrentSession() {
  if (!state.sessionId) return;
  apiCommand('setCurrentSession', { sessionId: state.sessionId }).catch(() => {});
}

// ======================== 事件通道（审批 / 定时任务结果推送）=======================
function openEvents() {
  if (state.events) state.events.close();
  const es = new EventSource('/api/events');
  es.onmessage = e => {
    let evt;
    try { evt = JSON.parse(e.data); } catch (err) { return; }
    if (evt.hb) return;
    handleServerEvent(evt);
  };
  state.events = es;
  es.onopen = () => { $('#connState').textContent = '●'; $('#connState').classList.remove('err'); };
  es.onerror = () => { $('#connState').textContent = '○'; $('#connState').classList.add('err'); };
}

/** 服务端事件统一分发（SSE onmessage 与冒烟测试共用；勿在 onmessage 里内联逻辑）。 */
function handleServerEvent(evt) {
    if (evt.type === 'inbox') { updateInboxBadge(evt.unread || 0); return; }
    if (evt.type === 'approval') showApprovalModal(evt);
    if (evt.type === 'approvalResolved') {
      // 决策/超时/中断后服务端推送：命中的弹框立即关闭（根治"请求已死弹框还在，点任何按钮都报已处理"）
      if (currentApproval && currentApproval.approvalId === evt.approvalId) {
        const mine = pendingDecision === evt.approvalId;   // 自己刚点的决策：关框即可，别再提示"其他窗口"
        closeApprovalModal(evt.approvalId);
        if (!mine) toast(approvalEndedText(evt.state, evt.reason), 'err');
      } else {
        // 还在队列里、没轮到展示的审批被别处处理/超时：直接出队（不提示，避免 N 条重复 toast）
        const qi = approvalQueue.findIndex(a => a.approvalId === evt.approvalId);
        if (qi >= 0) { approvalQueue.splice(qi, 1); flushPendingAutoResume(); }
      }
      return;
    }
    if (evt.type === 'kicked') {
      // 事件按 userId 广播，只有 loginId 匹配自己（被踢的那一方）才响应禁用
      if (evt.loginId && evt.loginId !== state.loginId) return;
      const sid = evt.sessionId;
      if (!sid) {
        // 无 sessionId：退回旧全局行为（一律禁输入）
        toast(evt.text || '该会话已被其他设备接管', 'err');
        $('#chatInput').disabled = true;
        $('#sendBtn').disabled = true;
        appendSysMsg('⚠ ' + (evt.text || '会话已被其他设备接管') + '（可开启新会话或继续其他会话）');
      } else {
        // 接管标记落到会话视图：只有当前正在看的会话才提示到聊天窗，其他会话仅 toast
        viewOf(sid).kicked = true;
        toast(evt.text || '该会话已被其他设备接管', 'err');
        if (sid === state.sessionId) {
          $('#chatInput').disabled = true;
          $('#sendBtn').disabled = true;
          appendSysMsg('⚠ ' + (evt.text || '会话已被其他设备接管') + '（可开启新会话或继续其他会话）');
        }
      }
    }
    if (evt.type === 'taskStarted' || evt.type === 'taskProgress' || evt.type === 'taskResult') {
      handleTaskEvent(evt);
    }
    if (evt.type === 'todo') { applyTodoEvent(evt); }   // 任务清单变更（输入区上方清单条）
    if (evt.type === 'toolProgress') { applyToolProgress(evt); }   // 工具执行状态（无 output）
    if (evt.type === 'workflowProgress') { applyWorkflowProgress(evt); }   // 工作流节点状态
    if (evt.type === 'workflowApproval') { showWorkflowApproval(evt); }    // 图级 HITL 等待批准
    if (evt.type === 'streamStarted') { onStreamStarted(evt); }   // 新一轮开始：已打开的页面自动只读接入
    if (evt.type === 'sessionTitle') {
      // 首轮完成后模型自动起名推送：命中缓存行则就地更新标题并节流重渲染。
      // 未命中（新会话首轮刚完成、侧栏缓存里还没有它）→ 拉一次列表让该行出现
      const row = (lastSessionsData || []).find(x => x.sessionId === evt.sessionId);
      if (row) row.title = evt.title;
      else refreshSessionList();
      scheduleRenderSessionList();
    }
}

// ======================== 后台任务 UI ========================
/** 任务状态英文枚举 → 中文文案（枚举与后端 TaskRecord.status 同源） */
function taskStatusText(s) {
  return ({running:'运行中…', done:'已完成', failed:'失败', stopped:'已停止', interrupted:'已中断', pending:'排队中'})[s] || s || '';
}
/** 任务卡片元素（停靠在该任务所属会话的 box 末尾） */
function taskCardEl(tid, t) {
  const d = document.createElement('div');
  d.className = 'task-card';
  d.id = 'tc_' + tid;
  d.innerHTML =
    '<span class="tc-name">🚀 ' + esc(t.name || tid) + '</span>' +
    '<span class="tc-status">' + esc(taskStatusText(t.status)) + '</span>' +
    '<button class="tc-open" data-tid="' + esc(tid) + '">查看</button>' +
    (t.status === 'running' ? '<button class="tc-stop" data-tid="' + esc(tid) + '">停止</button>' : '');
  return d;
}
/** 渲染/更新任务卡片：同 id 原位替换（不整段重绘，保住其它卡片与滚动位置） */
function renderTaskCard(sid, tid, t) {
  const box = viewOf(sid).box;
  const old = box.querySelector('#tc_' + CSS.escape(tid));
  const el = taskCardEl(tid, t);
  if (old) old.replaceWith(el); else box.appendChild(el);
  scrollChat(box);
}
/**
 * 打开任务详情抽屉（body 级元素，独立于会话 box 与侧栏重建）。
 * 先本地渲染（流式累积/事件状态），再拉 tasks get 补全量：
 * running 用 liveSnapshot；终态用 resultText（回退 progressSnapshot）。
 */
function openTaskDrawer(tid, sid) {
  state.drawer = { tid: tid, sid: sid };
  const t = viewOf(sid).tasks[tid] || {};
  $('#taskDrawer').classList.remove('hidden');
  $('#taskDrawerTitle').textContent = '任务：' + (t.name || tid) + '（' + taskStatusText(t.status) + '）';
  $('#taskDrawerBody').textContent = (t.output || '');
  const base = (t.output || '').length;   // 发起 get 时本地已累积长度：full 已含这部分，只能补它之后的增量（否则重复）
  apiCommand('tasks', { sub: 'get', task_id: tid }).then(r => {
    if (!r.success || !r.data) return;
    if (!state.drawer || state.drawer.tid !== tid) return;   // 抽屉已关闭/切到别的任务 → 丢弃迟到的响应
    const v = viewOf(sid);
    const tt = v.tasks[tid] || (v.tasks[tid] = {});
    if (!tt.name && r.data.name) tt.name = r.data.name;
    // 注意：get 返回的 status 是用户可见文案（"运行中/已完成"），不能拿来覆盖本地英文枚举；
    // localStatus 才是同源英文枚举 —— 本地已有枚举（事件最新）时以本地为准，仅有本地缺失时才补
    if (!tt.status && r.data.localStatus) tt.status = r.data.localStatus;
    $('#taskDrawerTitle').textContent = '任务：' + (tt.name || tid) + '（' + taskStatusText(tt.status) + '）';
    const full = r.data.running ? (r.data.liveSnapshot || '')
      : (r.data.resultText || r.data.progressSnapshot || '');
    // get 期间本地可能继续增长（事件仍在推）：slice(base) 只取新增部分（本地被 64KB 截断时结果为空串，安全）
    const tail = tt.output ? tt.output.slice(base) : '';
    $('#taskDrawerBody').textContent = full + tail;
  }).catch(() => {});
}
/**
 * 任务生命周期事件（SSE taskStarted/taskProgress/taskResult）：
 * 按 sessionId 落到发起会话的视图分片；当前会话渲染卡片/系统消息，其他会话只标未读（侧栏 ○）。
 */
function handleTaskEvent(evt) {
  let sid = evt.sessionId || evt.parentSessionId || '';
  if (sid && sid.startsWith('biz:') && evt.parentRootSessionId) sid = evt.parentRootSessionId;
  if (!sid) return;
  const v = viewOf(sid);
  const t = v.tasks[evt.taskId] || (v.tasks[evt.taskId] = {});
  if (evt.name) t.name = evt.name;
  if (evt.type === 'taskStarted') { t.status = 'running'; }
  if (evt.type === 'taskProgress') {
    t.output = (t.output || '') + (evt.text || '');
    if (t.output.length > 65536) t.output = t.output.slice(-65536);   // 有界：只留最后 64KB
    if (evt.progressKind === 'tool') t.output += '\n🔧 ' + (evt.toolName || 'tool') + '\n';
  }
  if (evt.type === 'taskResult') { t.status = evt.status || 'done'; t.result = evt.text || ''; }
  if (sid === state.sessionId) {
    // 所有事件类型都会 renderTaskCard→scrollChat 滚底（不止 taskResult）：取样必须在渲染前、
    // 恢复在其后，否则任务运行期间 4 次/秒的进度事件会把翻看历史的用户不断拽到底
    const l = $('#msgList');
    const atBottom = l.scrollHeight - l.scrollTop - l.clientHeight < 40;
    const keepTop = l.scrollTop;
    // 卡片只属于后台任务（restoreTaskCards 也只恢复 background）：定时任务建卡会在刷新后凭空消失。
    // 无 kind 的事件（旧版负载）按后台兜底建卡，避免卡片功能整体失灵。
    if (evt.kind === 'background' || !evt.kind) renderTaskCard(sid, evt.taskId, t);
    if (evt.type === 'taskResult') {
      // 不整段重绘（continueSession 会清屏+强制滚底，高频任务下页面持续闪动）；
      // 用户停在底部时跟随新消息，翻看历史时不打扰（保持原滚动位置）
      // 终态消息不分 kind：定时任务不建卡，结果仍要可见
      appendSysMsg((t.status === 'done' ? '⏰ ' : '⚠ ') + (evt.kind === 'background' ? '后台任务' : '定时任务')
        + '【' + (t.name || evt.taskId) + '】'
        + taskStatusText(t.status) + (evt.text ? '：' + evt.text : ''));
    }
    if (!atBottom) l.scrollTop = keepTop;    // 进度/终态都不打扰翻历史的用户
    // 抽屉开着时的刷新策略：进度事件直接追写正文（原先每次都 openTaskDrawer→tasks get，
    // 服务端要读全部任务文件+引擎往返，正文 4 次/秒即 4 次请求）；终态才重拉一次对账收尾
    if (state.drawer && state.drawer.tid === evt.taskId) {
      if (evt.type === 'taskProgress') {
        const body = $('#taskDrawerBody');
        if (body) {
          body.textContent += (evt.progressKind === 'tool' ? ('\n🔧 ' + (evt.toolName || 'tool') + '\n') : (evt.text || ''));
          body.scrollTop = body.scrollHeight;
        }
      } else {           // 非进度事件：taskResult 终态重拉收尾；taskStarted 每任务仅一次，顺带对账
        openTaskDrawer(evt.taskId, sid);
      }
    }
  } else {
    v.unread++;                              // 非当前会话唯一未读写入方（侧栏状态图标据此出 ○）
    scheduleRenderSessionList();
    if (evt.type === 'taskResult') toast('🚀 ' + (evt.kind === 'background' ? '后台任务' : '定时任务')
      + '【' + (t.name || evt.taskId) + '】' + taskStatusText(t.status) + '（左侧会话栏可切换）', 'ok');
  }
}
/**
 * 进入会话时恢复该会话的后台任务卡片（页面刷新/切会话后 box 重建，卡片不随历史回来）。
 * 只认 background 类型 + parentSessionId 匹配 + 非 pending 的任务。
 */
async function restoreTaskCards(sid) {
  try {
    const r = await apiCommand('tasks', { sub: 'list' });
    if (!r.success || !Array.isArray(r.data)) return;
    const v = viewOf(sid);
    for (const row of r.data) {
      if (row.kind !== 'background' || row.parentSessionId !== sid) continue;
      if (row.localStatus === 'pending') continue;
      const t = v.tasks[row.taskId] || (v.tasks[row.taskId] = {});
      // 事件已写过（更新）则不覆盖；只补缺失/未知的字段（localStatus 是英文枚举，status 是文案不能用）
      if (!t.name && row.name) t.name = row.name;
      if (!t.status) t.status = row.localStatus || row.status || '';
      renderTaskCard(sid, row.taskId, t);
    }
  } catch (e) { /* 恢复失败静默：不打扰会话进入流程 */ }
}

// ======================== 右侧设置/调试面板（默认隐藏 + 可拖宽） ========================
// 顶栏两个入口：⚙ 设置（Agent/Skill、MCP）/ 🐞 调试（评测/测试、追踪）；Tab 栏只显示当前组的 Tab
let panelGroup = 'settings';                                            // 当前分组（settings | debug）
const PANEL_W_DEFAULT = 420;                                            // 默认宽度（双击把手复位到此值）
const PANEL_W_MIN = 280;                                                // 最小宽度（两个 Tab 标签排得下）
const PANEL_W_KEY = 'tlweb_panelw';                                     // localStorage 键
function panelWMax() { return Math.round(window.innerWidth * 0.7); }    // 上限动态算：保证聊天区不被压没

/** 宽度统一夹取：非法值（NaN/0/负）回退默认，越界夹到 [MIN, 70vw] */
function clampPanelWidth(w) {
  w = Number(w);
  if (!Number.isFinite(w) || w <= 0) w = PANEL_W_DEFAULT;
  return Math.max(PANEL_W_MIN, Math.min(w, panelWMax()));
}
/** 应用面板宽度：写 flex-basis + 记忆到 localStorage */
function setPanelWidth(w) {
  w = clampPanelWidth(w);
  $('#panelPane').style.flexBasis = w + 'px';
  localStorage.setItem(PANEL_W_KEY, String(w));
}
/** 激活指定 Tab：Tab 栏高亮 + 对应 section 显示 */
function showTab(tabId) {
  document.querySelectorAll('#tabBar button').forEach(b => b.classList.toggle('active', b.dataset.tab === tabId));
  document.querySelectorAll('.tab-panel').forEach(p => p.classList.toggle('active', p.id === tabId));
  if (tabId === 'tab-config') loadReloadables();   // 配置 Tab：切到时自动拉可重载模块名单
  if (tabId === 'tab-personal') loadPersonalTools();
}
/** 切换功能组：Tab 栏只显示该组的 Tab，并回到该组第一个 Tab（设置=Agent/Skill，调试=追踪） */
function setPanelGroup(group) {
  const tabs = [...document.querySelectorAll('#tabBar button')];
  const first = tabs.find(b => b.dataset.group === group) || tabs[0];
  panelGroup = first.dataset.group;                                    // 非法 group 回退到首个 Tab 所在组
  tabs.forEach(b => b.classList.toggle('hidden', b.dataset.group !== panelGroup));
  showTab(first.dataset.tab);
}
/** 顶栏入口高亮：面板关时两个都不亮；开时只亮当前组的入口 */
function syncPanelButtons() {
  const open = !$('#panelPane').classList.contains('hidden');
  $('#settingsBtn').classList.toggle('on', open && panelGroup === 'settings');
  $('#debugBtn').classList.toggle('on', open && panelGroup === 'debug');
}
/** 关闭面板：隐藏面板 + 收回聊天区右侧让位 + 熄灭两个入口 */
function closePanel() {
  $('#panelPane').classList.add('hidden');
  $('#chatView').classList.remove('panel-open');
  syncPanelButtons();
}
/** 顶栏开关：点同组入口 = 开/关；面板已开时点另一组 = 切换分组（不关） */
function togglePanel(group) {
  const pane = $('#panelPane');
  if (!pane.classList.contains('hidden') && panelGroup === group) { closePanel(); return; }
  pane.classList.remove('hidden');
  setPanelGroup(group);
  $('#chatView').classList.add('panel-open');               // 会话列右侧空栏让位（见 style.css）
  setPanelWidth(localStorage.getItem(PANEL_W_KEY));         // 打开时应用记忆宽度（此刻夹取，兜住"窗口变小了"）
  syncPanelButtons();
}

// ======================== 事件绑定 ========================
function bindEvents() {
  $('#loginBtn').onclick = doLogin;
  $('#tabLogin').onclick = () => setAuthMode('login');
  $('#tabRegister').onclick = () => setAuthMode('register');
  $('#userTag').onclick = openProfile;
  $('#profileClose').onclick = closeProfile;
  $('#pfSave').onclick = saveProfile;
  $('#pfChangePwd').onclick = changePassword;
  $('#pfAvatarFile').onchange = onAvatarFile;
  $('#loginUser').addEventListener('keydown', e => { if (e.key === 'Enter') doLogin(); });
  $('#loginPwd').addEventListener('keydown', e => { if (e.key === 'Enter') doLogin(); });
  $('#loginPwd2').addEventListener('keydown', e => { if (e.key === 'Enter') doLogin(); });
  $('#regNickname').addEventListener('keydown', e => { if (e.key === 'Enter') doLogin(); });
  $('#loginCaptcha').addEventListener('keydown', e => { if (e.key === 'Enter') doLogin(); });
  $('#captchaImg').onclick = refreshCaptcha;
  $('#logoutBtn').onclick = doLogout;
  $('#sendBtn').onclick = sendMessage;
  $('#stopBtn').onclick = stopChat;
  $('#chatInput').addEventListener('keydown', e => {
    if (e.isComposing || e.keyCode === 229) return;   // IME 组合中不发送
    if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); sendMessage(); }
  });
  $('#streamToggle').onchange = e => { state.streamEnabled = e.target.checked; };
  // 隐藏输入：保留"按会话ID切换"的程序化入口（顶栏已改为显示会话标题）
  $('#sessionId').onchange = e => {
    const v = e.target.value.trim();
    if (v && v !== state.sessionId) { switchSessionView(v); toast('已切换会话ID: ' + v, 'ok'); }
  };
  // 断点提示弹窗：恢复执行（流式）/ 忽略
  $('#cpResumeBtn').onclick = () => {
    $('#checkpointModal').classList.add('hidden');
    resumeCheckpoint();
  };
  $('#cpIgnoreBtn').onclick = () => $('#checkpointModal').classList.add('hidden');
  // 放弃/丢弃断点：pending_approval → 撤销待批审批 + 丢弃断点；普通 checkpoint → 仅丢弃断点。
  // 断点丢弃失败（checkpointDiscarded=false）如实提示——待批卡片可能仍在，重登会再提示
  $('#cpAbandonBtn').onclick = async () => {
    const sid = state.pendingAbandonSessionId;
    const btn = $('#cpAbandonBtn');
    if (!sid || btn.disabled) return;
    btn.disabled = true;   // 在途守卫：双击并发两次会给出一对矛盾提示（"已放弃"与"断点未清理"互串）
    const isApproval = state.pendingAbandonIsApproval;
    try {
      const r = await apiCommand(isApproval ? 'abandonApproval' : 'discardCheckpoint', { sessionId: sid });
      if (!r.success) { toast(r.error || r.message || (isApproval ? '放弃失败' : '丢弃失败'), 'err'); return; }
      $('#checkpointModal').classList.add('hidden');
      state.pendingAbandonSessionId = null;
      state.pendingAbandonIsApproval = false;
      if (r.checkpointDiscarded === false) {
        toast((isApproval ? '已放弃该操作' : '已丢弃断点') + '，但断点未清理：'
          + (r.checkpointError || '待批卡片可能仍在'), 'err');
      } else {
        toast(r.message || (isApproval ? '已放弃该操作，可继续对话' : '已丢弃断点，可继续对话'), 'ok');
      }
    } catch (e) { toast((isApproval ? '放弃失败: ' : '丢弃失败: ') + e.message, 'err'); }
    finally { btn.disabled = false; }
  };
  $('#tabBar').addEventListener('click', e => {
    const btn = e.target.closest('button[data-tab]');
    if (btn) showTab(btn.dataset.tab);
  });
  // 右侧设置/调试面板：顶栏两个入口（设置/调试各一组 Tab）+ 左边缘拖拽调宽 + 双击复位
  $('#settingsBtn').onclick = () => togglePanel('settings');
  $('#debugBtn').onclick = () => togglePanel('debug');
  const resizer = $('#panelResizer');
  resizer.addEventListener('mousedown', e => {
    e.preventDefault();   // 阻止选中文本等默认行为；mousedown 的 preventDefault 不影响 dblclick
    document.body.classList.add('dragging');
    // 面板贴视口右缘：宽 = 视口宽 - 鼠标 x
    const move = ev => setPanelWidth(window.innerWidth - ev.clientX);
    const up = () => {
      document.body.classList.remove('dragging');
      document.removeEventListener('mousemove', move);
      document.removeEventListener('mouseup', up);
      window.removeEventListener('blur', up);
    };
    document.addEventListener('mousemove', move);
    document.addEventListener('mouseup', up);
    window.addEventListener('blur', up);   // 鼠标在窗口外松开时的兜底
  });
  resizer.addEventListener('dblclick', () => setPanelWidth(PANEL_W_DEFAULT));
  $('#apApproveBtn').onclick = () => approveAction('once');
  $('#apApproveRoundBtn').onclick = () => approveAction('round');
  $('#apApproveSessionBtn').onclick = () => approveAction('session');
  $('#apRejectBtn').onclick = rejectAction;
  $('#apCloseBtn').onclick = closeApproval;
  // 顶栏功能图标：定时任务 / 后台任务 / 消息箱（应用级功能 → 浮层；右侧面板留调试/测试）
  $('#tasksBtn').onclick = openTasks;
  $('#bgTasksBtn').onclick = openBgTasks;
  // 顶栏工作流断点浮层（列表/快照/恢复/放弃）
  $('#wfBtn').onclick = openWorkflowRuns;
  $('#wfRefreshBtn').onclick = loadWorkflowRuns;
  $('#wfCloseBtn').onclick = closeWorkflowRuns;
  $('#wfModuleInput').value = localStorage.getItem('tlweb_wf_module') || '';
  $('#wfModuleInput').addEventListener('change', () => {
    localStorage.setItem('tlweb_wf_module', $('#wfModuleInput').value.trim());
    loadWorkflowRuns();
  });
  $('#wfStatusSel').addEventListener('change', loadWorkflowRuns);
  // 图级 HITL 审批浮层
  $('#wfApproveBtn').onclick = approveWorkflowRun;
  $('#wfApproveRejectBtn').onclick = rejectWorkflowRun;
  $('#wfApproveLaterBtn').onclick = dismissWorkflowApproval;
  $('#inboxBtn').onclick = openInbox;
  // 消息箱单条删除（列表动态渲染 → 容器级委托）
  $('#inboxBox').addEventListener('click', e => {
    const btn = e.target.closest('.inbox-del');
    if (btn) deleteInbox({ id: btn.dataset.id });
  });
  // 自动运行开关 + 授权面板（顶栏）
  $('#autoBtn').onclick = toggleAuto;
  $('#permBtn').onclick = openPermissions;
  // 参数弹框：点遮罩关闭
  $('#paramModal').addEventListener('click', e => {
    if (e.target === $('#paramModal')) $('#paramModal').classList.add('hidden');
  });
  // 任务/后台任务/消息箱浮层：点遮罩关闭
  $('#tasksModal').addEventListener('click', e => { if (e.target === $('#tasksModal')) closeTasks(); });
  $('#bgTasksModal').addEventListener('click', e => { if (e.target === $('#bgTasksModal')) closeBgTasks(); });
  $('#wfModal').addEventListener('click', e => { if (e.target === $('#wfModal')) closeWorkflowRuns(); });
  // 审批浮层：只能由「同意/拒绝/稍后」明确操作关闭；点遮罩不关闭（防误点丢决策）
  $('#inboxModal').addEventListener('click', e => { if (e.target === $('#inboxModal')) closeInbox(); });
  $('#permModal').addEventListener('click', e => { if (e.target === $('#permModal')) closePermissions(); });
  // 资料弹框：点遮罩关闭（同时重置未提交的头像/密码输入）
  $('#profileModal').addEventListener('click', e => {
    if (e.target === $('#profileModal')) closeProfile();
  });
  // ESC 保命键：按一次关一个"信息类"弹框（审批框除外——需在场决策，误关会让任务悬置等超时）
  document.addEventListener('keydown', e => {
    if (e.key !== 'Escape') return;
    if (!$('#bgTasksModal').classList.contains('hidden')) { closeBgTasks(); return; }
    if (!$('#tasksModal').classList.contains('hidden')) { closeTasks(); return; }
    if (!$('#wfModal').classList.contains('hidden')) { closeWorkflowRuns(); return; }
    // 审批浮层不响应 ESC：必须明确选择同意/拒绝/稍后
    if (!$('#inboxModal').classList.contains('hidden')) { closeInbox(); return; }
    if (!$('#permModal').classList.contains('hidden')) { closePermissions(); return; }
    if (!$('#profileModal').classList.contains('hidden')) { closeProfile(); return; }
    if (!$('#checkpointModal').classList.contains('hidden')) { $('#checkpointModal').classList.add('hidden'); return; }
    if (state.drawer) { state.drawer = null; $('#taskDrawer').classList.add('hidden'); return; }
    if (!$('#panelPane').classList.contains('hidden')) { closePanel(); }
  });
  // 通用确认弹框
  $('#cfOkBtn').onclick = () => closeConfirm(true);
  $('#cfCancelBtn').onclick = () => closeConfirm(false);
  $('#confirmModal').addEventListener('click', e => {
    if (e.target === $('#confirmModal')) closeConfirm(false);
  });
  // 任务卡片按钮：body 级委托一次（卡片随任务事件动态增删，且各会话 box 会重建）
  document.addEventListener('click', async e => {
    const open = e.target.closest('.tc-open');
    if (open) { openTaskDrawer(open.dataset.tid, state.sessionId); return; }
    const stop = e.target.closest('.tc-stop');
    if (stop) {
      const r = await apiCommand('tasks', { sub: 'stop', task_id: stop.dataset.tid });
      if (r && r.success) { toast('已请求停止任务', 'ok'); refreshSessionList(); }
      else toast('[错误] ' + ((r && (r.error || r.message)) || '停止失败'), 'err');
      return;
    }
  });
  // 任务详情抽屉（body 级容器，见 chat.html #taskDrawer）
  $('#tdClose').onclick = () => { state.drawer = null; $('#taskDrawer').classList.add('hidden'); };
  $('#tdStop').onclick = async () => {
    if (!state.drawer) return;
    const r = await apiCommand('tasks', { sub: 'stop', task_id: state.drawer.tid });
    if (r && r.success) { toast('已请求停止任务', 'ok'); refreshSessionList(); }
    else toast('[错误] ' + ((r && (r.error || r.message)) || '停止失败'), 'err');
  };
  bindUpload();
  bindTodoBar();
  bindPasswordEyes();
}

document.addEventListener('DOMContentLoaded', () => {
  bindEvents();
  initSession();
});

// ======================== 顶栏图标 / 定时任务 / 消息箱 ========================

/** 定时任务浮层 */
function openTasks() { $('#tasksModal').classList.remove('hidden'); loadTasks(); }
function closeTasks() { $('#tasksModal').classList.add('hidden'); }
/** 消息箱浮层 */
function openInbox() { $('#inboxModal').classList.remove('hidden'); loadInbox(); }
function closeInbox() { $('#inboxModal').classList.add('hidden'); }

/** 更新消息箱未读角标（0 隐藏） */
function updateInboxBadge(n) {
  const b = $('#inboxBadge');
  if (!b) return;
  if (n > 0) { b.textContent = n > 99 ? '99+' : String(n); b.classList.remove('hidden'); }
  else b.classList.add('hidden');
}

/** 拉取未读数并更新角标（登录后/收到 inbox 事件时调用） */
async function refreshInboxBadge() {
  try {
    const r = await apiCommand('inboxList', {});
    if (r.success && r.data) updateInboxBadge(r.data.unread || 0);
  } catch (e) { /* 未登录等场景静默 */ }
}

// 消息类别：复用消息的 source 字段（task/approval），其余归 system——无需改表
const INBOX_CATS = [['all', '全部'], ['task', '任务'], ['approval', '审批'], ['system', '系统']];
let inboxCategory = 'all';
function inboxCatOf(source) { return source === 'task' || source === 'approval' ? source : 'system'; }
function inboxCatLabel(cat) { return { task: '任务', approval: '审批', system: '系统' }[cat] || '系统'; }

/** 类别筛选条：类别 + 总数（未读数），当前类别高亮 */
function renderInboxCats(d) {
  const el = $('#inboxCats');
  const counts = d.counts || {};
  el.innerHTML = '';
  INBOX_CATS.forEach(([key, label]) => {
    const c = key === 'all' ? { total: d.total || 0, unread: d.unread || 0 } : (counts[key] || {});
    const b = document.createElement('button');
    b.className = key === inboxCategory ? 'on' : '';
    b.dataset.cat = key;
    b.textContent = label + ' ' + (c.total || 0) + ((c.unread || 0) > 0 ? ' · ' + c.unread + '未读' : '');
    b.onclick = () => { inboxCategory = key; loadInbox(); };
    el.appendChild(b);
  });
}

/** 单条消息：类别标签 + 来源/时间 + 正文 + 删除 */
function renderInboxRow(m) {
  const cat = inboxCatOf(m.source);
  const row = document.createElement('div');
  row.className = 'inbox-row' + (m.is_read ? ' read' : '');
  const main = document.createElement('div');
  main.className = 'inbox-main';
  const meta = document.createElement('div');
  meta.className = 'inbox-meta';
  const tag = document.createElement('span');
  tag.className = 'inbox-cat ' + cat;
  tag.textContent = inboxCatLabel(cat);
  meta.appendChild(tag);
  const src = cat === 'task' ? '⏰ ' + (m.task_id || '定时任务')
            : cat === 'approval' ? '审批 ' + (m.task_id || '通知')
            : '系统通知';
  const info = document.createElement('span');
  info.textContent = src + (m.created_at ? ' · ' + fmtTs(Number(m.created_at)) : '');
  meta.appendChild(info);
  main.appendChild(meta);
  const text = document.createElement('div');
  text.className = 'inbox-text';
  text.textContent = String(m.text || '');
  main.appendChild(text);
  row.appendChild(main);
  const del = document.createElement('button');
  del.className = 'inbox-del';
  del.dataset.id = m.id;
  del.title = '删除这条消息';
  del.textContent = '删除';
  row.appendChild(del);
  return row;
}

/** 消息箱面板：类别筛选 + 列表 + 标记已读/删除 */
async function loadInbox() {
  const box = $('#inboxBox');
  try {
    const r = await apiCommand('inboxList', { category: inboxCategory });
    if (!r.success) { box.innerHTML = '<div class="muted">加载失败: ' + esc(r.error || r.message || '') + '</div>'; return; }
    const d = r.data || {};
    const list = d.list || [];
    updateInboxBadge(d.unread || 0);
    renderInboxCats(d);
    if (!list.length) {
      box.innerHTML = '<div class="muted">' + (inboxCategory === 'all' ? '消息箱为空' : '该类别暂无消息') + '</div>';
      return;
    }
    const wrap = document.createElement('div');
    list.forEach(m => wrap.appendChild(renderInboxRow(m)));
    box.innerHTML = '';
    box.appendChild(wrap);
  } catch (e) {
    box.innerHTML = '<div class="muted">加载异常: ' + esc(e.message) + '</div>';
  }
}

/** 全部标记已读 */
async function readAllInbox() {
  try {
    await apiCommand('inboxRead', {});
    loadInbox();
  } catch (e) { toast('操作失败: ' + e.message, 'err'); }
}

/** 删除消息（单条 / 已读 / 全部）；成功后刷新列表与角标 */
async function deleteInbox(params, okText) {
  try {
    const r = await apiCommand('inboxDelete', params);
    if (!r.success) { toast(r.error || r.message || '删除失败', 'err'); return; }
    updateInboxBadge((r.data || {}).unread || 0);
    loadInbox();
    if (okText) toast(okText, 'ok');
  } catch (e) { toast('删除失败: ' + e.message, 'err'); }
}

async function deleteReadInbox() {
  const ok = await confirmDialog('删除全部已读消息？', '已读消息删除后不可恢复（未读消息保留）。', '删 除');
  if (ok) deleteInbox({ scope: 'read' }, '已删除全部已读消息');
}

async function clearInbox() {
  const ok = await confirmDialog('清空消息箱？', '全部消息（含未读）删除后不可恢复。', '清 空');
  if (ok) deleteInbox({ scope: 'all' }, '消息箱已清空');
}

/** 定时任务面板：列表 + 行内 暂停/恢复/删除（与控制台 /tasks 同语义）。
 *  只显示定时任务：后台任务有专属面板（🚀 后台任务），不在此重复；LLM 的 op=list 仍是全量。 */
async function loadTasks() {
  const box = $('#tasksBox');
  try {
    const r = await apiCommand('tasks', { sub: 'list' });
    if (!r.success) { box.innerHTML = '<div class="muted">' + esc(r.error || r.message || '加载失败') + '</div>'; return; }
    const all = (r.data || []);
    const list = all.filter(t => t.kind !== 'background');
    if (!list.length) {
      box.innerHTML = '<div class="muted">' + esc(all.length
        ? '当前没有定时任务（后台任务请在「🚀 后台任务」面板查看）'
        : (r.message || '当前没有定时任务')) + '</div>';
      return;
    }
    // renderTable 约定：headers = [[key, 显示名], ...]，rows = {key: 值} 对象
    const headers = [['taskId', '任务ID'], ['status', '状态'], ['schedule', '调度'],
                     ['content', '提示词/内容'], ['executedCount', '已执行'], ['_op', '操作']];
    const rows = list.map(t => {
      // 提示词优先取 prompt（agent 型）；message 型显示 目标模块.动作
      const content = t.prompt && t.prompt.length ? t.prompt
                    : (t.module ? (t.module + '.' + (t.action || '')) : (t.content || ''));
      return {
        taskId: t.taskId,
        status: t.status || '',
        schedule: t.schedule || '',
        content: content,
        executedCount: t.executedCount == null ? 0 : t.executedCount,
        _op: ''
      };
    });
    const wrap = document.createElement('div');
    renderTable(wrap, headers, rows, null);
    // 行内操作按钮（暂停/恢复/删除）
    const trs = wrap.querySelectorAll('table.tbl tr');
    list.forEach((t, idx) => {
      const tr = trs[idx + 1];
      if (!tr) return;
      const cell = tr.lastElementChild;
      cell.innerHTML = '';
      const mk = (label, sub, cls) => {
        const b = document.createElement('button');
        b.textContent = label; b.style.marginRight = '4px';
        if (cls) b.className = cls;
        b.onclick = async () => {
          const rr = await apiCommand('tasks', { sub: sub, task_id: t.taskId });
          toast(rr.success ? (rr.message || 'ok') : ('失败: ' + (rr.error || rr.message || '')), rr.success ? 'ok' : 'err');
          loadTasks();
        };
        return b;
      };
      if (t.enabled) cell.appendChild(mk('暂停', 'stop'));
      else cell.appendChild(mk('恢复', 'resume'));
      cell.appendChild(mk('删除', 'delete'));
    });
    box.innerHTML = '';
    box.appendChild(wrap);
    const hint = document.createElement('div');
    hint.className = 'muted';
    hint.textContent = '任务结果：在线时推送到当前会话；离线时进消息箱';
    box.appendChild(hint);
  } catch (e) {
    box.innerHTML = '<div class="muted">加载异常: ' + esc(e.message) + '</div>';
  }
}

// ======================== 后台任务面板（跨会话查看全部后台任务） ========================
// 与定时任务面板同数据源（tasks list 全量），只保留 kind=background；数据含
// startedAt/finishedAt（epoch 毫秒，未跑过为 0）与 running（运行态标记，后端任务表）。
let bgTasksTimer = null;
let bgDetailOpen = null;   // 当前展开明细行的 taskId（null=全部收起）；5s 自刷新重绘时按它恢复明细
let bgLastRows = [];       // 最近一次渲染的行数据（「查看」就地插入明细时本地取数，不额外发请求）
function openBgTasks() { $('#bgTasksModal').classList.remove('hidden'); loadBgTasks(); }
function closeBgTasks() {
  $('#bgTasksModal').classList.add('hidden');
  if (bgTasksTimer) { clearInterval(bgTasksTimer); bgTasksTimer = null; }
}
async function loadBgTasks() {
  const box = $('#bgTasksBox');
  if (!box) return;
  try {
    const r = await apiCommand('tasks', { sub: 'list' });
    if (!r.success) {
      box.innerHTML = '<div class="fail-msg">✗ ' + esc(r.error || r.message || '加载失败') + '</div>';
      return;
    }
    const rows = (r.data || []).filter(x => x.kind === 'background');
    renderBgTasks(rows);
    // 打开期间每 5s 自刷新（运行时长/状态走动）；关闭即停
    if (bgTasksTimer) clearInterval(bgTasksTimer);
    bgTasksTimer = setInterval(() => {
      if ($('#bgTasksModal').classList.contains('hidden')) { closeBgTasks(); return; }
      loadBgTasks();
    }, 5000);
  } catch (e) {
    box.innerHTML = '<div class="fail-msg">✗ ' + esc(e.message) + '</div>';
  }
}
/** 毫秒时长 → 人话（秒/分秒/时分） */
function fmtDur(ms) {
  if (ms == null || ms < 0) return '';
  const s = Math.floor(ms / 1000);
  if (s < 60) return s + ' 秒';
  const m = Math.floor(s / 60);
  if (m < 60) return m + ' 分 ' + (s % 60) + ' 秒';
  return Math.floor(m / 60) + ' 小时 ' + (m % 60) + ' 分';
}
function renderBgTasks(rows) {
  const box = $('#bgTasksBox');
  bgLastRows = rows;
  if (bgDetailOpen && !rows.some(x => x.taskId === bgDetailOpen)) bgDetailOpen = null;   // 任务被删→收起明细
  if (!rows.length) { box.innerHTML = '<div class="empty">暂无后台任务</div>'; return; }
  const now = Date.now();
  rows.sort((a, b) => (b.startedAt || 0) - (a.startedAt || 0));   // 新的在前
  let h = '<table class="tbl"><tr><th>任务</th><th>状态</th><th>启动时间</th><th>运行时长</th><th>操作</th></tr>';
  const liveOpen = [];   // 展开明细的运行中任务：innerHTML 落 DOM 后再补拉实时快照
  rows.forEach(t => {
    const running = bgRunning(t);
    const start = t.startedAt ? fmtTs(t.startedAt) : '—';
    const dur = t.startedAt ? fmtDur((running ? now : (t.finishedAt || now)) - t.startedAt) : '—';
    const name = esc(t.name || t.taskId);
    const p = t.prompt || '';
    const content = esc(p.length > 60 ? p.slice(0, 60) + '…' : p);
    h += '<tr data-tid="' + esc(t.taskId) + '">'
      + '<td title="' + esc(p) + '"><b>' + name + '</b><div class="sess-meta">' + content + '</div></td>'
      + '<td>' + esc(t.status || '') + '</td>'
      + '<td>' + esc(start) + '</td>'
      + '<td>' + esc(dur) + (running ? ' <span class="dot-ok">●</span>' : '') + '</td>'
      + '<td>'
      + '<button onclick="bgTaskView(\'' + esc(t.taskId) + '\')">查看</button> '
      + (running ? '<button onclick="bgTaskStop(\'' + esc(t.taskId) + '\')">停止</button> ' : '')
      + '<button class="del" onclick="bgTaskDelete(\'' + esc(t.taskId) + '\')">删除</button>'
      + '</td></tr>';
    // 展开中的明细行紧跟任务行之后（刷新重绘时按 bgDetailOpen 恢复）
    if (t.taskId === bgDetailOpen) {
      h += bgDetailRowHtml(t, now);
      if (running) liveOpen.push(t);
    }
  });
  box.innerHTML = h + '</table>';
  liveOpen.forEach(bgFillLive);   // 明细就位后再拉快照（只在展开时发 get）
}
/** 后台任务是否运行中（list/get 的 running 标记 或 本地状态枚举） */
function bgRunning(t) { return t.running === true || t.localStatus === 'running'; }
/** 明细正文：头部元信息 + 按状态分支的结果/错误/快照（全部 esc 转义） */
function bgDetailInner(t, now) {
  const running = bgRunning(t);
  const dur = t.startedAt ? fmtDur((running ? now : (t.finishedAt || now)) - t.startedAt) : '';
  let h = '<div class="sess-meta">状态：' + esc(t.status || '') + ' ｜ 耗时：' + esc(dur || '—')
        + ' ｜ 执行会话：' + esc(t.execSession || '—') + '</div>';
  if (running) {
    // 实时快照：先占位，bgFillLive 异步拉 tasks get 填充（完整过程在发起会话的任务卡片抽屉里）
    h += '<div class="sess-meta">【实时快照】</div>'
       + '<pre class="out" id="bgd_live_' + esc(t.taskId) + '">加载中…</pre>'
       + '<div class="sess-meta">完整过程可在发起会话的任务卡片里查看</div>';
  } else if (t.localStatus === 'done') {
    h += '<pre class="out">' + esc(t.resultText ? t.resultText : '（无输出）') + '</pre>';
  } else {   // 失败/已停止/已中断（及未知终态）：错误原因 + 部分输出
    if (t.errorText) h += '<pre class="out">' + esc(t.errorText) + '</pre>';
    if (t.progressSnapshot) h += '<div class="sess-meta">【部分输出】</div><pre class="out">' + esc(t.progressSnapshot) + '</pre>';
    if (!t.errorText && !t.progressSnapshot) h += '<pre class="out">（无输出）</pre>';
  }
  return h;
}
/** 明细整行（id=bgd_<tid>：点击收起 / 刷新恢复都按它定位） */
function bgDetailRowHtml(t, now) {
  return '<tr class="bg-detail" id="bgd_' + esc(t.taskId) + '"><td colspan="5">' + bgDetailInner(t, now) + '</td></tr>';
}
/** 「查看」：展开/收起明细行。展开就地插入（用最近一次数据，不重拉列表）；运行中再异步补实时快照 */
function bgTaskView(tid) {
  const openEl = document.getElementById('bgd_' + tid);
  if (bgDetailOpen === tid || openEl) {           // 再点一次→收起
    bgDetailOpen = null;
    if (openEl) openEl.remove();
    return;
  }
  bgDetailOpen = tid;
  const t = bgLastRows.find(x => x.taskId === tid);
  const rowEl = Array.from(document.querySelectorAll('#bgTasksBox tr[data-tid]')).find(r => r.dataset.tid === tid);
  if (!t || !rowEl) { loadBgTasks(); return; }    // 数据缺失兜底：整表重拉（渲染时按 bgDetailOpen 展开）
  rowEl.insertAdjacentHTML('afterend', bgDetailRowHtml(t, Date.now()));
  bgFillLive(t);
}
/** 运行中任务：tasks get 拉 liveSnapshot 填进已展开的明细行（仅明细打开时调用，5s 刷新重绘会重新触发） */
async function bgFillLive(t) {
  if (!bgRunning(t)) return;
  const pre = document.getElementById('bgd_live_' + t.taskId);
  if (!pre) return;                               // 明细没展开：不发请求
  try {
    const r = await apiCommand('tasks', { sub: 'get', task_id: t.taskId });
    const cur = document.getElementById('bgd_live_' + t.taskId);   // 期间可能被收起/重绘
    if (!cur) return;
    if (!r || !r.success || !r.data) { cur.textContent = '（快照获取失败：' + ((r && (r.error || r.message)) || '未知错误') + '）'; return; }
    cur.textContent = r.data.liveSnapshot || '（暂无输出）';
  } catch (e) {
    const cur = document.getElementById('bgd_live_' + t.taskId);
    if (cur) cur.textContent = '（快照获取失败：' + e.message + '）';
  }
}
async function bgTaskStop(tid) {
  const r = await apiCommand('tasks', { sub: 'stop', task_id: tid });
  if (r && r.success) { toast('已请求停止任务', 'ok'); refreshSessionList(); }
  else toast('[错误] ' + ((r && (r.error || r.message)) || '停止失败'), 'err');
  loadBgTasks();
}
async function bgTaskDelete(tid) {
  // 自绘确认弹框（全局单例 #confirmModal；window.confirm 会卡住 Playwright/自动化，项目已有统一弹框）
  const ok = await confirmDialog('删除后台任务？',
    '删除后台任务 ' + tid + '？任务记录删除；各会话里对应的任务卡片一并移除，已产生的结果消息保留。', '删 除');
  if (!ok) return;
  const r = await apiCommand('tasks', { sub: 'delete', task_id: tid });
  if (!r || !r.success) { toast('[错误] ' + ((r && (r.error || r.message)) || '删除失败'), 'err'); return; }
  // 同步移除各会话里的本地卡片（含脱离 DOM 的后台会话视图）
  Object.keys(state.sessions).forEach(sid => {
    const v = state.sessions[sid];
    if (v && v.tasks && v.tasks[tid]) {
      delete v.tasks[tid];
      const el = v.box.querySelector('#tc_' + CSS.escape(tid));
      if (el) el.remove();
    }
  });
  toast('已删除任务', 'ok');
  loadBgTasks(); refreshSessionList();
}

// ======================== 工作流断点管理（顶栏 🧩） ========================
// 后端复用 agentService 的 workflow action（list/modules/trace/resume/abort），
// 经 /api/command 转发（CSRF 由 command action 覆盖）。
let wfRunsTimer = null;
let wfListSeq = 0;
let wfRowsCache = [];
let wfResumingThreadId = null;   // 同一时间只允许一个恢复（防双击/多行并发）
let wfFamilyByName = {};         // 实例名(workflow_name) → 家族名（注册表 key），列表行操作优先用它

const WF_STATUS_TEXT = {
  RUNNING: '执行中', INTERRUPTED: '已中断', PARTIAL: '部分完成', TIMEOUT: '超时',
  FAILED: '失败', COMPLETED: '已完成', ABORTED: '已放弃', EXPIRED: '已过期'
};
// 可恢复状态：RUNNING=本进程正在执行（后端拒绝）；COMPLETED/ABORTED/EXPIRED 终态
const WF_RESUMABLE = new Set(['INTERRUPTED', 'PARTIAL', 'TIMEOUT', 'FAILED']);

function wfModule() {
  const el = $('#wfModuleInput');
  return el ? el.value.trim() : '';
}

/** 列表行操作的模块参数：手填优先；否则用 modules 列表把实例名映射成家族名
 *  （run.workflow_name 存的是实例名 poemWorkflow，注册表 key 是 aiagent_master:poemWorkflow）。 */
function moduleForRow(row) {
  const typed = wfModule();
  if (typed) return typed;
  const name = String((row && row.workflow_name) || '');
  return wfFamilyByName[name] || name;
}

function openWorkflowRuns() {
  $('#wfModal').classList.remove('hidden');
  loadWorkflowModules();
  loadWorkflowRuns();
  if (wfRunsTimer) clearInterval(wfRunsTimer);
  // 打开期间 5s 轮询（恢复中暂停，避免与长请求交错）
  wfRunsTimer = setInterval(() => {
    if (!wfResumingThreadId && !$('#wfModal').classList.contains('hidden')) loadWorkflowRuns();
  }, 5000);
}

function closeWorkflowRuns() {
  $('#wfModal').classList.add('hidden');
  if (wfRunsTimer) { clearInterval(wfRunsTimer); wfRunsTimer = null; }
}

async function loadWorkflowModules() {
  try {
    const r = await apiCommand('workflow', { sub: 'modules' });
    if (!r || !r.success || !Array.isArray(r.data)) return;
    const dl = $('#wfModuleList');
    dl.innerHTML = '';
    wfFamilyByName = {};
    for (const it of r.data) {
      if (!it || !it.familyName) continue;
      if (it.name) wfFamilyByName[it.name] = it.familyName;
      const opt = document.createElement('option');
      opt.value = it.familyName;
      opt.label = it.name || it.familyName;
      dl.appendChild(opt);
    }
  } catch (e) { /* 下拉只是便利功能，失败不阻断列表 */ }
}

async function loadWorkflowRuns() {
  const seq = ++wfListSeq;
  const box = $('#wfBox');
  const keepScroll = box.scrollTop;
  try {
    const params = { sub: 'list' };
    const mod = wfModule();
    if (mod) params.module = mod;
    const status = $('#wfStatusSel') ? $('#wfStatusSel').value : '';
    if (status) params.status = status;
    const r = await apiCommand('workflow', params);
    if (seq !== wfListSeq) return;   // 弃旧响应（手动刷新与轮询可能乱序）
    if (!r || !r.success) {
      box.innerHTML = '';
      const div = document.createElement('div');
      div.className = 'muted';
      div.textContent = (r && (r.error || r.message)) || '加载工作流运行记录失败';
      box.appendChild(div);
      return;
    }
    wfRowsCache = Array.isArray(r.data) ? r.data : [];
    renderWorkflowRuns(wfRowsCache);
    box.scrollTop = keepScroll;
  } catch (e) {
    if (seq === wfListSeq) toast('[错误] ' + e.message, 'err');
  }
}

function renderWorkflowRuns(rows) {
  const box = $('#wfBox');
  box.innerHTML = '';
  if (!rows.length) {
    const div = document.createElement('div');
    div.className = 'muted';
    div.textContent = '（无运行记录；检查该工作流是否 checkpointEnabled=true，或先发一条消息完成工具注册）';
    box.appendChild(div);
    return;
  }
  const table = document.createElement('table');
  table.className = 'tbl';
  const head = document.createElement('tr');
  ['thread_id', '工作流', '状态', '快照数', '更新时间', '操作'].forEach(h => {
    const th = document.createElement('th');
    th.textContent = h;
    head.appendChild(th);
  });
  table.appendChild(head);
  for (const row of rows) {
    const tr = document.createElement('tr');
    const tid = String(row.thread_id || '');
    const st = String(row.status || '');
    const mod = String(row.workflow_name || '');
    const tdTid = document.createElement('td');
    tdTid.textContent = tid.length > 18 ? tid.slice(0, 18) + '…' : tid;
    tdTid.title = tid;
    tr.appendChild(tdTid);
    const tdWf = document.createElement('td');
    tdWf.textContent = mod;
    tr.appendChild(tdWf);
    const tdSt = document.createElement('td');
    const span = document.createElement('span');
    span.className = 'wf-status wf-' + st.toLowerCase();
    span.textContent = (WF_STATUS_TEXT[st] || st) + (Number(row.degraded) ? '（降级）' : '');
    tdSt.appendChild(span);
    tr.appendChild(tdSt);
    const tdSeq = document.createElement('td');
    tdSeq.textContent = row.last_seq != null ? String(row.last_seq) : '-';
    tr.appendChild(tdSeq);
    const tdTime = document.createElement('td');
    tdTime.textContent = row.updated_at ? fmtTs(row.updated_at) : '-';
    tr.appendChild(tdTime);
    const tdOps = document.createElement('td');
    const bTrace = document.createElement('button');
    bTrace.className = 'ghost';
    bTrace.textContent = '快照';
    bTrace.onclick = () => doWfTrace(tid, moduleForRow(row));
    tdOps.appendChild(bTrace);
    if (WF_RESUMABLE.has(st)) {
      const bResume = document.createElement('button');
      bResume.className = 'primary';
      bResume.textContent = wfResumingThreadId === tid ? '恢复中…' : '恢复';
      bResume.disabled = !!wfResumingThreadId;
      bResume.onclick = () => doWfResume(row);
      tdOps.appendChild(bResume);
      const bAbort = document.createElement('button');
      bAbort.className = 'del';
      bAbort.textContent = '放弃';
      bAbort.disabled = !!wfResumingThreadId;
      bAbort.onclick = () => doWfAbort(row);
      tdOps.appendChild(bAbort);
    }
    // 分叉：从最新快照复制一条新 run（之后可在列表里恢复）；执行中的 run 不允许（快照在变）
    const bFork = document.createElement('button');
    bFork.className = 'ghost';
    bFork.textContent = '分叉';
    bFork.title = '从最新快照分叉出新 run（为新 run 后可在列表继续恢复）';
    bFork.disabled = st === 'RUNNING';
    bFork.onclick = () => doWfFork(row);
    tdOps.appendChild(bFork);
    tr.appendChild(tdOps);
    table.appendChild(tr);
  }
  box.appendChild(table);
}

async function doWfTrace(threadId, moduleName) {
  try {
    const params = { sub: 'trace', threadId: threadId, full: true };
    const mod = moduleName || wfModule();
    if (mod) params.module = mod;
    const r = await apiCommand('workflow', params);
    if (!r || !r.success) {
      toast((r && (r.error || r.message)) || '读取快照失败', 'err');
      return;
    }
    const entries = Array.isArray(r.data) ? r.data : [];
    let text = entries.length ? 'seq\treason\tnode\t时间\n' : '（无快照）';
    let budget = 200 * 1024;   // payload 总量上限：超长工作流也不至于卡死弹框
    for (const e of entries) {
      text += (e.seq != null ? e.seq : '-') + '\t' + (e.reason || '-') + '\t'
            + (e.node_id || '-') + '\t' + (e.created_at ? fmtTs(e.created_at) : '-') + '\n';
      if (e.payload != null) {
        let p = String(e.payload);
        if (p.length > 4096) p = p.slice(0, 4096) + '…（已截断）';
        if (budget - p.length <= 0) { text += '[payload 总量超限，后续省略]\n'; break; }
        budget -= p.length;
        text += '  payload: ' + p + '\n';
      }
    }
    showViewModal('工作流快照 ' + threadId, text);   // textContent 渲染，payload 中的 HTML 不会执行
  } catch (e) {
    toast('[错误] ' + e.message, 'err');
  }
}

async function doWfResume(row) {
  const threadId = String(row.thread_id || '');
  const mod = moduleForRow(row);
  if (!threadId || wfResumingThreadId) { toast('已有恢复在进行中', 'err'); return; }
  const ok = await confirmDialog('恢复工作流',
    '从最近快照恢复 ' + threadId + '？\n已完成节点不会重跑；中断瞬间在跑的节点会重跑，其副作用可能重复。\n恢复期间该会话暂不能发送消息。', '恢复到该会话');
  if (!ok) return;
  // 目标会话优先 root_session_id（嵌套/合成会话 wf_节点:父 不可直接路由）
  const targetSid = String(row.root_session_id || row.session_id || '');
  const knownView = targetSid ? state.sessions[targetSid] : null;
  if (knownView) {
    closeWorkflowRuns();   // 模态框会挡住聊天窗，恢复前必须关掉才能看到节点进度
    switchSessionView(targetSid);
    viewOf(targetSid).workflowResuming = true;
    applySendState(viewOf(targetSid));
  } else {
    // 视图未加载时绝不走 continue（会触发会话断点续跑、重调工作流）：只等结果摘要
    toast('该运行所属会话未在本页打开，恢复过程不显示实时进度', 'err');
  }
  wfResumingThreadId = threadId;
  renderWorkflowRuns(wfRowsCache);
  const params = { sub: 'resume', threadId: threadId };
  if (mod) params.module = mod;
  let interrupted = false;
  try {
    let r = await apiCommand('workflow', params);
    // 审批节点暂停：resume 会被拒绝，改走 approve（显式批准）同步续跑
    if (r && !r.success && String(r.error || '').includes('workflowApprove')) {
      params.sub = 'approve';
      r = await apiCommand('workflow', params);
    }
    if (!r || !r.success) {
      toast((r && (r.error || r.message)) || '恢复请求失败', 'err');
    } else {
      const data = r.data || {};
      // 面板恢复遇到审批节点会自动改走 approve：完成结果已写回会话，聊天里可见
      if (params.sub === 'approve' && handleWorkflowApproveResult(data, '工作流审批结果')) {
        // 已在聊天/提示中呈现；finally 会刷新列表
      } else {
        const okResult = !!data.result;   // 顶层 success 只代表命令执行；以 data.result 判工作流成败
        const text = '状态: ' + (okResult ? '完成' : '部分完成/失败') + '\n'
          + '消息: ' + (data.message || '') + '\n'
          + (data.uncertainNodes && data.uncertainNodes.length
              ? 'UNCERTAIN（已重跑，副作用可能重复）: ' + data.uncertainNodes.join(', ') + '\n' : '')
          + (data.response ? '\n' + data.response : '');
        showViewModal('工作流恢复结果', text);
        toast(okResult ? '工作流已恢复完成' : '工作流恢复结束（部分完成/失败）', okResult ? 'ok' : 'err');
      }
    }
  } catch (e) {
    interrupted = true;
    toast('请求中断，恢复可能仍在后台执行，请刷新列表确认', 'err');
  } finally {
    wfResumingThreadId = null;
    const v = targetSid ? state.sessions[targetSid] : null;
    if (v && !interrupted) { v.workflowResuming = false; applySendState(v); }
    if (interrupted) setTimeout(() => settleWorkflowResumeFlag(threadId, targetSid, mod), 800);
    loadWorkflowRuns();
  }
}

/** 恢复请求中断后的收口：以列表状态为准（仍 RUNNING 保持 workflowResuming，其余清除）。 */
async function settleWorkflowResumeFlag(threadId, sid, moduleName) {
  try {
    const params = { sub: 'list' };
    if (moduleName) params.module = moduleName;
    const r = await apiCommand('workflow', params);
    if (!r || !r.success || !Array.isArray(r.data)) return;   // 查询失败保留 flag，等用户刷新
    const row = r.data.find(x => String(x.thread_id) === threadId);
    const st = row ? String(row.status || '') : '';
    const v = sid ? state.sessions[sid] : null;
    if (v && st !== 'RUNNING') { v.workflowResuming = false; applySendState(v); }
  } catch (e) { /* 保留，等下次列表刷新 */ }
}

async function doWfFork(row) {
  const threadId = String(row.thread_id || '');
  const seq = row.last_seq != null ? String(row.last_seq) : '';
  const ok = await confirmDialog('分叉运行',
    '从 ' + threadId + ' 的最新快照（seq=' + (seq || '?') + '）分叉出新 run？\n'
    + '新 run 为 INTERRUPTED，可在列表里继续恢复；原 run 不受影响。', '分 叉');
  if (!ok) return;
  try {
    const params = { sub: 'fork', threadId: threadId };
    if (seq) params.seq = Number(seq);
    const mod = moduleForRow(row);
    if (mod) params.module = mod;
    const r = await apiCommand('workflow', params);
    if (!r || !r.success) {
      toast((r && (r.error || r.message)) || '分叉失败', 'err');
      return;
    }
    const d = r.data || {};
    toast('已分叉: ' + (d.threadId || ''), 'ok');
    loadWorkflowRuns();
  } catch (e) { toast('[错误] ' + e.message, 'err'); }
}

async function doWfAbort(row) {
  const threadId = String(row.thread_id || '');
  const ok = await confirmDialog('放弃运行',
    '把 ' + threadId + ' 标记为放弃？\n只标记状态、不终止正在执行的任务；之后不能再恢复。', '放 弃');
  if (!ok) return;
  try {
    const params = { sub: 'abort', threadId: threadId };
    const mod = moduleForRow(row);
    if (mod) params.module = mod;
    const r = await apiCommand('workflow', params);
    toast((r && (r.success ? r.message : (r.error || r.message))) || '放弃失败',
          r && r.success ? 'ok' : 'err');
    loadWorkflowRuns();
  } catch (e) { toast('[错误] ' + e.message, 'err'); }
}

// ---- 审批节点浮层（msgBus workflowApproval → 批准=approve / 拒绝=reject；旧事件走 resume/abort） ----
let currentWorkflowApproval = null;

function showWorkflowApproval(evt) {
  currentWorkflowApproval = evt;
  // 审批要能被看到：结果查看弹框（#paramModal 在 DOM 里排在审批浮层之后）先收起
  const pm = $('#paramModal');
  if (pm && !pm.classList.contains('hidden')) pm.classList.add('hidden');
  const name = evt.workflowDisplayName || evt.workflowName || 'workflow';
  const rawNodeId = evt.nodeId || '?';
  const node = (evt.nodeDisplayName && evt.nodeDisplayName !== rawNodeId)
      ? evt.nodeDisplayName : rawNodeId;
  const isApprovalNode = evt.pauseReason === 'APPROVAL_REQUIRED';
  const hint = evt.approvalMessage ? '（' + evt.approvalMessage + '）' : '';
  $('#wfApprovalDesc').textContent =
    '工作流「' + name + '」在审批节点「' + node + '」等待批准' + hint + '。\n' +
    (isApprovalNode
      ? '同意后从该节点继续执行，最终结果回到当前会话；拒绝则停在前一节点，可稍后再次同意。\n'
      : '同意后从暂停点继续执行（已完成节点不重跑）；结果可在「🧩 工作流」面板查看。\n') +
    '请明确选择「同意 / 拒绝 / 稍后」；点击空白处不会关闭。\n' +
    'threadId: ' + (evt.threadId || '');
  renderWorkflowApprovalContext(evt);
  $('#wfApprovalModal').classList.remove('hidden');
  const primary = $('#wfApproveBtn');
  if (primary) primary.focus();
}

/** 审批内容由审批模块生成（approvalContext）；缺失/空时隐藏并清空，防上次残留。 */
function renderWorkflowApprovalContext(evt) {
  const box = $('#wfApprovalContextBox');
  if (!box) return;
  const raw = evt ? evt.approvalContext : null;
  let text = '';
  if (Array.isArray(raw)) text = raw.filter(x => x != null).join('\n\n');
  else if (typeof raw === 'string') text = raw;
  const pre = box.querySelector('pre');
  if (!text || !text.trim()) {
    box.classList.add('hidden');
    box.open = false;
    if (pre) pre.textContent = '';
    return;
  }
  if (pre) pre.textContent = text;       // textContent：审批内容按纯文本显示，防 XSS
  box.classList.remove('hidden');
  box.open = true;
}

function dismissWorkflowApproval() {
  $('#wfApprovalModal').classList.add('hidden');
  currentWorkflowApproval = null;
}

/** manual approve 完成且后端已写回会话：当前视图立即追加，其他会话打 dirty 待切回刷新。 */
function applyWorkflowResultToSession(d) {
  if (!d || d.sessionPersisted !== true || !d.sessionContent) return false;
  const target = d.rootSessionId || d.sessionId;
  if (!target) return false;
  const v = viewOf(target);
  const isCurrent = target === state.sessionId;
  if (isCurrent && !v.busy && !v.attach) {
    appendMsg('ai', d.sessionContent, v.box, true, true);
    v.unread = 0;
  } else {
    v.dirty = true;                       // 切回时按服务端历史重建（结果已落盘）
    if (!isCurrent) v.unread = (v.unread || 0) + 1;
  }
  refreshSessionList();
  return true;
}

/** 审批批准结果统一处理；返回 true=已处理（无需再弹结果框）。 */
function handleWorkflowApproveResult(d, title) {
  if (!d) return false;
  if (d.waiting) {
    toast('已同意，工作流继续执行，最终结果会出现在当前会话', 'ok');
    return true;
  }
  if (applyWorkflowResultToSession(d)) {
    toast('工作流已完成，结果已写入会话', 'ok');
    return true;
  }
  if (d.pausedNode) {
    toast('工作流在下一个审批节点暂停，请继续批准', 'info');
    return true;
  }
  return false;
}

async function approveWorkflowRun() {
  const a = currentWorkflowApproval;
  if (!a || !a.threadId) return;
  const btns = ['#wfApproveBtn', '#wfApproveRejectBtn', '#wfApproveLaterBtn'];
  btns.forEach(s => { const b = $(s); if (b) b.disabled = true; });
  const isApprovalNode = a.pauseReason === 'APPROVAL_REQUIRED';
  try {
    const params = { sub: isApprovalNode ? 'approve' : 'resume', threadId: a.threadId };
    const mod = a.workflowFamilyName || a.workflowName;
    if (mod) params.module = mod;
    // 先关浮层：approve 可能同步续跑较久（工作流后续节点），聊天保持运行态即可
    dismissWorkflowApproval();
    const r = await apiCommand('workflow', params);
    if (!r || !r.success) {
      toast((r && (r.error || r.message)) || '同意失败', 'err');
      return;
    }
    const d = r.data || {};
    // 工具等待：chat 继续；manual：结果已写回会话 → 聊天里出现，不再弹结果框
    if (handleWorkflowApproveResult(d, '工作流审批结果')) {
      if (!$('#wfModal').classList.contains('hidden')) loadWorkflowRuns();
      return;
    }
    // 兜底（旧服务端/写回失败）：同步返回产出 → 结果框
    const ok = !!d.result;
    const text = '状态: ' + (ok ? '完成' : '部分完成/失败') + '\n'
      + '消息: ' + (d.message || '') + '\n'
      + (d.uncertainNodes && d.uncertainNodes.length
          ? 'UNCERTAIN（已重跑，副作用可能重复）: ' + d.uncertainNodes.join(', ') + '\n' : '')
      + (d.response ? '\n' + d.response : '');
    showViewModal('工作流审批结果', text);
    toast(ok ? '工作流已继续并完成' : '工作流已继续（部分完成/失败）', ok ? 'ok' : 'err');
    if (!$('#wfModal').classList.contains('hidden')) loadWorkflowRuns();
  } catch (e) {
    dismissWorkflowApproval();
    toast('[错误] ' + e.message, 'err');
  } finally {
    btns.forEach(s => { const b = $(s); if (b) b.disabled = false; });
  }
}

async function rejectWorkflowRun() {
  const a = currentWorkflowApproval;
  if (!a || !a.threadId) return;
  const isApprovalNode = a.pauseReason === 'APPROVAL_REQUIRED';
  const ok = await confirmDialog(
    isApprovalNode ? '拒绝审批' : '放弃工作流',
    isApprovalNode
      ? '拒绝本次审批？工作流会停在前一节点的完成态，可稍后在「🧩 工作流」面板再次批准。'
      : '放弃 ' + a.threadId + ' 的运行？已完成的节点产出保留，但不再继续。',
    isApprovalNode ? '拒 绝' : '放 弃');
  if (!ok) return;
  try {
    const params = { sub: isApprovalNode ? 'reject' : 'abort', threadId: a.threadId };
    const mod = a.workflowFamilyName || a.workflowName;
    if (mod) params.module = mod;
    const r = await apiCommand('workflow', params);
    dismissWorkflowApproval();
    toast((r && (r.success ? r.message : (r.error || r.message)))
          || (isApprovalNode ? '已拒绝本次审批' : '放弃失败'),
          r && r.success ? 'ok' : 'err');
    if (!$('#wfModal').classList.contains('hidden')) loadWorkflowRuns();
  } catch (e) {
    dismissWorkflowApproval();
    toast('[错误] ' + e.message, 'err');
  }
}

// ======================== 侧栏：会话列表 ========================
// 数据源固定为服务端 loadSessions()（不能遍历 state.sessions——里面有孤儿条目）。
// 拉取与渲染分离：refreshSessionList() 先拉再渲染（首次/手动刷新）；
// renderSessionList() 用最近一次拉取的数据同步渲染（切会话/忙碌状态变化时调用，不产生请求）。
let lastSessionsData = null;   // 最近一次 loadSessions 拉到的会话数据（null=尚未拉过）
let lastSessionsError = null;  // 最近一次 loadSessions 的失败文案（非空时重渲染保留失败提示，不被顶成"加载中"）

/** 行首状态图标：● 运行中（绿，本地忙或服务端 running 计数）/ ○ 有未读（蓝）/ ○ 空闲（灰）。
 *  空闲也要有圆点：状态位常驻，运行/未读只改颜色，避免整列"什么都没有"看不出状态。 */
function sessionStatusIcon(sid, srvRunning) {
  const v = state.sessions[sid];
  if ((v && v.busy) || srvRunning) return '●';
  return '○';
}

/** 会话行首名字的显示文本：标题 → 首句（截断约 22 字）→ 会话ID（优先级）。
 *  缺省兜底 sessionId：空标题/空首句/旧版负载（无这两个字段）均不会显示空白行。 */
function sessionDisplayName(s) {
  const t = (s.title || '').trim();
  if (t) return t;
  const m = (s.userMessage || '').trim();
  if (m) return m.length > 22 ? m.slice(0, 22) + '…' : m;
  return s.sessionId;
}

/** 顶栏会话标题：标题 → 首句 → 「新会话」；完整标题/首句/ID/Agent 放 tooltip（ID 不再直接展示）。 */
function updateSessionTitleHeader() {
  const el = $('#sessionTitle');
  if (!el) return;
  const sid = state.sessionId;
  const s = (lastSessionsData || []).find(x => x && x.sessionId === sid);
  let name = s ? sessionDisplayName(s) : '';
  if (!name || name === sid) name = '新会话';
  el.textContent = name;
  const tip = [];
  if (s && s.title) tip.push('标题：' + s.title);
  if (s && s.userMessage) tip.push('首句：' + s.userMessage);
  if (sid) tip.push('会话ID：' + sid);
  if (s && s.agentName) tip.push('Agent：' + s.agentName);
  el.title = tip.join('\n');
}

/** 置顶会话：服务端按 userId 存储（跨设备共享），lastSessionsData 上的 pinned 标记为权威。 */
function pinnedSessionSet() {
  const set = new Set();
  (lastSessionsData || []).forEach(s => { if (s && s.pinned) set.add(s.sessionId); });
  return set;
}

/** 旧版浏览器本地置顶（localStorage）→ 服务端一次性并集迁移；失败的下次登录再试。 */
let localPinsMigrated = false;
async function migrateLocalPins(sessions) {
  if (localPinsMigrated) return;
  localPinsMigrated = true;
  const key = 'tlweb.pinned.' + (state.userId || 'default');
  let legacy = [];
  try { legacy = JSON.parse(localStorage.getItem(key) || '[]'); } catch (e) { legacy = []; }
  if (!Array.isArray(legacy) || !legacy.length) return;
  const known = new Set((sessions || []).map(s => s && s.sessionId).filter(Boolean));
  const server = new Set((sessions || []).filter(s => s && s.pinned).map(s => s.sessionId));
  const missing = legacy.filter(sid => typeof sid === 'string' && known.has(sid) && !server.has(sid));
  let changed = false, failed = false;
  for (const sid of missing) {
    try {
      const r = await apiCommand('pinSession', { sessionId: sid, pinned: true });
      if (r.success) {
        const s = (sessions || []).find(x => x && x.sessionId === sid);
        if (s) s.pinned = true;
        changed = true;
      } else failed = true;
    } catch (e) { failed = true; }   // 单个失败不影响其它；本地键保留到下次
  }
  if (!failed) {
    try { localStorage.removeItem(key); } catch (e) { /* 忽略 */ }
  }
  if (changed) renderSessionList();
}

async function toggleSessionPin(sid) {
  const pin = !pinnedSessionSet().has(sid);
  try {
    const r = await apiCommand('pinSession', { sessionId: sid, pinned: pin });
    if (!r.success) throw new Error(r.error || r.message || '置顶失败');
    (lastSessionsData || []).forEach(s => { if (s && s.sessionId === sid) s.pinned = pin; });
    renderSessionList();
    toast(pin ? '已置顶' : '已取消置顶', 'ok');
  } catch (e) {
    toast('置顶失败：' + e.message, 'err');
  }
}

/** 删除成功后同步本地缓存标记（服务端 deleteSession 已清理置顶文件）。 */
function dropLocalPin(sid) {
  (lastSessionsData || []).forEach(s => { if (s && s.sessionId === sid) s.pinned = false; });
}

/** 会话「更多」菜单（单例；点外部/ESC/滚动/窗口缩放关闭）。 */
let sessionMenu = null;

function closeSessionMenu() {
  if (!sessionMenu) return;
  sessionMenu.remove();
  sessionMenu = null;
  document.removeEventListener('click', onSessionMenuDocClick, true);
  document.removeEventListener('keydown', onSessionMenuKey, true);
  window.removeEventListener('resize', closeSessionMenu);
  const sb = $('#sessionsBox');
  if (sb) sb.removeEventListener('scroll', closeSessionMenu);
}
function onSessionMenuKey(e) { if (e.key === 'Escape') closeSessionMenu(); }
function onSessionMenuDocClick(e) {
  if (sessionMenu && !sessionMenu.contains(e.target)) closeSessionMenu();
}

/** 打开某会话的「更多」菜单：接管 / 置顶 / 清除上下文 / 删除 */
function openSessionMenu(btn, sid) {
  closeSessionMenu();
  const pinned = pinnedSessionSet().has(sid);
  const menu = document.createElement('div');
  menu.className = 'sess-menu';
  const item = (label, fn, cls) => {
    const b = document.createElement('button');
    b.type = 'button';
    b.textContent = label;
    if (cls) b.className = cls;
    b.onclick = () => { closeSessionMenu(); fn(sid); };
    menu.appendChild(b);
  };
  item(pinned ? '取消置顶' : '置顶', toggleSessionPin);
  item('接管', continueSession);
  item('清除上下文', clearSession);
  item('删除', deleteSessionBtn, 'del');
  document.body.appendChild(menu);
  sessionMenu = menu;
  // 贴着「更多」按钮展开；下方空间不够就往上翻
  const r = btn.getBoundingClientRect();
  const mw = menu.offsetWidth, mh = menu.offsetHeight;
  let left = Math.min(r.left, window.innerWidth - mw - 8);
  let top = r.bottom + 4;
  if (top + mh > window.innerHeight - 8) top = r.top - mh - 4;
  menu.style.left = Math.max(8, left) + 'px';
  menu.style.top = Math.max(8, top) + 'px';
  // 同步注册：打开菜单的点击已被「更多」按钮 stopPropagation，且 capture 阶段已过，
  // 不会立刻触发这里的 document 监听；延后注册反而会和 ESC 抢时序
  document.addEventListener('click', onSessionMenuDocClick, true);
  document.addEventListener('keydown', onSessionMenuKey, true);
  window.addEventListener('resize', closeSessionMenu);
  const sb = $('#sessionsBox');
  if (sb) sb.addEventListener('scroll', closeSessionMenu);
}

/** 渲染左侧会话栏（顺序即服务端次序：最近活动优先；置顶会话排最前）。
 *  同步函数、只读缓存——switchSessionView/setBusy 等高频路径可安全调用。 */
function renderSessionList() {
  const box = $('#sessionsBox');
  if (!box) return;
  updateSessionTitleHeader();   // 列表刷新/标题事件/切会话后同步顶栏名称
  const keep = box.scrollTop;   // 整块重建前存滚动位置，重建后恢复（否则重绘后跳回顶部）
  if (lastSessionsData === null) {
    // 拉取失败时保留失败文案，不被后续重渲染（switchSessionView/setBusy 等）顶成"加载中"
    box.innerHTML = lastSessionsError
      ? '<div class="fail-msg">' + esc(lastSessionsError) + '</div>'
      : '<div class="empty">加载中...</div>';
    return;
  }
  box.innerHTML = '';
  if (!lastSessionsData.length) { box.innerHTML = '<div class="empty">（暂无历史会话）</div>'; return; }
  const pinned = pinnedSessionSet();
  const pinnedRows = [], otherRows = [];
  lastSessionsData.forEach(s => (pinned.has(s.sessionId) ? pinnedRows : otherRows).push(s));
  pinnedRows.concat(otherRows).forEach(s => {
    const sid = s.sessionId;
    const icon = sessionStatusIcon(sid, !!s.running);
    const row = document.createElement('div');
    row.className = 'sess-row' + (sid === state.sessionId ? ' cur' : '')
        + (pinned.has(sid) ? ' pinned' : '');
    row.dataset.sid = sid;
    // 第一行：状态图标 + 会话名（标题 → 首句 → 会话ID；窄栏省略号截断，tooltip 看全称）
    const l1 = document.createElement('div');
    l1.className = 'sess-line';
    const ic = document.createElement('span');
    ic.className = 'sess-icon';
    ic.textContent = icon;
    if (icon === '●') {
      ic.classList.add('run');
      ic.title = '运行中';
    } else {
      const unread = state.sessions[sid] && state.sessions[sid].unread > 0;
      ic.classList.add(unread ? 'unread' : 'idle');
      ic.title = unread ? '有未读' : '空闲';
    }
    const name = document.createElement('span');
    name.className = 'sess-sid';
    name.textContent = sessionDisplayName(s);
    // tooltip 三段全量：完整标题 / 完整首句 / 完整会话ID（缺哪项略哪项）
    name.title = [s.title, s.userMessage, sid].filter(x => x).join('\n');
    l1.appendChild(ic);
    if (pinned.has(sid)) {
      const pin = document.createElement('span');
      pin.className = 'sess-pin';
      pin.textContent = '📌';
      pin.title = '已置顶（更多 → 取消置顶）';
      l1.appendChild(pin);
    }
    l1.appendChild(name);
    row.appendChild(l1);
    // 第二行：最后活动 · 轮次 · 状态（主 Agent 名是恒定噪音，不再常显；悬停 tooltip 保留）
    const bits = [];
    if (s.savedAt) bits.push(fmtTs(s.savedAt));
    bits.push((s.count == null ? 0 : s.count) + '条');
    if (s.state) bits.push(s.state);
    const meta = document.createElement('div');
    meta.className = 'sess-meta';
    meta.textContent = bits.join(' · ');
    meta.title = (s.agentName ? 'Agent：' + s.agentName + '\n' : '') + meta.textContent;
    row.appendChild(meta);
    // 第三行：常用操作只留「切换 / 改名」，其余收进「更多」菜单
    const ops = document.createElement('div');
    ops.className = 'sess-ops';
    const mkBtn = (label, cls, fn, tip) => {
      const b = document.createElement('button');
      b.textContent = label;
      if (cls) b.className = cls;
      if (tip) b.title = tip;   // 悬浮说明：两个"进入会话"按钮语义差异靠它讲清楚
      b.onclick = () => fn(sid);
      ops.appendChild(b);
    };
    mkBtn('切换', null, switchSession, '进入该会话查看历史（和平进入，不踢其他设备；首次进入自动载入历史）');
    mkBtn('改名', null, renameSessionFlow, '重命名这个会话');
    const more = document.createElement('button');
    more.className = 'more';
    more.textContent = '更多 ▾';
    more.title = '更多操作（接管 / 置顶 / 清除上下文 / 删除）';
    more.onclick = (e) => { e.stopPropagation(); openSessionMenu(more, sid); };
    ops.appendChild(more);
    row.appendChild(ops);
    box.appendChild(row);
  });
  box.scrollTop = keep;
}

/** 拉取 + 渲染会话列表（首次/手动刷新/登录自动接续用）。返回原始会话数据 */
async function loadSessions() {
  const box = $('#sessionsBox');
  if (box) box.innerHTML = '<div class="empty">加载中...</div>';
  try {
    const r = await apiCommand('sessions', { userId: state.userId });
    lastSessionsError = null;
    lastSessionsData = (r.data || []).filter(s => s && s.sessionId);
    renderSessionList();
    migrateLocalPins(lastSessionsData);   // 旧本地置顶后台迁移到服务端（不阻塞首屏）
    return lastSessionsData;
  } catch (e) {
    lastSessionsError = e.message;   // 记住失败：后续 renderSessionList 重渲染时保住失败提示
    if (box) box.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>';
    return [];
  }
}
/** 手动刷新（先拉再渲染） */
function refreshSessionList() { return loadSessions(); }

let renderListTimer = null;
/** 节流合并的列表重渲染：300ms 内多次调用只渲染一次（setBusy 等高频路径用） */
function scheduleRenderSessionList() {
  if (renderListTimer) return;
  renderListTimer = setTimeout(() => { renderListTimer = null; renderSessionList(); }, 300);
}
/**
 * 渲染会话历史到该会话盒子。opts.skipOpen>0 时跳过尾部 N 条（正在跑的本轮半成品，
 * 内容由 attach replay 重建；提问气泡由 attach 首帧 userMessage 渲染）。
 */
function renderHistoryInto(sid, history, opts) {
  opts = opts || {};
  clearSessionBox(sid);           // 重建该会话视图：避免与上次浏览时渲染的旧内容重复
  viewOf(sid).dirty = false;      // 已按服务端历史重建：脏标记清除
  appendSysMsg('已恢复会话 ' + sid + ' (' + (opts.count || 0) + ' 条历史)');
  let list = history || [];
  const skip = opts.skipOpen || 0;
  if (skip > 0) list = list.slice(0, Math.max(0, list.length - skip));
  // 历史回放：结构化文件报告由后端随终答 metadata 下发（files/deletedFiles），
  // 下载框落在该轮最后一条 assistant 下面；前端不再从工具文本猜文件/删除
  let replayFiles = [];
  let replayDeleted = new Set();
  let lastAiEl = null;
  const flushReplayFiles = () => {
    const files = replayFiles;
    const skipKeys = new Set(files.map(normPathKey));
    replayDeleted.forEach(k => skipKeys.add(k));
    replayFiles = [];
    replayDeleted = new Set();
    // 与实时一致：行内下载链接只加在每轮终答上；中间过程气泡不链，
    // 且已进下载框的文件/已删除文件不再链行内链接（避免重复入口/失效死链）
    if (lastAiEl) linkifyDownloads(lastAiEl, skipKeys);
    if (files.length && lastAiEl) renderDownloadBox(lastAiEl, files);
  };
  list.forEach(h => {
    const hasAtts = !!(h && h.attachments && h.attachments.length);
    if (!h || h.role === 'system') return;
    // 工具轮中间说明 → 过程旁白（不参与终答/下载框路径归集）
    if (h.role === 'assistant' && h.toolRound) {
      const t = h.narration || h.content;
      if (t) appendNarration(t, state.currentBox);
      return;
    }
    if (!h.content && !hasAtts) return;
    if (h.role === 'tool') {   // 工具结果消息（截图不渲染）；文件名/内容仅展示
      renderToolResult(h.name || 'tool', h.content, null, h.displayName);   // 回放优先人读名，缺省回落 name
      return;
    }
    const isToolImage = h.role === 'user'
        && String(h.content || '').startsWith('[工具结果：图片]');
    if (h.role === 'user' && !isToolImage) {   // 真正的用户消息 = 新一轮边界
      flushReplayFiles();
      lastAiEl = null;
    }
    // 回放先不链下载：每轮结束只链终答（和实时一致，避免中间过程气泡与下载框重复）；
    // 助手终答按 Markdown 渲染，用户消息保持纯文本
    const el = appendMsg(h.role === 'user' ? 'user' : 'ai', h.content, null, false,
        h.role !== 'user');
    if (h.role === 'user') appendAttachmentThumbs(el, h.attachments);   // 历史回放：附件缩略图
    else {
      // 后端在终答 metadata 上带结构化 files/deletedFiles（旧会话由服务端加载时补齐）
      replayFiles = Array.isArray(h.files) ? h.files.slice() : [];
      replayDeleted = new Set(Array.isArray(h.deletedFiles) ? h.deletedFiles.map(normPathKey) : []);
      lastAiEl = el;
    }
  });
  flushReplayFiles();
}

/** 接管/恢复历史会话：恢复 sessionId + 加载历史到聊天窗。silent=true 时（登录自动接续/切换自动补载）不弹 toast、不强制接管。返回 {ok, error} */
async function continueSession(sid, silent) {
  try {
    const r = await apiCommand('continue', {
      userId: state.userId, sessionId: sid, loginId: state.loginId || ''
    });
    if (r.success && r.data) {
      const target = r.data.sessionId || sid;
      if (r.data.canSend !== undefined) viewOf(target).canSend = r.data.canSend !== false;
      switchSessionView(target);         // 切到目标会话视图（恢复输入/忙碌态/自动运行开关态由它统一处理）
      if (viewOf(target).busy) {
        // 该会话正在流式：清屏重放会让进行中的回复变成孤儿节点（用户永远看不到），保留现场
        if (!silent) toast('该会话正在运行中，保留现场（完成后可刷新恢复完整历史）', 'err');
        restoreTaskCards(target);          // 现场保留但 box 可能是新页面的空盒：卡片仍需恢复
        return { ok: true, error: null, busy: true };
      }
      const running = !!r.data.running;
      const attachMode = r.data.attachMode || '';
      const skipOpen = (running && attachMode === 'replay') ? (r.data.openRoundCount || 0) : 0;
      renderHistoryInto(target, r.data.history || [], { count: r.data.count || 0, skipOpen });
      restoreTaskCards(target);          // 历史渲染完再补该会话的后台任务卡片（清屏时被一并清掉）
      if (running) {
        const res = await attachStream(target);
        if (res && res.failed) {
          // 接入失败（本轮刚结束/网络异常）：回退完整历史，不静默丢内容
          renderHistoryInto(target, r.data.history || [], { count: r.data.count || 0, skipOpen: 0 });
          restoreTaskCards(target);
          if (!silent) toast('实时流接入失败（' + (res.error || '未知原因') + '），已显示完整历史', 'err');
        }
      }
      // 会话占用声明（登录级互斥）：
      // silent（登录自动接续）→ 静默登记，被占用仅提示不接管；
      // 非 silent（面板"接管"按钮=明确接管意图）→ 直接 force 接管（踢对方下线），不弹窗
      await claimSession(target, !silent, silent);
    }
    if (!silent) toast(r.message || (r.error || ''), r.success ? 'ok' : 'err');
    return { ok: !!r.success, error: r.success ? null : (r.error || r.message || '未知错误') };
  } catch (e) {
    if (!silent) toast(e.message, 'err');
    return { ok: false, error: e.message };
  }
}

/**
 * 只读接入运行中会话的流：POST /api/streamAttach 拿 SSE。
 * 首帧 attach 声明 replay/live；replay 时渲染提问气泡，之后复用流式帧。
 * 返回 {failed:false} / {failed:true, error}（调用方回退完整历史）。
 */
async function attachStream(sid) {
  const v = viewOf(sid);
  if (v.attach) return { failed: false };      // 已在接入
  if (sid !== state.sessionId) switchSessionView(sid);
  const ctrl = new AbortController();
  v.attach = ctrl;
  let holder = null;
  let idle = null;
  const st = { reasoningBuf: '', t0: Date.now() };
  try {
    const resp = await fetch('/api/streamAttach', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...(state.csrfToken ? { 'X-CSRF-Token': state.csrfToken } : {})
      },
      body: JSON.stringify({ sessionId: sid }),
      signal: ctrl.signal
    });
    if (resp.status === 401) { showLogin(); return { failed: true, error: '未登录' }; }
    const ct = resp.headers.get('content-type') || '';
    if (!ct.includes('text/event-stream')) {   // 无 hub / 超上限等 JSON 错误
      let err = 'HTTP ' + resp.status, code = '';
      try { const j = await resp.json(); err = j.error || err; code = j.errorCode || ''; } catch (e) { /* ignore */ }
      return { failed: true, error: code || err };
    }
    setBusy(true, sid);
    const reader = resp.body.getReader();
    const dec = new TextDecoder('utf-8');
    let buf = '';
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      buf += dec.decode(value, { stream: true });
      let idx;
      while ((idx = buf.indexOf('\n\n')) >= 0) {
        const frame = buf.slice(0, idx);
        buf = buf.slice(idx + 2);
        for (const line of frame.split('\n')) {
          if (!line.startsWith('data: ')) continue;
          let evt;
          try { evt = JSON.parse(line.slice(6)); } catch (e) { continue; }
          if (evt.hb) continue;
          if (evt.attachError) return { failed: true, error: evt.attachError };
          if (evt.attach) {
            if (evt.mode === 'replay' && evt.userMessage !== undefined) {
              const ue = appendMsg('user', evt.userMessage, null, false);
              // 请求侧附件只有 path/name（历史附件是 TLAttachmentRef 带 url）：补出图片地址
              const atts = (evt.attachments || []).map(a => (!a || a.url || !a.path) ? a
                  : Object.assign({}, a, { url: '/api/image?path=' + encodeURIComponent(a.path) }));
              appendAttachmentThumbs(ue, atts);
            }
            holder = startAssistantMsg();
            holder.sid = sid;
            idle = makeIdle(holder);
            idle.arm();
            continue;
          }
          if (!holder) {   // 防御：首帧缺失时首个内容帧兜底建气泡
            holder = startAssistantMsg();
            holder.sid = sid;
            idle = makeIdle(holder);
            idle.arm();
          }
          idle.clear();
          if (applyStreamEvt(holder, evt, st)) return { failed: false };
          idle.arm();
        }
      }
    }
    // 流意外结束（服务端崩溃/网络断开）
    if (idle) idle.clear();
    if (holder) finishAssistantMsg(holder, { ms: Date.now() - st.t0 });
    return { failed: false };
  } catch (e) {
    if (e.name === 'AbortError') return { failed: false, aborted: true };
    if (holder) holder.el.remove();
    return { failed: true, error: e.message };
  } finally {
    if (idle) idle.clear();
    v.attach = null;
    setBusy(false, sid);
  }
}

/** 新一轮流开始（按用户广播）：当前会话自动只读接入；其他会话打脏标记，切回时刷新+接入 */
function onStreamStarted(evt) {
  const sid = evt && evt.sessionId ? evt.sessionId : '';
  if (!sid) return;
  const v = viewOf(sid);
  if (sid !== state.sessionId) { v.dirty = true; return; }   // 不在当前会话：切回时 continue 刷新并接入
  if (!state.userId) return;
  if (v.busy || v.attach) return;                // 发起方自身流式中 / 已在接入
  attachStream(sid);
}
/**
 * 声明会话占用：
 * - force=true（面板"接管"=明确接管意图）→ 直接接管（踢对方下线）
 * - force=false（登录自动接续 silent）→ 被占用时仅提示，不接管、不切新会话
 */
async function claimSession(sid, force, silent) {
  // 登录标识缺失时补生成并持久化：localStorage 被清/旧页面恢复路径（initSession 只读不生成）
  // 会带着空 loginId 走到这里，此前直接 return——接管与占用提示全程静默失效（表现为"接管没反应"）
  if (!state.loginId) {
    state.loginId = 'login_' + state.userId + '_' + Date.now() + '_' + Math.random().toString(36).slice(2, 8);
    localStorage.setItem('tlweb_loginid', state.loginId);
  }
  const r = await apiCommand('claimSession', { sessionId: sid, loginId: state.loginId, force: force || false });
  if (!r.success || !r.data) {
    // 响应异常不再静默：静默会让被踢的会话永久锁死（用户看不到任何反馈，也无法解锁）
    toast('接管失败：' + (r.error || r.message || '响应异常'), 'err');
    return;
  }
  if (r.data.occupied) {
    appendSysMsg('⚠ 该会话正被另一登录使用（历史可查看，发消息将被拒绝；点该会话『接管』可直接夺回）');
    return;
  }
  // 接管成功（force 且本机成为 owner）→ 清除 kicked、恢复发送权与输入
  const v = viewOf(sid);
  v.canSend = true;
  if (v.kicked) {
    v.kicked = false;
    if (sid === state.sessionId) { $('#chatInput').disabled = false; }
  }
  if (sid === state.sessionId) applySendState(v);
  if (r.data.kicked) {
    appendSysMsg('💡 已接管会话，对方已下线');
  }
}
async function switchSession(sid) {
  try {
    const v = viewOf(sid);
    // 空白盒（从未载入）或脏标记（期间有新一轮开始）：走"继续"链路刷新历史并接入实时流——
    // 此前「切换」只换视图不载历史，切过去是空白页；多浏览器下别的登录跑了新轮次也看不到
    if ((v.box.childNodes.length === 0 || v.dirty) && !v.busy) {
      const res = await continueSession(sid, true);   // silent：不弹成功提示；被占用只提示、不强夺
      if (!res.ok) toast(res.error || '载入会话历史失败', 'err');
      restoreTaskCards(sid);
      return;
    }
    const r = await apiCommand('session', { sessionId: sid });
    if (!r.success) { toast(r.error || r.message, 'err'); return; }
    switchSessionView(sid);   // 切视图（localStorage/#sessionId/占用上报/自动运行开关态统一在 switchSessionView 里做）
    restoreTaskCards(sid);    // 「进会话」的另一条路径（不重放历史）：补该会话的后台任务卡片
    toast(r.message || sid, 'ok');
  } catch (e) { toast(e.message, 'err'); }
}
async function clearSession(sid) {
  try {
    const r = await apiCommand('clear', { sessionId: sid });
    toast(r.message || r.error, r.success ? 'ok' : 'err');
  } catch (e) { toast(e.message, 'err'); }
}
/** 手动改名（覆盖模式，不受 onlyIfEmpty 限制）：prompt 回填当前标题，成功后就地更新缓存并重渲染 */
async function renameSessionFlow(sid) {
  const row = (lastSessionsData || []).find(x => x.sessionId === sid);
  const cur = row && row.title ? row.title : '';
  const t = window.prompt('新的会话名称（留空取消）', cur);
  if (t === null) return;
  const v = t.trim();
  if (!v) return;
  try {
    const r = await apiCommand('renameSession', { sessionId: sid, title: v });
    if (r && r.success) {
      if (row) row.title = v;
      renderSessionList();
      toast('已改名: ' + v, 'ok');
    } else {
      toast('[错误] ' + ((r && (r.error || r.message)) || '改名失败'), 'err');
    }
  } catch (e) { toast('[错误] ' + e.message, 'err'); }
}
/** 删除会话：确认后删除该会话全部记录（DB/文件，不可恢复） */
async function deleteSessionBtn(sid) {
  if (!confirm('确认删除会话 ' + sid + ' ？\n将删除该会话的全部历史记录，不可恢复。')) return;
  try {
    const r = await apiCommand('deleteSession', { sessionId: sid });
    toast(r.message || r.error, r.success ? 'ok' : 'err');
    if (r.success && state.sessionId === sid) {
      // 当前会话被删：开新会话（switchSessionView 顺带把被删会话的 box 从 #msgList 摘掉）
      newSession();
    }
    if (r.success) { dropLocalPin(sid); loadSessions(); }
  } catch (e) { toast(e.message, 'err'); }
}
async function resumeCheckpoint() {
  try {
    const r = await apiCommand('resume', { userId: state.userId });
    if (!r.success) {
      // 没断点：多半是"提示期间该轮已经跑完"（审批后继续执行完成、断点已被正常收口）——
      // 不当成失败：刷新当前会话，让用户看到已保存的结果（2026-10-17 实测场景）
      toast(r.error || r.message || '没有可恢复的断点', 'info');
      if (state.sessionId) { try { await continueSession(state.sessionId, true); } catch (e) { /* 忽略刷新失败 */ } }
      return;
    }
    const d = r.data || {};
    // 切到断点会话（恢复以断点时的用户消息重新发起，走流式管道）
    switchSessionView(d.sessionId || state.sessionId);
    restoreTaskCards(d.sessionId || state.sessionId);   // 与 continueSession/switchSession 一致：补该会话的后台任务卡片
    appendMsg('user', d.userMessage || '（断点消息）');
    toast('找到断点会话 ' + d.sessionId + '，正在恢复执行...', 'info');
    // 流式恢复：streamChat 内部管理 busy/光标/SSE 渲染
    await streamChat(d.userMessage || '', { sessionId: d.sessionId, resume: true });
  } catch (e) { toast(e.message, 'err'); }
}

// 同会话还有未处置的审批时，自动续跑先挂起（见 maybeAutoResume/flushPendingAutoResume）
const pendingAutoResume = new Set();

/** 该会话是否还有未处置的审批（当前弹框或排队中；嵌套业务会话审批按 rootSessionId 归属人类会话） */
function hasPendingApprovalFor(sid) {
  const match = a => a && (a.sessionId === sid || a.rootSessionId === sid);
  return match(currentApproval) || approvalQueue.some(match);
}

/** 队列前进后统一放行延迟续跑：同会话已无任何待批弹框/排队项的，才真正 resume。
 *  resume 本身不会再产生审批，不会递归回这里（只做简单检查） */
function flushPendingAutoResume() {
  if (!pendingAutoResume.size) return;
  for (const sid of [...pendingAutoResume]) {
    if (hasPendingApprovalFor(sid)) continue;
    pendingAutoResume.delete(sid);
    autoResumeSession(sid);
  }
}

/** 断点态审批（deferred）决策后自动续跑：approve/reject/关框三处共用；非 deferred 不动 */
function maybeAutoResume(r, evt) {
  if (!r || !r.deferred) return;              // 缺席=非 deferred，勿测 ===false
  // 嵌套业务会话审批（approval 的 sessionId=biz:<sid>）：按 rootSessionId 回到人类会话续跑
  const sid = r.rootSessionId || (evt && evt.rootSessionId) || r.sessionId || (evt && evt.sessionId);
  if (!sid) return;
  // 同批多个审批：本单决策后同会话还有待批，此刻 resume 会被服务端"待批操作"守卫拦下
  // （整批工具仍在等其余决策）→ 先记账，等该会话最后一单处理完再续跑，避免会话卡 thinking
  if (hasPendingApprovalFor(sid)) { pendingAutoResume.add(sid); return; }
  pendingAutoResume.delete(sid);              // 已直跑：清掉可能的挂起记录，防 flush 二次续跑
  autoResumeSession(sid);
}

/** 断点态审批决策后自动续跑：查该会话断点 → 按「继续会话」同链路清屏渲染历史 → 流式 resume */
async function autoResumeSession(sid) {
  try {
    const r = await apiCommand('resume', { sessionId: sid });
    if (!r.success) {
      // 审批已处理但已无断点：通常是被另一处/上一轮先收口（该轮已完成）——
      // 如实提示并刷新会话，让用户看到已保存的结果，而不是停在旧画面
      toast(r.error || '未找到断点', 'err');
      try { await continueSession(sid, true); } catch (e) { /* 忽略刷新失败 */ }
      return;
    }
    const d = r.data || {};
    const target = d.sessionId || sid;
    // 先渲染目标会话历史再续跑（清屏重放 + 占用声明，与「继续会话」同一链路）：
    // 旧的 switchSessionView + appendMsg 有两个洞——已渲染过的盒会重复补用户气泡；
    // 空白盒只见续跑轮、更早历史不可见（要刷新才出来）
    const res = await continueSession(target, true);   // silent：不弹提示；被占用只提示、不强夺
    if (!res.ok) {
      // 历史加载失败（极端：会话记录异常）：退回仅切视图 + 手动补断点消息，保底续跑可见
      switchSessionView(target);
      appendMsg('user', d.userMessage || '（断点消息）');
      restoreTaskCards(target);
    }
    // 自动续跑即是对该会话断点的处置：关掉残留的断点弹框，避免 ▶/🗑 对进行中的续跑二次操作
    if (state.pendingAbandonSessionId === target) {
      $('#checkpointModal').classList.add('hidden');
      state.pendingAbandonSessionId = null;
      state.pendingAbandonIsApproval = false;
    }
    toast('正在继续执行…', 'info');
    await streamChat(d.userMessage || '', { sessionId: target, resume: true });
  } catch (e) { toast('续跑失败: ' + e.message, 'err'); }
}

/** 登录后检测断点会话：有则弹窗提示（仿命令行启动时的 ⚠ 提示），点"恢复执行"走流式恢复 */
async function promptCheckpoint() {
  try {
    const r = await apiCommand('resume', { userId: state.userId });
    if (!r.success || !r.data || !r.data.sessionId) {
      // 无断点/响应异常：按钮与目标会话一并复位（防残留上一次的「放弃/丢弃」误触旧会话）
      $('#cpAbandonBtn').classList.add('hidden');
      state.pendingAbandonSessionId = null;
      state.pendingAbandonIsApproval = false;
      return;
    }
    const d = r.data;
    // pending_approval 断点：显示「放弃该操作」（撤销待批审批 + 丢弃断点）；
    // 普通 checkpoint（意外中断）：显示「丢弃断点」（永久清除，下次登录不再提示）。
    const isPending = (d.state === 'pending_approval');
    const canDiscard = isPending || d.state === 'checkpoint';
    $('#cpAbandonBtn').classList.toggle('hidden', !canDiscard);
    if (canDiscard) {
      $('#cpAbandonBtn').textContent = isPending ? '🗑 放弃该操作' : '🗑 丢弃断点';
      $('#cpAbandonBtn').title = isPending
        ? '撤销待批审批并丢弃断点'
        : '永久丢弃该断点，下次登录不再提示';
    }
    state.pendingAbandonSessionId = canDiscard ? (d.sessionId || null) : null;
    state.pendingAbandonIsApproval = isPending;
    const timeStr = d.savedAt ? fmtTs(d.savedAt) : '未知';
    // 只预览消息开头：断点若落在"后台任务回执"这类长消息上，全文会把弹框撑满整屏（2026-10-06 卡死事故）
    const um = String(d.userMessage || '');
    const umPreview = um.length > 160 ? um.slice(0, 160) + '…（完整内容见会话）' : um;
    // 工作流联动：本轮若有"作为工具调用"的未完成工作流，恢复会先续跑它（已完成节点不重跑）
    let wfLine = '';
    if (Array.isArray(d.workflowRuns) && d.workflowRuns.length) {
      const names = d.workflowRuns.map(w => {
        const st = String(w.status || '');
        return String(w.name || 'workflow') + (st === 'RUNNING' ? '（仍在运行/恢复中）' : '（' + st + '）');
      }).join('、');
      wfLine = '\n工作流:   ' + names + '\n' +
                '恢复将先续跑被中断的工作流（已完成节点不重跑），把产出补回本轮后继续对话。';
    }
    $('#cpDesc').textContent =
      'Agent:    ' + (d.agentName || '未知') + '\n' +
      '会话ID:   ' + d.sessionId + '\n' +
      '用户消息: ' + umPreview + '\n' +
      '中断时间: ' + timeStr + ' (第 ' + (d.iteration || '?') + ' 轮)' + wfLine + '\n\n' +
      '恢复将以断点时的用户消息继续执行（流式输出）；忽略则开始新对话' +
      (canDiscard && !isPending ? '；可点「丢弃断点」永久清除。' : '。');
    $('#checkpointModal').classList.remove('hidden');
  } catch (e) { /* 静默：检测失败不打扰登录流程 */ }
}

// ======================== 面板：Agent/Skill ========================
async function loadAgents() {
  const box = $('#agentsBox');
  box.innerHTML = '<div class="empty">加载中...</div>';
  try {
    const r = await apiCommand('agents', {});
    const rows = (r.data || []).map(m => {
      const key = m.key != null ? m.key : (m.name || '?');
      const displayName = String(m.displayName || key).trim() || key;
      const cls = m.className ? m.className.split('.').pop() : '?';
      return {
        name: { text: displayName, sub: displayName === key ? '' : key },
        summary: String(m.summary || '').trim(),
        cls, key, type: 'agent'
      };
    });
    renderTable(box, [['name', '名称 / 家族名'], ['summary', '说明'], ['cls', '类']], rows);
    attachModuleCellTitles(box, rows);
    attachToolOps(box, rows);
  } catch (e) { box.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>'; }
}
async function loadSkills() {
  const box = $('#agentsBox');
  box.innerHTML = '<div class="empty">加载中...</div>';
  try {
    const r = await apiCommand('skills', {});
    const rows = (r.data || []).map(m => {
      const key = m.key != null ? m.key : (m.name || '?');
      const displayName = String(m.displayName || key).trim() || key;
      const cls = m.className ? m.className.split('.').pop() : '?';
      // 目录脚本 skill 的实例类固定为 TLScriptExecutionSkill → 操作 type=skill；其余 Java 类 skill → baseSkill
      const type = cls === 'TLScriptExecutionSkill' ? 'skill' : 'baseSkill';
      return {
        name: { text: displayName, sub: displayName === key ? '' : key },
        summary: String(m.summary || '').trim(),
        cls, key, type
      };
    });
    renderTable(box, [['name', '名称 / 家族名'], ['summary', '说明'], ['cls', '类']], rows);
    attachModuleCellTitles(box, rows);
    attachToolOps(box, rows);
  } catch (e) { box.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>'; }
}

/** 名称/说明列悬浮显示全文（DOM 属性赋值，避免拼接未转义 HTML）。 */
function attachModuleCellTitles(box, rows) {
  const trs = [...box.querySelectorAll('table.tbl tr')];
  trs.slice(1).forEach((tr, i) => {
    const r = rows[i] || {};
    const tds = tr.children;
    if (tds[0]) {
      const n = r.name || {};
      tds[0].title = n.sub ? (n.text + '  ' + n.sub) : (n.text || '');
    }
    if (tds[1] && r.summary) tds[1].title = r.summary;
  });
}

// ======================== 面板：我的工具（用户个性化） ========================
async function initPersonalizationUi() {
  try {
    const r = await apiCommand('personalizationPolicy', {});
    const enabled = !!(r && r.success && r.data && r.data.enabled);
    state.userPersonalization = enabled;
    if (enabled) ensurePersonalTab(); else removePersonalTab();
  } catch (e) {
    state.userPersonalization = false;
    removePersonalTab();
  }
}
function ensurePersonalTab() {
  if ($('#tab-personal')) return;
  const tabBar = $('#tabBar');
  const pane = $('#panelPane');
  if (!tabBar || !pane) return;
  const btn = document.createElement('button');
  btn.dataset.tab = 'tab-personal';
  btn.dataset.group = 'settings';
  btn.textContent = '我的工具';
  const cfgBtn = tabBar.querySelector('button[data-tab="tab-config"]');
  if (cfgBtn && cfgBtn.nextSibling) tabBar.insertBefore(btn, cfgBtn.nextSibling);
  else tabBar.appendChild(btn);
  const sec = document.createElement('section');
  sec.id = 'tab-personal';
  sec.className = 'tab-panel';
  const box = document.createElement('div');
  box.id = 'personalToolsBox';
  box.className = 'box';
  sec.appendChild(box);
  pane.appendChild(sec);
  if (panelGroup !== 'settings') btn.classList.add('hidden');
}
function removePersonalTab() {
  const b = $('#tabBar button[data-tab="tab-personal"]');
  if (b) b.remove();
  const s = $('#tab-personal');
  if (s) s.remove();
}
function ptEl(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined) e.textContent = text;
  return e;
}
function ptInput(placeholder, value) {
  const i = document.createElement('input');
  i.placeholder = placeholder || '';
  if (value) i.value = value;
  return i;
}
/** 个人工具面板表格：与 Agent/Skill 列表同款 .tbl（单元格支持 Node / 纯文本 / {text,sub}） */
function ptTable(cls, headers) {
  const table = document.createElement('table');
  table.className = 'tbl ' + (cls || '');
  const tr = document.createElement('tr');
  headers.forEach(h => {
    const th = document.createElement('th');
    th.textContent = h;
    tr.appendChild(th);
  });
  table.appendChild(tr);
  return table;
}
function ptRow(table, cells) {
  const tr = document.createElement('tr');
  cells.forEach(v => {
    const td = document.createElement('td');
    if (v instanceof Node) {
      td.appendChild(v);
    } else if (v && typeof v === 'object' && !Array.isArray(v)) {
      td.appendChild(document.createTextNode(v.text == null ? '' : String(v.text)));
      if (v.sub) {
        const sub = document.createElement('div');
        sub.className = 'cell-sub';
        sub.textContent = String(v.sub);
        td.appendChild(sub);
      }
    } else {
      td.textContent = v == null ? '' : String(v);
    }
    tr.appendChild(td);
  });
  table.appendChild(tr);
  return tr;
}
function ptParseEnv(text) {
  const out = {};
  String(text || '').split(/\r?\n/).forEach(line => {
    const i = line.indexOf('=');
    if (i > 0) out[line.slice(0, i).trim()] = line.slice(i + 1);
  });
  return out;
}
function ptReadFileBase64(file) {
  return new Promise((resolve, reject) => {
    const rd = new FileReader();
    rd.onload = () => {
      const s = String(rd.result || '');
      const i = s.indexOf(',');
      resolve(i >= 0 ? s.slice(i + 1) : s);
    };
    rd.onerror = () => reject(new Error('读取文件失败'));
    rd.readAsDataURL(file);
  });
}
async function loadPersonalTools() {
  const box = $('#personalToolsBox');
  if (!box) return;
  box.innerHTML = '<div class="empty">加载中...</div>';
  try {
    const r = await apiCommand('personalTools', {});
    if (!r.success) {
      box.innerHTML = '<div class="fail-msg">✗ ' + esc(r.error || r.message || '加载失败') + '</div>';
      return;
    }
    const d = r.data || {};
    box.innerHTML = '';
    if (!d.enabled) {
      box.appendChild(ptEl('div', 'empty', '用户个性化未启用（管理员可在管理页开启）'));
      return;
    }
    renderPersonalTools(box, d);
  } catch (e) {
    box.innerHTML = '<div class="fail-msg">✗ ' + esc(e.message) + '</div>';
  }
}
function renderPersonalTools(box, d) {
  // 公共工具开关：与 Agent/Skill 列表同款表格（启用 / 名称 / 说明 / 状态）
  box.appendChild(ptEl('div', 'pt-title', '公共工具（关闭只影响自己）'));
  const publicTools = d.publicTools || [];
  if (!publicTools.length) {
    box.appendChild(ptEl('div', 'empty', '（暂无公共工具）'));
  } else {
    const pubTable = ptTable('pt-public', ['启用', '名称', '说明', '状态']);
    publicTools.forEach(t => {
      const cb = document.createElement('input');
      cb.type = 'checkbox';
      cb.checked = !!t.enabled;
      cb.disabled = !!t.mandatory;
      cb.title = t.mandatory ? '必选工具，不能关闭' : '关闭只影响自己';
      cb.onchange = async () => {
        try {
          const r = await apiCommand('personalToolToggle', { assetId: t.assetId, enabled: cb.checked });
          if (!r.success) { toast(r.error || r.message || '保存失败', 'err'); cb.checked = !cb.checked; }
          else loadPersonalTools();
        } catch (e) { toast(e.message, 'err'); }
      };
      const rawName = String(t.name || '');
      const display = String(t.displayName || '').trim();
      const nameCell = display && display !== rawName
        ? { text: display, sub: rawName } : rawName;
      const desc = String(t.description || '').trim();
      const tr = ptRow(pubTable, [
        cb,
        nameCell,
        desc,
        t.mandatory ? '必选' : '可选'
      ]);
      const tds = tr.children;
      if (tds[1]) tds[1].title = display && display !== rawName
        ? (display + '  ' + rawName) : rawName;
      if (tds[2]) tds[2].title = desc;
    });
    box.appendChild(pubTable);
  }

  // 我的工具列表：名称/函数名两行、说明省略、类型/状态/操作列（同 Agent 列表视觉）
  box.appendChild(ptEl('div', 'pt-title', '我的工具'));
  const assets = d.assets || [];
  let openAgentEditor = null;   // 表格行「编辑」打开下方 Agent 表单（同一表单新增/编辑复用）
  if (!assets.length) {
    box.appendChild(ptEl('div', 'empty', '（还没有个人工具）'));
  } else {
    const assetTable = ptTable('pt-assets',
      ['名称 / 函数名', '说明', '状态 / 类型', '操作']);
    const kindLabel = { agent: 'Agent', skill: 'Skill', mcp: 'MCP' };
    const statusLabel = { active: '启用', pending: '待审核', disabled: '已停用' };
    assets.forEach(a => {
      const name = String(a.name || a.functionName || '?');
      const fn = String(a.functionName || '');
      const desc = String(a.description || '').trim();
      const kind = kindLabel[String(a.kind || '')] || String(a.kind || '—');
      const st = statusLabel[String(a.status || '')] || String(a.status || '—');
      const ops = ptEl('span', 'pt-ops');
      if (String(a.kind || '') === 'agent') {
        const edit = ptEl('button', 'edit', '编辑');
        edit.title = '编辑个人 Agent: ' + name;
        edit.onclick = () => { if (openAgentEditor) openAgentEditor(a); };
        ops.appendChild(edit);
      }
      const del = ptEl('button', 'del', '删除');
      del.title = '删除: ' + name;
      del.onclick = async () => {
        if (!confirm('确认删除个人工具 ' + name + ' ?')) return;
        try {
          const r = await apiCommand('personalToolDelete', { assetId: a.assetId });
          toast(r.success ? '已删除' : (r.error || r.message || '删除失败'), r.success ? 'ok' : 'err');
          if (r.success) loadPersonalTools();
        } catch (e) { toast(e.message, 'err'); }
      };
      ops.appendChild(del);
      const tr = ptRow(assetTable, [
        fn && fn !== name ? { text: name, sub: fn } : name,
        desc,
        { text: st, sub: kind },
        ops
      ]);
      const tds = tr.children;
      if (tds[0]) tds[0].title = (fn && fn !== name) ? (name + '  ' + fn) : name;
      if (tds[1]) tds[1].title = desc;
      if (tds[2]) tds[2].title = kind + ' · ' + st + ' · v'
        + (a.version != null ? a.version : 0)
        + (a.assetId ? ' · ' + a.assetId : '');
    });
    box.appendChild(assetTable);
  }

  // 新增 / 编辑个人 Agent（列表行点「编辑」复用同一表单，带 assetId 保存即更新）
  const ag = document.createElement('details'); ag.className = 'mini pt-agent-form';
  const agSummary = document.createElement('summary');
  agSummary.textContent = '新增个人 Agent';
  ag.appendChild(agSummary);
  const agBox = ptEl('div', 'box'); ag.appendChild(agBox);
  const agName = ptInput('名称（如 日报助手）');
  const agFn = ptInput('函数名（可选，字母数字下划线）');
  const agDesc = ptInput('描述（LLM 据此决定何时调用）');
  const agInstr = ptInput('指令（System 提示词，只能叠加）');
  const agTools = ptInput('可用工具（逗号分隔，如 pubToolA,my_translate）');
  [agName, agFn, agDesc, agInstr, agTools].forEach(i => agBox.appendChild(i));
  const agSave = ptEl('button', 'primary', '保存个人 Agent');
  const agCancel = ptEl('button', 'cancel', '取消编辑');
  agCancel.style.display = 'none';
  let editingAgentId = null;
  const resetAgentForm = () => {
    editingAgentId = null;
    agName.value = ''; agFn.value = ''; agDesc.value = ''; agInstr.value = ''; agTools.value = '';
    agSummary.textContent = '新增个人 Agent';
    agSave.textContent = '保存个人 Agent';
    agCancel.style.display = 'none';
    ag.open = false;
  };
  openAgentEditor = (a) => {
    editingAgentId = a.assetId || null;
    agName.value = a.name || '';
    agFn.value = a.functionName || '';
    agDesc.value = a.description || '';
    const def = (a.definition && typeof a.definition === 'object') ? a.definition : {};
    agInstr.value = def.instruction != null ? String(def.instruction) : '';
    agTools.value = Array.isArray(def.tools)
      ? def.tools.join(', ') : (def.tools != null ? String(def.tools) : '');
    agSummary.textContent = '编辑个人 Agent：' + (a.name || a.functionName || '');
    agSave.textContent = '保存修改';
    agCancel.style.display = '';
    ag.open = true;
    if (ag.scrollIntoView) ag.scrollIntoView({ block: 'nearest' });
  };
  agSave.onclick = async () => {
    const editing = editingAgentId;
    const tools = agTools.value.split(/[,;\s]+/).filter(Boolean);
    const payload = {
      name: agName.value.trim(), functionName: agFn.value.trim(),
      description: agDesc.value.trim(), instruction: agInstr.value.trim(), tools
    };
    if (editing) payload.assetId = editing;
    try {
      const r = await apiCommand('personalToolSaveAgent', payload);
      toast(r.success ? (editing ? '已更新' : '已保存')
        : (r.error || r.message || '保存失败'), r.success ? 'ok' : 'err');
      if (r.success) { resetAgentForm(); loadPersonalTools(); }
    } catch (e) { toast(e.message, 'err'); }
  };
  agCancel.onclick = () => resetAgentForm();
  agBox.appendChild(agSave);
  agBox.appendChild(agCancel);
  box.appendChild(ag);

  // 新增个人 MCP
  const mc = document.createElement('details'); mc.className = 'mini';
  mc.innerHTML = '<summary>新增个人 MCP</summary>';
  const mcBox = ptEl('div', 'box'); mc.appendChild(mcBox);
  const mcName = ptInput('名称');
  const mcFn = ptInput('函数名（工具名前缀）');
  const mcDesc = ptInput('描述');
  const mcTransport = document.createElement('select');
  [['stdio', 'stdio（管理员预审模板）'], ['sse', '远程 URL (http/https)']].forEach(([v, t]) => {
    const o = document.createElement('option'); o.value = v; o.textContent = t; mcTransport.appendChild(o);
  });
  const mcTmpl = ptInput('模板 ID（stdio，如 filesystem）');
  const mcUrl = ptInput('远程 URL（sse）');
  const mcArgs = ptInput('附加参数（模板允许时）');
  const mcEnv = document.createElement('textarea');
  mcEnv.rows = 2; mcEnv.placeholder = '凭据环境变量，每行 KEY=VALUE';
  [mcName, mcFn, mcDesc, mcTransport, mcTmpl, mcUrl, mcArgs, mcEnv].forEach(i => mcBox.appendChild(i));
  const mcSave = ptEl('button', 'primary', '保存个人 MCP');
  mcSave.onclick = async () => {
    const transport = mcTransport.value;
    const payload = {
      name: mcName.value.trim(), functionName: mcFn.value.trim(),
      description: mcDesc.value.trim(), transport
    };
    if (transport === 'stdio') {
      payload.templateId = mcTmpl.value.trim();
      if (mcArgs.value.trim()) payload.args = mcArgs.value.trim();
      const env = ptParseEnv(mcEnv.value);
      if (Object.keys(env).length) payload.env = env;
    } else {
      payload.url = mcUrl.value.trim();
    }
    try {
      const r = await apiCommand('personalToolSaveMcp', payload);
      toast(r.success ? '已保存' : (r.error || r.message || '保存失败'), r.success ? 'ok' : 'err');
      if (r.success) loadPersonalTools();
    } catch (e) { toast(e.message, 'err'); }
  };
  mcBox.appendChild(mcSave);
  box.appendChild(mc);

  // 上传个人 Skill（zip：SKILL.md + scripts/）
  const sk = document.createElement('details'); sk.className = 'mini';
  sk.innerHTML = '<summary>上传个人 Skill（zip）</summary>';
  const skBox = ptEl('div', 'box'); sk.appendChild(skBox);
  const skFn = ptInput('函数名（如 my_translate）');
  const skDesc = ptInput('描述（可选，默认读 SKILL.md frontmatter）');
  const skFile = document.createElement('input');
  skFile.type = 'file'; skFile.accept = '.zip';
  [skFn, skDesc, skFile].forEach(i => skBox.appendChild(i));
  const skSave = ptEl('button', 'primary', '上传并保存');
  skSave.onclick = async () => {
    const f = skFile.files && skFile.files[0];
    if (!f) { toast('请选择 zip 文件', 'err'); return; }
    if (f.size > 6 * 1024 * 1024) { toast('zip 过大（上限约 5MB）', 'err'); return; }
    try {
      const b64 = await ptReadFileBase64(f);
      const r = await apiCommand('personalToolUploadSkill', {
        functionName: skFn.value.trim(), description: skDesc.value.trim(), zipBase64: b64
      });
      toast(r.success ? '已保存' : (r.error || r.message || '保存失败'), r.success ? 'ok' : 'err');
      if (r.success) loadPersonalTools();
    } catch (e) { toast(e.message, 'err'); }
  };
  skBox.appendChild(skSave);
  box.appendChild(sk);

  // 管理员：为用户导入 Skill
  if (state.isAdmin) {
    const im = document.createElement('details'); im.className = 'mini';
    im.innerHTML = '<summary>管理员：为用户导入 Skill</summary>';
    const imBox = ptEl('div', 'box'); im.appendChild(imBox);
    const imUser = ptInput('目标用户 userId（如 tianlong）');
    const imFn = ptInput('函数名');
    const imFile = document.createElement('input');
    imFile.type = 'file'; imFile.accept = '.zip';
    [imUser, imFn, imFile].forEach(i => imBox.appendChild(i));
    const imSave = ptEl('button', 'primary', '导入');
    imSave.onclick = async () => {
      const f = imFile.files && imFile.files[0];
      if (!imUser.value.trim()) { toast('请填写目标用户', 'err'); return; }
      if (!f) { toast('请选择 zip 文件', 'err'); return; }
      try {
        const b64 = await ptReadFileBase64(f);
        const r = await apiCommand('personalToolImportSkill', {
          targetUserId: imUser.value.trim(), functionName: imFn.value.trim(), zipBase64: b64
        });
        toast(r.success ? '已导入' : (r.error || r.message || '导入失败'), r.success ? 'ok' : 'err');
      } catch (e) { toast(e.message, 'err'); }
    };
    imBox.appendChild(imSave);
    box.appendChild(im);
  }
}

// ======================== 面板：配置重载 ========================
/** 可重载配置模块列表（数据源：agentService reloadableModules）。
 *  mode=none 显示"没有可重载配置的模块"；失败显示错误，不清成白板。 */
async function loadReloadables() {
  const box = $('#reloadablesBox');
  if (!box) return;
  box.innerHTML = '<div class="empty">加载中...</div>';
  try {
    const r = await apiCommand('reloadableModules', {});
    if (!r.success) {
      box.innerHTML = '<div class="fail-msg">✗ ' + esc(r.error || r.message || '加载失败') + '</div>';
      return;
    }
    const d = r.data || {};
    if (d.mode === 'none') {
      box.innerHTML = '<div class="muted">' + esc(r.message || '没有可重载配置的模块') + '</div>';
      return;
    }
    const modules = d.modules || [];
    const rows = modules.map(m => {
      const prog = m.familyName && m.familyName !== m.name
        ? (m.name + '（' + m.familyName + '）') : m.name;
      const human = String(m.displayName || '').trim();
      return {
        name: human && human !== m.name && human !== m.familyName
          ? human + '（' + prog + '）' : prog,
        status: m.reloadable ? '✓ 可重载' : ('✗ ' + (m.reason || '不可重载')),
        file: m.configFile || '—',
        _op: ''
      };
    });
    const wrap = document.createElement('div');
    renderTable(wrap, [['name', '模块'], ['status', '状态'], ['file', '配置文件'], ['_op', '操作']], rows);
    const trs = wrap.querySelectorAll('table.tbl tr');
    modules.forEach((m, idx) => {
      const tr = trs[idx + 1];
      if (!tr) return;
      const summary = String(m.summary || '').trim();
      if (summary && tr.children[0]) tr.children[0].title = summary;
      const cell = tr.lastElementChild;
      cell.innerHTML = '';
      const mkBtn = (label, enabled, handler, disabledTitle) => {
        const b = document.createElement('button');
        b.textContent = label;
        b.style.marginRight = '4px';
        b.disabled = !enabled;
        if (!enabled && disabledTitle) b.title = disabledTitle;
        b.onclick = handler;
        return b;
      };
      cell.appendChild(mkBtn('重载', !!m.reloadable,
        () => reloadModuleConfigCmd(m.name)));
      cell.appendChild(mkBtn('查看配置', m.viewable === true,
        () => viewModuleConfig(m.name), '未在 viewableModules 白名单'));
      cell.appendChild(mkBtn('查看参数', m.viewable === true,
        () => viewModuleParams(m.name), '未在 viewableModules 白名单'));
    });
    box.innerHTML = '';
    box.appendChild(wrap);
  } catch (e) {
    box.innerHTML = '<div class="fail-msg">✗ ' + esc(e.message) + '</div>';
  }
}

/** 行内配置重载：成功刷新名单；失败只 toast，保留当前列表 */
async function reloadModuleConfigCmd(name) {
  try {
    const r = await apiCommand('reloadModuleConfig', { name: name });
    toast((r.success ? '✓ ' : '✗ ') + (r.message || r.error || ''), r.success ? 'ok' : 'err');
    if (r.success) loadReloadables();
  } catch (e) { toast(e.message, 'err'); }
}

/** 查看类结果统一弹框（复用参数弹框，等宽 pre 展示；内容由后端截断/门禁） */
function showViewModal(title, text) {
  $('#pmTitle').textContent = title;
  const body = $('#pmBody');
  body.innerHTML = '';
  const pre = document.createElement('pre');
  pre.className = 'out';
  pre.style.whiteSpace = 'pre-wrap';
  pre.style.wordBreak = 'break-word';
  pre.textContent = text || '';
  body.appendChild(pre);
  $('#paramModal').classList.remove('hidden');
}

async function viewModuleConfig(name) {
  try {
    const r = await apiCommand('configView', { name: name });
    showViewModal('配置: ' + name,
      r.success ? (r.message || '') : ('✗ ' + (r.error || r.message || '失败')));
  } catch (e) { showViewModal('配置: ' + name, '✗ ' + e.message); }
}

async function viewModuleParams(name) {
  try {
    const r = await apiCommand('paramsView', { name: name });
    showViewModal('运行参数: ' + name,
      r.success ? (r.message || '') : ('✗ ' + (r.error || r.message || '失败')));
  } catch (e) { showViewModal('运行参数: ' + name, '✗ ' + e.message); }
}

/** 列表表格右侧追加"操作"列：参数 / 卸载 / 重载，按行携带家族名自动操作。
 *  家族名无 ':' 的是顶层自注册模块（如 aiagent_master），无父路径可解析，不给按钮。 */
function attachToolOps(box, rows) {
  const trs = [...box.querySelectorAll('table.tbl tr')];
  if (!trs.length) return;
  trs[0].insertAdjacentHTML('beforeend', '<th>操作</th>');
  trs.slice(1).forEach((tr, i) => {
    const r = rows[i] || {};
    const td = document.createElement('td');
    if (r.key && r.key.indexOf(':') > 0) {
      const family = r.key;
      const type = r.type;
      const b1 = document.createElement('button');
      b1.textContent = '参数';
      b1.title = '查看参数: ' + family;
      b1.onclick = () => loadParam(family);
      const b2 = document.createElement('button');
      b2.textContent = '卸载';
      b2.title = '卸载: ' + family;
      b2.onclick = () => {
        if (!confirm('确认卸载 ' + family + ' ?')) return;
        runToolOp('uninstall', type, family);
      };
      const b3 = document.createElement('button');
      b3.textContent = '重载';
      b3.title = '重载: ' + family;
      b3.onclick = () => runToolOp('reload', type, family);
      td.appendChild(b1);
      td.appendChild(b2);
      td.appendChild(b3);
    } else {
      td.textContent = '—';
    }
    tr.appendChild(td);
  });
}

/** 行内卸载/重载：复用后端 /uninstall /reload 接口（type + 家族名），结果 toast，卸载成功后刷新列表 */
async function runToolOp(action, type, family) {
  try {
    const r = await apiCommand(action, { type, name: family });
    toast((r.success ? '✓ ' : '✗ ') + (r.message || r.error || action), r.success ? 'ok' : 'err');
    if (r.success && action === 'uninstall') {
      if (type === 'agent') loadAgents(); else loadSkills();
    }
  } catch (e) { toast(e.message, 'err'); }
}

/** 行内查看参数（家族名自动带入，无需手输）：弹框展示，点遮罩或"关闭"退出 */
async function loadParam(family) {
  const modal = $('#paramModal');
  const body = $('#pmBody');
  $('#pmTitle').textContent = '参数: ' + family;
  body.innerHTML = '<div class="empty">加载中...</div>';
  modal.classList.remove('hidden');
  try {
    const r = await apiCommand('param', { toolName: family });
    body.innerHTML = '';
    if (!r.success) {
      body.innerHTML = '<div class="fail-msg">✗ ' + esc(r.error || r.message) + '</div>';
      return;
    }
    const p = r.data || {};
    const entries = Object.entries(p);
    if (!entries.length) { body.innerHTML = '<div class="empty">（无参数）</div>'; return; }
    const tab = document.createElement('div');
    body.appendChild(tab);
    renderTable(tab, [['k', '参数'], ['v', '值']], entries.map(([k, v]) => ({ k, v: typeof v === 'object' ? JSON.stringify(v) : v })));
  } catch (e) { body.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>'; }
}
function closeParam() {
  $('#paramModal').classList.add('hidden');
}

async function doInstall() {
  const type = $('#installType').value;
  const name = $('#installName').value.trim();
  const ref = $('#installRef').value.trim();
  const target = $('#installTarget').value.trim();
  const msgBox = $('#opMsg');
  if (!name) { toast('请输入名称/目录', 'err'); return; }
  const params = { type, name };
  if (ref) {
    if (type === 'skill') params.targetAgent = ref;
    else if (type === 'agent') params.classRef = ref;
    else params.classFile = ref;
  }
  if (target) params.targetAgent = target;
  try {
    const r = await apiCommand('install', params);
    msgBox.innerHTML = r.success
      ? '<div class="ok-msg">✓ ' + esc(r.message) + '</div>'
      : '<div class="fail-msg">✗ ' + esc(r.error || r.message) + '</div>';
  } catch (e) { msgBox.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>'; }
}

// ======================== 面板：MCP ========================
let mcpLastKw = '';   // 最近一次搜索关键词（详情页返回时恢复）
async function mcpSearch() {
  const kw = $('#mcpKw').value.trim();
  mcpLastKw = kw;
  const box = $('#mcpSearchBox');
  box.innerHTML = '<div class="empty">搜索中...</div>';
  try {
    const r = await apiCommand('mcpSearch', kw ? { mcpKeyword: kw } : {});
    box.innerHTML = '';
    const list = r.data || [];
    if (!list.length) { box.innerHTML = '<div class="empty">（无结果）</div>'; return; }
    list.forEach((it, i) => {
      const d = document.createElement('div');
      d.className = 'box';
      d.innerHTML = '<div class="ok-msg">' + (i + 1) + '. ' + esc(it.name) + ' [' + esc(it.runtime || '?') + '/' + esc(it.category || '?') + ']</div>' +
        '<div class="empty">' + esc(it.description || '') + '</div>' +
        '<div class="empty">包: ' + esc(it.package) + ' 安装: ' + esc(it.installCmd || '') + (it.env ? ' 环境变量: ' + esc(it.env) : '') + '</div>';
      const b = document.createElement('button');
      b.textContent = '安装';
      b.onclick = () => mcpInstall(it.package);
      const d2 = document.createElement('div');
      d2.appendChild(b);
      const b2 = document.createElement('button');
      b2.textContent = '详情';
      b2.onclick = () => mcpInfo(it.package);
      d2.appendChild(b2);
      d.appendChild(d2);
      box.appendChild(d);
    });
  } catch (e) { box.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>'; }
}
async function mcpInfo(pkg) {
  const box = $('#mcpSearchBox');
  try {
    const r = await apiCommand('mcpInfo', { mcpPackage: pkg });
    if (!r.success) { box.innerHTML = '<div class="fail-msg">' + esc(r.error || r.message) + '</div>'; return; }
    const i = r.data || {};
    const lines = [];
    lines.push((i.name || i.package || pkg) + '  包: ' + (i.package || ''));
    if (i.version) lines.push('版本: ' + i.version);
    lines.push('运行时: ' + (i.runtime || '?') + ' / ' + (i.command || '?'));
    if (i.description) lines.push('\n【功能说明】\n' + i.description);
    if (i.keywords) lines.push('\n关键词: ' + i.keywords);
    if (i.tools) lines.push('\n【主要工具】\n' + i.tools);
    if (i.homepage) lines.push('\n主页: ' + i.homepage);
    if (i.repository) lines.push('仓库: ' + i.repository);
    if (i.env) lines.push('\n环境变量: ' + i.env);
    // 详情视图 + 返回按钮（返回时用上次关键词重跑搜索）
    box.innerHTML = '<div class="btn-row"><button onclick="mcpBackToList()">← 返回列表</button></div>'
      + '<pre class="out">' + esc(lines.join('\n')) + '</pre>';
  } catch (e) { box.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>'; }
}
/** 详情 → 返回列表：用上次关键词重新搜索 */
function mcpBackToList() {
  $('#mcpKw').value = mcpLastKw;
  mcpSearch();
}
async function mcpInstall(pkg) {
  try {
    const r = await apiCommand('mcpInstall', { mcpPackage: pkg });
    toast(r.message || r.error, r.success ? 'ok' : 'err');
    if (r.success) mcpList();
  } catch (e) { toast(e.message, 'err'); }
}
async function mcpList() {
  const box = $('#mcpListBox');
  box.innerHTML = '<div class="empty">加载中...</div>';
  try {
    const r = await apiCommand('mcpList', {});
    const list = r.data || [];
    if (!list.length) { box.innerHTML = '<div class="empty">（无已安装 MCP Agent）</div>'; return; }
    const rows = list.map(m => ({
      name: m.familyName || m.name || '?',
      state: m.initialized ? 'OK' : '--',
      desc: m.description || ''
    }));
    renderTable(box, [['name', '家族名'], ['state', '状态'], ['desc', '描述']], rows);
    [...box.querySelectorAll('table.tbl tr')].slice(1).forEach((tr, i) => {
      const name = rows[i] && rows[i].name;
      if (!name) return;
      const td = document.createElement('td');
      const b = document.createElement('button');
      b.textContent = '卸载';
      b.onclick = () => {
        if (confirm('确认卸载 MCP Agent ' + name + ' ?')) mcpRemove(name);
      };
      td.appendChild(b);
      tr.appendChild(td);
    });
  } catch (e) { box.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>'; }
}
async function mcpRemove(name) {
  try {
    const r = await apiCommand('mcpRemove', { agentName: name });
    toast(r.message || r.error, r.success ? 'ok' : 'err');
    if (r.success) mcpList();
  } catch (e) { toast(e.message, 'err'); }
}

// ======================== 通用确认弹框 ========================
let confirmResolve = null;
function closeConfirm(result) {
  $('#confirmModal').classList.add('hidden');
  const r = confirmResolve;
  confirmResolve = null;
  if (r) r(result);
}
/** 返回 Promise<boolean>：确定=true；取消或点遮罩=false */
function confirmDialog(title, text, okText) {
  return new Promise(resolve => {
    confirmResolve = resolve;
    $('#cfTitle').textContent = title;
    $('#cfText').textContent = text;
    $('#cfOkBtn').textContent = okText || '确 定';
    $('#confirmModal').classList.remove('hidden');
  });
}

// ======================== 面板：评测/测试 ========================
// 评测会真实调 LLM（耗 token、要等），误点代价不小 —— 除 list（只读用例清单）外先确认
const EVAL_CONFIRM = {
  suite:   ['开始全量评测？', '将按用例目录逐条调用被测 Agent，会真实消耗 LLM token 与时间。'],
  quick:   ['开始快速自检？', '将调用被测 Agent 跑一条内置用例，会消耗 LLM token。'],
  run:     ['运行这条用例？', '将调用被测 Agent（agent_chat 用例消耗 LLM token；skill_execute 用例直接调 Skill）。'],
  cascade: ['开始级联评测？', '将自动发现目标 Agent 的子 Agent/Skill 并逐个评测，会消耗较多 LLM token 与时间。'],
};
async function evalCmd(sub, arg) {
  const params = { subAction: sub };
  if (sub === 'run') params.caseId = $('#evalCase').value.trim();
  if (sub === 'cascade' && $('#evalAgent').value.trim()) params.agent = $('#evalAgent').value.trim();
  // 先校验再弹确认：参数不全时不该先让用户点一次"开始评测"
  if (sub === 'run' && !params.caseId) { toast('请输入 caseId', 'err'); return; }

  const conf = EVAL_CONFIRM[sub];
  if (conf) {
    const ok = await confirmDialog(conf[0], conf[1], '开始评测');
    if (!ok) return;
  }

  const box = $('#evalBox');
  box.innerHTML = '<div class="empty">执行中...</div>';
  try {
    const r = await apiCommand('eval', params);
    box.innerHTML = '';
    if (r.success) {
      if (sub === 'list') {
        const rows = (r.data || []).map(c => ({ c: typeof c === 'string' ? c : JSON.stringify(c) }));
        renderTable(box, [['c', '用例']], rows);
      } else if (r.data && typeof r.data === 'object') {
        const d = r.data;
        let html = '<div class="ok-msg">✓ 评测完成: ' + d.passed + '/' + d.total + ' 通过' +
          (d.passRate ? ' (' + Math.round(d.passRate * 100) + '%)' : '') + '</div>';
        if (d.reportPath) html += '<div class="empty">报告: ' + esc(d.reportPath) + '</div>';
        box.innerHTML = html;
        appendReport(box, d);
      } else {
        box.innerHTML = '<div class="ok-msg">✓ ' + esc(r.message) + '</div>';
      }
    } else {
      // 失败也要看图：用例挂了的时候报告（失败详情那一节）恰恰最该看
      box.innerHTML = '<div class="fail-msg">✗ ' + esc(r.error || r.message) + '</div>';
      appendReport(box, r.data);
    }
  } catch (e) { box.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>'; }
}
async function testCmd(mode) {
  const box = $('#testBox');
  box.innerHTML = '<div class="empty">执行中...</div>';
  try {
    let params = {};
    if (mode === 'list') params = { caseName: 'list' };
    else if (mode === 'one') {
      const c = $('#testCase').value.trim();
      if (!c) { toast('请输入用例名', 'err'); box.innerHTML = ''; return; }
      params = { caseName: c };
    }
    const r = await apiCommand('test', params);
    box.innerHTML = '';
    if (!r.success) {
      box.innerHTML = '<div class="fail-msg">✗ ' + esc(r.error || r.message) + '</div>';
      appendReport(box, r.data);
      return;
    }
    if (mode === 'list') {
      const rows = (r.data || []).map(c => ({ c }));
      renderTable(box, [['c', '用例']], rows);
    } else {
      const d = r.data || {};
      box.innerHTML = '<div class="ok-msg">✓ 测试完成: ' + d.passed + '/' + d.total + ' 通过' +
        (d.failed ? '，失败 ' + d.failed : '') + '</div>';
      if (d.reportPath) box.innerHTML += '<div class="empty">报告: ' + esc(d.reportPath) + '</div>';
      appendReport(box, d);
    }
  } catch (e) { box.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>'; }
}

// ======================== 面板：追踪/统计 ========================
// 环节英文 → 中文标签（服务层返回原始 stage，展示转换在 UI 层）
const STAGE_CN = { roundStart: '轮次开始', llmRequest: '发送LLM', llmResponse: 'LLM返回',
  autoDelegate: '框架自动委托',
  toolStart: '工具开始', toolEnd: '工具结束', approvalRequested: '请求审批', roundEnd: '轮次结束' };
const TRACE_HEADERS = [['time', '时间'], ['stage', '环节'], ['agent', 'Agent'], ['dur', '耗时'], ['detail', '摘要']];
// 最近一次查询的原始 stages（重放按钮按下标取环节）
let lastTraceStages = null;
function fmtTraceTime(ts) {
  const d = new Date(ts);
  const p = x => String(x).padStart(2, '0');
  return p(d.getHours()) + ':' + p(d.getMinutes()) + ':' + p(d.getSeconds()) + '.' + String(d.getMilliseconds()).padStart(3, '0');
}
function toTraceRows(arr) {
  return arr.map(s => ({
    time: fmtTraceTime(s.ts),
    stage: STAGE_CN[s.stage] || s.stage,
    agent: s.agentName,
    dur: s.durationMs > 0 ? s.durationMs + 'ms' : '',
    detail: s.detail || ''
  }));
}
async function doTrace() {
  const box = $('#traceBox');
  box.innerHTML = '<div class="empty">查询中...</div>';
  try {
    const r = await apiCommand('trace', { sessionId: state.sessionId });
    box.innerHTML = '';
    if (r.success) {
      const arr = Array.isArray(r.data) ? r.data : [];
      if (arr.length) {
        lastTraceStages = arr;
        // 手拼表格（renderTable 不支持操作列）：每行末加「▶ 重放」（roundEnd 行无按钮）
        const rows = toTraceRows(arr);
        let h = '<table class="tbl"><tr>' + TRACE_HEADERS.map(x => '<th>' + esc(x[1]) + '</th>').join('') + '<th>操作</th></tr>';
        arr.forEach((s, i) => {
          const act = s.stage === 'roundEnd' ? '' : '<button onclick="replayTrace(' + i + ')">▶ 重放</button>';
          h += '<tr>' + TRACE_HEADERS.map(x => '<td>' + esc(rows[i][x[0]]) + '</td>').join('') + '<td>' + act + '</td></tr>';
        });
        box.innerHTML = h + '</table>';
      } else {
        renderPre(box, ['（无环节记录）']);
      }
    } else {
      box.innerHTML = '<div class="fail-msg">✗ ' + esc(r.error || r.message) + '</div>';
    }
  } catch (e) { box.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>'; }
}
async function doTraceLlm() {
  const box = $('#traceBox');
  box.innerHTML = '<div class="empty">查询中...</div>';
  try {
    const r = await apiCommand('traceLlm', { sessionId: state.sessionId });
    box.innerHTML = '';
    if (r.success) {
      const arr = Array.isArray(r.data) ? r.data : [];
      if (arr.length) {
        lastTraceStages = arr;
        // 表格行与 payload 折叠块交错：每条环节行下方紧跟其完整内容（跨列单元格）；
        // 每行末加「▶ 重放」（roundEnd 行无按钮）
        const rows = toTraceRows(arr);
        let h = '<table class="tbl"><tr>' + TRACE_HEADERS.map(x => '<th>' + esc(x[1]) + '</th>').join('') + '<th>操作</th></tr>';
        arr.forEach((s, i) => {
          const act = s.stage === 'roundEnd' ? '' : '<button onclick="replayTrace(' + i + ')">▶ 重放</button>';
          h += '<tr>' + TRACE_HEADERS.map(x => '<td>' + esc(rows[i][x[0]]) + '</td>').join('') + '<td>' + act + '</td></tr>';
          if (s.payload) {
            h += '<tr><td colspan="' + (TRACE_HEADERS.length + 1) + '"><details><summary>[' + (i + 1) + '] ' + esc(STAGE_CN[s.stage] || s.stage) + ' - ' + esc(s.detail || '') + '</summary><pre>' + esc(s.payload) + '</pre></details></td></tr>';
          }
        });
        box.innerHTML = h + '</table>';
      } else {
        renderPre(box, ['（无环节记录）']);
      }
    } else {
      box.innerHTML = '<div class="fail-msg">✗ ' + esc(r.error || r.message) + '</div>';
    }
  } catch (e) { box.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>'; }
}

/** trace 定点重放：从第 i 个环节（0-based）重新执行后半段，结果作为新的一轮 */
async function replayTrace(i) {
  const s = lastTraceStages ? lastTraceStages[i] : null;
  if (!s || s.stage === 'roundEnd') return;
  if (!confirm('从环节 ' + (i + 1) + '（' + (STAGE_CN[s.stage] || s.stage) + '）重放？\n将重新执行该环节及之后的部分，结果作为新的一轮。')) return;
  const box = $('#replayResult');
  box.innerHTML = '<div class="empty">重放中（' + (STAGE_CN[s.stage] || s.stage) + '）...</div>';
  box.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
  try {
    const r = await apiCommand('traceReplay', { sessionId: state.sessionId, index: i + 1 });
    if (r.success) {
      // 重放结果进聊天交互界面（新的一轮）：系统标签 + AI 回答气泡
      appendSysMsg('↺ 已从环节 ' + (i + 1) + '（' + (STAGE_CN[s.stage] || s.stage) + '）重放：' + (r.message || ''));
      if (r.response) appendMsg('ai', r.response);
      // 结果区仅保留状态行
      box.innerHTML = '<div class="ok-msg">✓ ' + esc(r.message || '重放完成') + '</div>';
      doTrace();   // 刷新环节表（monitor 已切到新轮）
    } else {
      box.innerHTML = '<div class="fail-msg">✗ ' + esc(r.error || r.message) + '</div>';
    }
  } catch (e) {
    box.innerHTML = '<div class="fail-msg">✗ ' + esc(e.message) + '</div>';
  }
}
async function doStats() {
  const box = $('#traceBox');
  box.innerHTML = '<div class="empty">统计中...</div>';
  try {
    const r = await apiCommand('stats', { sessionId: state.sessionId, userId: state.userId });
    renderPre(box, r.success ? (Array.isArray(r.data) ? r.data : [r.message]) : [r.error || r.message]);
  } catch (e) { box.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>'; }
}
async function doStatsAll() {
  const box = $('#traceBox');
  box.innerHTML = '<div class="empty">统计中...</div>';
  try {
    const r = await apiCommand('statsAll', { userId: state.userId });
    renderPre(box, r.success ? (Array.isArray(r.data) ? r.data : [r.message]) : [r.error || r.message]);
  } catch (e) { box.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>'; }
}
async function doStatsAgent() {
  const box = $('#traceBox');
  box.innerHTML = '<div class="empty">统计中...</div>';
  try {
    const r = await apiCommand('statsAgent', { sessionId: state.sessionId, userId: state.userId });
    renderPre(box, r.success ? (Array.isArray(r.data) ? r.data : [r.message]) : [r.error || r.message]);
  } catch (e) { box.innerHTML = '<div class="fail-msg">' + esc(e.message) + '</div>'; }
}

// ======================== 审批弹框 ========================
// 同一批工具调用可能同时产生多条审批（如 4 个 file_operation 一起到达）。弹框只有一套 DOM：
// 后到的事件若直接覆盖 currentApproval，前面的审批就"看不见"，其工具一直等不到决策 →
// 整批工具卡死、会话长时间 thinking。必须排队、逐个展示（弹框一次只显示一单）。
let currentApproval = null;
const approvalQueue = [];      // 已到达但还没轮到展示的审批事件（FIFO）
let pendingDecision = null;    // 正在提交决策的 approvalId：resolved 推送对自己刚点的决策不重复提示
function showApprovalModal(evt) {
  // 去重：SSE 重连会重放全部 pending 审批，同一 approvalId 不得重复入队/重渲染
  const dup = (currentApproval && currentApproval.approvalId === evt.approvalId)
      || approvalQueue.some(a => a.approvalId === evt.approvalId);
  if (dup) return;
  if (currentApproval) { approvalQueue.push(evt); return; }   // 已有弹框：排队等当前这单结束
  renderApprovalModal(evt);
}
function renderApprovalModal(evt) {
  currentApproval = evt;
  const stale = $('#approvalModal .ap-source');
  if (stale) stale.remove();                        // 上一次审批可能带来源行 → 先清，防叠加
  const staleAgo = $('#approvalModal .ap-stale');
  if (staleAgo) staleAgo.remove();                  // 陈举行同理：先清，防上一单的"发起于…前"跟到下一单
  if (evt.fromTask) {
    // 来自后台任务执行会话的审批：标注来源（本会话卡片里能查到名字就优先用）
    const local = (evt.parentSessionId && evt.taskId
      && viewOf(evt.parentSessionId).tasks[evt.taskId]) || null;
    const el = document.createElement('div');
    el.className = 'ap-source';
    el.textContent = '来自后台任务：' + (evt.name || (local && local.name) || evt.taskId || '');
    const desc = $('#apDesc');                      // 弹框结构：h3#apTitle → div#apDesc → 参数区
    if (desc && desc.parentNode) desc.parentNode.insertBefore(el, desc);
  }
  $('#apTitle').textContent = '⚠ 审批请求：' + (evt.toolName || '未知工具');
  $('#apDesc').textContent = evt.description || '需要您的确认';
  // 断点态补批：标注发起时间（避免把几小时前的请求当成刚刚的操作确认）
  if (evt.deferred) {
    const ago = fmtAgo(evt.createdAt);
    const hint = document.createElement('div');
    hint.className = 'ap-stale';
    hint.textContent = '⏳ 该请求发起于' + ago + '（你不在线时转为了待批断点，批准后将继续执行）';
    $('#apDesc').after(hint);
  }
  $('#apArgs').value = evt.args || '{}';
  $('#apReason').value = '';
  $('#apMsg').classList.add('hidden');
  $('#approvalModal').classList.remove('hidden');
}
// 关框统一出口：同时清 currentApproval，防关闭后残留点击再提交（resolved 事件也据此不重复提示）。
// expectedId：只关指定的那一单——决策 HTTP 响应与 approvalResolved 推送可能乱序，若 resolved 已
// 先关框并弹出了下一单，后到的响应不能再把下一单误关掉。
// 关框后队列前进放到 setTimeout 0：避免在触发本次关闭的点击处理（及其后的 maybeAutoResume）
// 还没跑完时就重入渲染下一单。
function closeApprovalModal(expectedId) {
  if (expectedId && currentApproval && currentApproval.approvalId !== expectedId) return;
  $('#approvalModal').classList.add('hidden');
  currentApproval = null;
  setTimeout(() => {
    if (!currentApproval && approvalQueue.length) renderApprovalModal(approvalQueue.shift());
    flushPendingAutoResume();     // 队列前进后再放行该会话的延迟续跑
  }, 0);
}
// 审批已结束时给用户的说明（后端 state：approved/rejected/expired + 结束原因 reason；
// reason 优先——如"审批被中断"（工具超时）比笼统的"其他窗口拒绝"准确）
function approvalEndedText(state, reason) {
  const s = (state || '').toLowerCase();
  if (reason) return '该审批已结束（' + reason + '），弹框已关闭';
  if (s === 'approved') return '该审批已在其他窗口通过，弹框已关闭';
  if (s === 'rejected') return '该审批已在其他窗口拒绝，弹框已关闭';
  if (s === 'expired') return '该审批已超时（按拒绝处理），弹框已关闭';
  return '该审批已结束（可能已在其他窗口处理或已超时），弹框已关闭';
}
async function approveAction(scope) {
  const evt = currentApproval;
  if (!evt) return;
  let modifiedArgs = null;
  try {
    const raw = $('#apArgs').value.trim();
    if (raw && raw !== (evt.args || '{}')) modifiedArgs = JSON.parse(raw);
  } catch (e) {
    $('#apMsg').textContent = '参数不是合法 JSON: ' + e.message;
    $('#apMsg').classList.remove('hidden');
    return;
  }
  try {
    const payload = { subAction: 'approve', approvalId: evt.approvalId, approvalModifiedArguments: modifiedArgs };
    if (scope && scope !== 'once') payload.approvalScope = scope;
    pendingDecision = evt.approvalId;      // 自己正在决策：resolved 推送先到也别提示"其他窗口"
    const r = await apiCommand('approve', payload);
    if (r.success) {
      closeApprovalModal(evt.approvalId);
      toast(r.message, 'ok');
      maybeAutoResume(r, evt);   // 断点态审批（deferred）：决策后自动续跑原会话
    }
    else if (r.approvalEnded) { closeApprovalModal(evt.approvalId); toast(approvalEndedText(), 'err'); }  // 请求已死：自愈关框
    else toast(r.message || r.error, 'err');                                                // 参数校验类失败：留框可改后重试
  } catch (e) { toast(e.message, 'err'); }
  finally { if (pendingDecision === evt.approvalId) pendingDecision = null; }
}
async function rejectAction() {
  const evt = currentApproval;
  if (!evt) return;
  const reason = $('#apReason').value.trim() || '用户拒绝';
  try {
    pendingDecision = evt.approvalId;
    const r = await apiCommand('approve', { subAction: 'reject', approvalId: evt.approvalId, reason });
    if (r.success) {
      closeApprovalModal(evt.approvalId);
      toast(r.message, 'ok');
      maybeAutoResume(r, evt);   // 断点态拒绝后也自动续跑（继续执行 = 让 agent 收下拒绝并收尾）
    }
    else if (r.approvalEnded) { closeApprovalModal(evt.approvalId); toast(approvalEndedText(), 'err'); }
    else toast(r.message || r.error, 'err');
  } catch (e) { toast(e.message, 'err'); }
  finally { if (pendingDecision === evt.approvalId) pendingDecision = null; }
}
// ✕ 关闭按钮：审批弹框是阻塞式决策，纯关界面会让任务悬挂到超时——关闭即按"拒绝"处理
// （结构化拒绝，agent 立即收尾）。先关框再提交：任何响应都不会把框卡住；提交异常时
// 请求可能仍未决，重连重放会再次弹出（自纠正）
async function closeApproval() {
  const evt = currentApproval;
  closeApprovalModal(evt && evt.approvalId);
  if (!evt) return;
  try {
    const r = await apiCommand('approve', { subAction: 'reject', approvalId: evt.approvalId, reason: '用户关闭审批弹框' });
    if (r.success) {
      toast('已按拒绝处理', 'ok');
      maybeAutoResume(r, evt);   // 同 rejectAction：断点态关闭后也自动续跑（继续执行 = 让 agent 收下拒绝并收尾）
    }
    else if (r.approvalEnded) toast(approvalEndedText(), 'err');
    else toast(r.message || r.error, 'err');
  } catch (e) { toast(e.message, 'err'); }
}

// ======================== 自动运行 & 授权面板 ========================
function openPermissions() { $('#permModal').classList.remove('hidden'); loadPermissions(); }
function closePermissions() { $('#permModal').classList.add('hidden'); }

async function toggleAuto() {
  try {
    const on = state.autoRun === true;             // 当前状态 → 点一下取反
    const r = await apiCommand('auto', { sub: on ? 'off' : 'on', sessionId: state.sessionId });
    toast(r.message || r.error, r.success ? 'ok' : 'err');
    if (r.success) { state.autoRun = !on; renderAutoBtn(); }
  } catch (e) { toast(e.message, 'err'); }        // 网络异常：如实提示，不静默
}
function renderAutoBtn() {
  const b = $('#autoBtn');
  if (!b) return;
  b.textContent = state.autoRun ? '🔓 自动运行' : '🔒 自动运行';
  b.classList.toggle('on', state.autoRun === true);
}
async function refreshAutoState() {
  const sid = state.sessionId;                 // 请求发出时的会话；期间可能被切走
  if (!sid) return;
  try {
    const r = await apiCommand('auto', { sub: 'status', sessionId: sid });
    if (state.sessionId !== sid) return;       // 已切走：丢弃迟到响应，别覆盖新会话的开关态
    if (r.success && r.data) { state.autoRun = r.data.on === true; renderAutoBtn(); }
  } catch (e) {}
}
async function loadPermissions() {
  const box = $('#permBox');
  try {
    const r = await apiCommand('permissions', { sub: 'list', userId: state.userId });
    if (!r.success) { box.innerHTML = '<div class="muted">加载失败: ' + esc(r.error || '') + '</div>'; return; }
    const list = r.data || [];
    if (!list.length) { box.innerHTML = '<div class="muted">当前无授权</div>'; return; }
    box.innerHTML = '';
    list.forEach(g => {
      const row = document.createElement('div');
      row.className = 'perm-row';
      const scope = g.scope === 'session' ? '本会话' : '本轮';
      const revokeCmd = { sub: 'revoke', userId: state.userId, sessionId: g.sessionId, ruleId: g.ruleId };
      if (g.operation && g.operation !== '*') revokeCmd.operation = g.operation;
      row.innerHTML = '<span class="muted">[' + scope + ']</span> ' + esc(g.display || g.ruleId)
        + ' <span class="muted">session=' + esc(g.sessionId) + '</span> ';
      const btn = document.createElement('button');
      btn.textContent = '撤销';
      // 行内小按钮：本行不在 .btn-row/.row 里（拿不到结构样式），用 style.css 的 .perm-btn（随主题变色）
      btn.className = 'perm-btn';
      btn.onclick = async () => {
        const rr = await apiCommand('permissions', revokeCmd);
        toast(rr.message || rr.error, rr.success ? 'ok' : 'err');
        loadPermissions(); refreshAutoState();
      };
      row.appendChild(btn);
      box.appendChild(row);
    });
  } catch (e) { box.innerHTML = '<div class="muted">加载异常: ' + esc(e.message) + '</div>'; }
}
async function clearPermissions() {
  try {
    const r = await apiCommand('permissions', { sub: 'clear', userId: state.userId, sessionId: state.sessionId });
    toast(r.message || r.error, r.success ? 'ok' : 'err');
    loadPermissions(); refreshAutoState();
  } catch (e) { toast(e.message, 'err'); }        // 网络异常：如实提示，不静默
}

// ======================== 命令辅助 ========================
async function apiCommand(action, params) {
  return await apiJson('/api/command', { action, params: params || {} });
}

// ======================== 个人资料 ========================
let pendingAvatar = null;   // 已选但未保存的头像 dataURL（关闭弹框/打开弹框/保存成功都会清）
let profileEpoch = 0;   // 关闭/重开/登出时递增，丢弃迟到的资料/头像异步结果

/** 资料弹框提示行：空文本 = 隐藏；isErr 控制错误样式（红）与普通样式 */
function pfMsg(text, isErr) {
  const el = $('#pfMsg');
  if (!text) { el.classList.add('hidden'); return; }
  el.textContent = text;
  el.classList.toggle('err', !!isErr);
  el.classList.remove('hidden');
}

/** 关闭资料弹框：一并清空未提交状态（用完即弃，下次打开不能沿用上次残留） */
function closeProfile() {
  profileEpoch++;
  $('#profileModal').classList.add('hidden');
  pendingAvatar = null;
  $('#pfAvatarFile').value = '';
  $('#pfOldPwd').value = '';
  $('#pfNewPwd').value = '';
  $('#pfNewPwd2').value = '';
  $('#pfMsg').classList.add('hidden');
}

async function openProfile() {
  const epoch = ++profileEpoch;   // 迟到的响应（弹框已关/重开）一律丢弃
  // 每次打开都从未提交状态开始：上次选了头像没保存、输了密码没提交，不能带进这一次
  pendingAvatar = null;
  $('#pfAvatarFile').value = '';
  $('#pfOldPwd').value = '';
  $('#pfNewPwd').value = '';
  $('#pfNewPwd2').value = '';
  try {
    const r = await apiJson('/api/profile', {});
    if (epoch !== profileEpoch) return;
    if (!r.success) throw new Error(r.error || '加载失败');
    state.profile = r.user || state.profile;
    const u = r.user || {};
    $('#pfNickname').value = u.nickname || '';
    $('#pfBio').value = u.bio || '';
    $('#pfEmail').value = u.email || '';
    if (u.avatar) $('#pfAvatar').src = u.avatar;
    else $('#pfAvatar').removeAttribute('src');
    pfMsg('', false);
    $('#profileModal').classList.remove('hidden');
    renderUserTag();
  } catch (e) {
    if (epoch === profileEpoch) toast('加载资料失败：' + e.message, 'err');
  }
}

async function saveProfile() {
  const epoch = profileEpoch;
  const uid = state.userId;
  try {
    const body = {
      nickname: $('#pfNickname').value.trim(),
      bio: $('#pfBio').value.trim(),
      email: $('#pfEmail').value.trim()
    };
    if (pendingAvatar) body.avatar = pendingAvatar;
    const r = await apiJson('/api/profileUpdate', body);
    if (epoch !== profileEpoch || state.userId !== uid) return;
    if (!r.success) throw new Error(r.error || '保存失败');
    profileEpoch++;
    pendingAvatar = null;
    state.profile = r.user || state.profile;
    renderUserTag();
    const avatar = (r.user && r.user.avatar) || '';
    if (avatar) $('#pfAvatar').src = avatar;
    else $('#pfAvatar').removeAttribute('src');
    $('#pfAvatarFile').value = '';
    pfMsg('已保存', false);
  } catch (e) {
    if (epoch !== profileEpoch || state.userId !== uid) return;
    pfMsg(e.message, true);
  }
}

async function changePassword() {
  const epoch = profileEpoch;
  const oldPwd = $('#pfOldPwd').value;
  const newPwd = $('#pfNewPwd').value;
  if (newPwd !== $('#pfNewPwd2').value) {
    pfMsg('两次输入的新密码不一致', true);
    return;
  }
  try {
    const r = await apiJson('/api/changePassword', { oldPassword: oldPwd, newPassword: newPwd });
    if (epoch !== profileEpoch) return;
    if (!r.success) throw new Error(r.error || '修改失败');
    $('#pfOldPwd').value = $('#pfNewPwd').value = $('#pfNewPwd2').value = '';
    pfMsg('密码已修改', false);
  } catch (e) {
    if (epoch === profileEpoch) pfMsg(e.message, true);
  }
}

/** 头像：canvas 居中裁切 256×256 → JPEG dataURL → 随「保存资料」上传 */
const AVATAR_MAX_MB = 10;

function onAvatarFile() {
  const file = $('#pfAvatarFile').files && $('#pfAvatarFile').files[0];
  if (!file) return;
  if (!/^image\/(png|jpeg|webp)$/.test(file.type)) {
    pfMsg('头像仅支持 PNG/JPEG/WebP', true);
    $('#pfAvatarFile').value = '';
    return;
  }
  if (file.size > AVATAR_MAX_MB * 1024 * 1024) {
    pfMsg('头像文件不能超过 ' + AVATAR_MAX_MB + 'MB', true);
    $('#pfAvatarFile').value = '';
    return;
  }
  const epoch = profileEpoch;   // 处理期间关闭/重开/保存都会让本次结果作废
  const reader = new FileReader();
  reader.onerror = () => {
    if (epoch !== profileEpoch) return;   // 先判 epoch 再清空：别误清重开后的新选择
    pfMsg('读取头像失败，请重试', true);
    $('#pfAvatarFile').value = '';
  };
  reader.onload = () => {
    if (epoch !== profileEpoch) return;
    const img = new Image();
    img.onerror = () => {
      if (epoch !== profileEpoch) return;
      pfMsg('图片解析失败，请换一张', true);
      $('#pfAvatarFile').value = '';
    };
    img.onload = () => {
      if (epoch !== profileEpoch) return;
      const canvas = document.createElement('canvas');
      canvas.width = 256;
      canvas.height = 256;
      const ctx = canvas.getContext('2d');
      if (!ctx) { pfMsg('浏览器不支持头像处理', true); $('#pfAvatarFile').value = ''; return; }
      const side = Math.min(img.width, img.height);
      const sx = (img.width - side) / 2;
      const sy = (img.height - side) / 2;
      ctx.drawImage(img, sx, sy, side, side, 0, 0, 256, 256);
      try {
        pendingAvatar = canvas.toDataURL('image/jpeg', 0.85);
      } catch (e) {
        pfMsg('头像处理失败，请换一张', true);
        $('#pfAvatarFile').value = '';
        return;
      }
      $('#pfAvatar').src = pendingAvatar;
      pfMsg('', false);
      $('#pfAvatarFile').value = '';
    };
    img.src = reader.result;
  };
  reader.readAsDataURL(file);
}
