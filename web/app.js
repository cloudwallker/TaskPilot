'use strict';

// The service is authoritative. Browser memory only holds UI preferences and unsent drafts.
const $ = id => document.getElementById(id);
const icons = {
  plus:'M12 5v14M5 12h14',
  close:'M6 6l12 12M18 6 6 18',
  refresh:'M20 11a8 8 0 1 0-2 6M20 5v6h-6',
  help:'M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0M9.4 9a2.65 2.65 0 1 1 4.5 1.9Q12 12 12 13.5M12 17h.01',
  sliders:'M3 7h8m4 0h6M3 17h3m4 0h11M15 7a2 2 0 1 0-4 0 2 2 0 0 0 4 0M10 17a2 2 0 1 0-4 0 2 2 0 0 0 4 0',
  menu:'M3 6h18M3 12h18M3 18h18',
  grid:'M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z',
  send:'M12 20V4m-7 7 7-7 7 7',
  search:'M18 10.5a7.5 7.5 0 1 1-15 0 7.5 7.5 0 0 1 15 0M16 16l5 5',
  inbox:'M3 14l3-10h12l3 10v6H3zM3 14h5l1.5 2h5l1.5-2h5',
  shield:'M12 2 4 5v6c0 5 3 8 8 11 5-3 8-6 8-11V5zM9 12l2 2 4-4',
  beaker:'M9 3h6m-5 0v6l-6 9a2 2 0 0 0 1.8 3h12.4a2 2 0 0 0 1.8-3l-6-9V3M7 14h10',
  task:'M20 15a3 3 0 0 1-3 3H9l-5 3V6a3 3 0 0 1 3-3h10a3 3 0 0 1 3 3z',
  ticket:'M3 5h18v5a2 2 0 0 0 0 4v5H3v-5a2 2 0 0 0 0-4zM15 5v2m0 4v2m0 4v2',
  clock:'M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0M12 7v5l3 2',
  history:'M3 10a9 9 0 1 1 2 8M3 5v5h5M12 7v5l-3 2',
  chart:'M5 19V9m7 10V4m7 15v-6',
  pulse:'M2 12h5l3-8 4 16 3-8h5',
  person:'M16 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0M4 21v-1a6 6 0 0 1 6-6h4a6 6 0 0 1 6 6v1',
  book:'M5 4h11a3 3 0 0 1 3 3v14H7a2 2 0 1 1 0-4h12M5 19V4m4 5h6m-6 4h4',
  calendar:'M4 5h16v16H4zM8 3v4m8-4v4M4 10h16m-12 5h2m4 0h2',
  enter:'M5 12h14m-6-6 6 6-6 6',
  check:'M4 12l5 5L20 6',
  warn:'M12 8v5m0 3h.01M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0'
};
const examples = new Map([
  ['open_ticket',   ['新建工单', '给 IT 建一张 demo-42 工单', 'ticket']],
  ['ticket_status', ['查看进度', '查一下工单进度', 'clock']],
  ['queue_load',    ['队列负载', '有多少请求在排队？', 'chart']],
  ['service_health',['服务健康', '服务运行正常吗？', 'pulse']],
  ['ticket_history',['操作历史', '查看工单的操作历史', 'history']],
  ['on_call',       ['值班人员', '今天谁值班？', 'person']],
  ['release_notes', ['版本更新', '2.1 版更新了什么？', 'book']],
  ['change_window', ['维护窗口', '下次维护安排在几点？', 'calendar']]
]);
const phases = {
  IDLE: ['待命','neutral'], PENDING: ['待确认','amber'], READY: ['待执行','amber'],
  IN_FLIGHT: ['执行中','blue'], UNKNOWN: ['待查证','amber'],
  DONE: ['已完成','green'], CANCELLED: ['已撤销','neutral']
};
const commands = { '/confirm':'确认并提交工单', '/cancel':'撤销提议', '/resume':'继续处理工单' };
const drafts = new Map();
let model = null;
let busy = false;
let planning = false;
let online = false;
let drawer = null;
let previousFocus = null;

function el(tag, cls, value) {
  const node = document.createElement(tag);
  if (cls) node.className = cls;
  if (value != null) node.textContent = value;
  return node;
}
function icon(name) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('viewBox','0 0 24 24');
  svg.setAttribute('aria-hidden','true');
  svg.setAttribute('class','icon');
  const path = document.createElementNS(svg.namespaceURI,'path');
  path.setAttribute('d',icons[name] || icons.grid);
  svg.append(path);
  return svg;
}
document.querySelectorAll('[data-icon]').forEach(node => node.prepend(icon(node.dataset.icon)));
function button(cls, label, action, glyph) {
  const btn = el('button', cls, label);
  btn.type = 'button';
  if (glyph) btn.prepend(icon(glyph));
  btn.addEventListener('click', action);
  return btn;
}
function mark() {
  const logo = document.querySelector('.mark').cloneNode(true);
  logo.setAttribute('aria-hidden','true');
  return logo;
}
function badge(key) {
  const [name,tone] = phases[key] || ['未识别','amber'];
  return el('span', 'badge ' + tone, name);
}
function toolName(name) {
  return examples.get(name)?.[0] || name;
}
function operator() { return model?.role === 'operator'; }
function usesModel() { return model?.engine === 'qwen3:1.7b'; }
function updateEngine() {
  const engine = $('engine');
  const local = usesModel();
  const active = online && model;
  engine.classList.toggle('model', Boolean(active && local));
  engine.classList.toggle('waiting', planning);
  engine.textContent = !active ? (busy ? '连接中' : '连接中断') :
    planning ? (local ? '本地规划中…' : '选择工具中…') :
    local ? '本机 · ' + model.engine : '离线规则';
  const note = local ? '单个只读工具直接查询。写提议与多候选由本机 ' + model.engine + ' 规划，参数由服务复核。已请求模型 ' + model.modelRequests + ' 次。' :
    '按离线规则选用第一个候选工具，不调用语言模型。';
  engine.title = active ? note : '请先连接工作台服务。';
  $('routing').textContent = active ? note : '';
}
function syncControls() {
  const blocked = !online || busy;
  document.querySelectorAll('#newTask, #prompt, #demo, #catalog, [data-role], #taskList button, #examples button, #approval button, #approval input, #quick button, .tool-choice').forEach(b => {
    b.disabled = blocked;
  });
  $('send').disabled = blocked || !$('prompt').value.trim();
  $('refresh').disabled = $('resync').disabled = busy;
  $('composer').setAttribute('aria-busy',String(busy));
  $('connection').textContent = busy ? '正在同步' : online ? '本地服务已连接' : '本地服务未连接';
  $('dot').className = 'dot ' + (busy ? 'working' : online ? 'up' : 'down');
  $('main').setAttribute('aria-busy',String(busy));
  updateEngine();
}
function errorState(message) {
  $('notice').hidden = !message;
  $('errorText').textContent = message;
}
async function request(action, params, opts = {}) {
  if (busy || (!online && action !== 'state')) return;
  busy = true;
  planning = action === 'chat';
  errorState('');
  syncControls();
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), usesModel() ? 100000 : 18000);
  try {
    const config = { signal:controller.signal, cache:'no-store', mode:'same-origin' };
    if (action !== 'state') {
      config.method = 'POST';
      config.headers = {'Content-Type':'application/json'};
      config.body = JSON.stringify(params || {});
    }
    const res = await fetch('/api/' + action, config);
    const data = await res.json();
    if (!res.ok) {
      // A stale task or role is unsafe to act on. Never retry a write automatically.
      if (res.status !== 400) online = false;
      errorState(data.error || '请求未成功，请刷新状态后再检查。');
      return;
    }
    if (!data.task || !Array.isArray(data.history) || !Array.isArray(data.tasks)) throw Error();
    const changed = model?.task !== data.task;
    if (model) drafts.set(model.task, $('prompt').value);
    model = data;
    online = true;
    if (opts.clear) drafts.delete(data.task);
    if (changed || opts.clear) $('prompt').value = drafts.get(data.task) || '';
    render(opts, changed);
    $('announcement').textContent = data.message || '已更新任务 ' + data.task;
  } catch {
    online = false;
    errorState(action === 'state'
      ? '暂时连不上本地工作台。请确认服务正在运行，再刷新状态。'
      : '没有收到服务响应，操作结果未知。请刷新状态核对记录，避免重复提交。');
  } finally {
    clearTimeout(timeout);
    busy = false;
    planning = false;
    syncControls();
    if (online && opts.focus) $('prompt').focus();
  }
}

function sendText(value, options = {}) {
  const text = value.trim();
  if (!text || !model) return;
  request('chat',{task:model.task, text},options);
}
function fitTextarea() {
  const p = $('prompt');
  p.style.height = 'auto';
  p.style.height = Math.min(p.scrollHeight, 138) + 'px';
}
function taskHistory(changed) {
  const items = Array.isArray(model.taskInfo) ? model.taskInfo : model.tasks.map(task => ({task}));
  $('taskCount').textContent = items.length;
  const list = $('taskList');
  const fragment = document.createDocumentFragment();
  for (const item of items) {
    const current = model.task === item.task;
    const title = item.title || item.task;
    const b = button('task', '', () => {
      closeDrawer();
      if (!current) request('task',{task:item.task});
    });
    b.title = title;
    if (current) b.setAttribute('aria-current','page');
    b.append(icon('task'));
    const lines = el('span','task-lines');
    const sub = el('span','task-meta',item.task);
    if (item.state && item.state !== 'IDLE') sub.append(badge(item.state));
    lines.append(el('span','task-title',title),sub);
    b.append(lines);
    fragment.append(b);
  }
  list.replaceChildren(fragment);
  if (changed) list.querySelector('[aria-current]')?.scrollIntoView({block:'nearest'});
}
function renderExamples() {
  const available = [...examples.keys()].filter(key =>
    model.tools.includes(key) && (operator() || key !== 'open_ticket'));
  $('examples').replaceChildren();
  $('quick').replaceChildren();
  const quick = model.entry ? ['ticket_status','ticket_history','service_health','queue_load']
    .filter(name => available.includes(name)) : available.slice(0,4);
  for (const name of available.slice(0,4)) {
    const [label,sample,glyph] = examples.get(name);
    const btn = button('example', '', () => sendText(sample));
    const title = el('span','example-title',label);
    title.prepend(icon(glyph));
    title.append(icon('enter'));
    btn.append(title,el('span','sample',sample));
    btn.title = '发送示例请求';
    $('examples').append(btn);
  }
  for (const name of quick) {
    const [label,sample,glyph] = examples.get(name);
    $('quick').append(button('chip', label, () => sendText(sample),glyph));
  }
  $('demo').hidden = !available.includes('open_ticket');
  $('welcomeIntro').textContent = operator()
    ? '选择示例或输入请求。每次说一件事，创建工单前由你确认。'
    : '只读模式可查进度和历史。切换到操作员即可体验工单审批。';
}

function renderHistory() {
  const fragment = document.createDocumentFragment();
  for (const round of model.history) {
    const card = el('li','turn');
    const raw = String(round.result || '');
    const command = String(round.input || '').split(' ')[0];
    const requestText = commands[command] || round.input;
    const input = el('div','user-line',requestText);
    if (commands[command]) input.prepend(icon('shield'));
    const answer = el('div','answer');
    const body = el('div','answer-text');
    const source = el('div','answer-title','TaskPilot');
    if (round.selected?.length) source.append(el('span','tool-tag', round.selected.map(toolName).join(' / ')));
    body.append(source);
    const query = raw.match(/^(示例|本地)\s*[|｜]\s*(.*)/s);
    body.append(el('p','',round.message || query?.[2] || raw || '请求已处理。'));
    if (query) {
      const local = query[1] === '本地';
      const tag = el('small',local ? 'origin live' : 'origin',
        local ? '当前任务 · 本地记录' : '固定查询样例');
      tag.prepend(icon(local ? 'inbox' : 'beaker'));
      body.append(tag);
    }
    const details = el('details','raw');
    details.append(el('summary','','查看调用记录'));
    const tools = (round.selected || []).join(', ') || '无';
    details.append(el('pre','', '候选工具  ' + tools + '\n工具定义  ' + round.bytes + ' B\n返回内容  ' + raw));
    body.append(details);
    answer.append(mark(),body);
    card.append(input,answer);
    fragment.append(card);
  }
  $('history').replaceChildren(fragment);
}
function renderEntry(preselect) {
  const entry = model.entry;
  const section = $('approval');
  section.replaceChildren();
  section.hidden = !entry;
  if (!entry) return;
  let fields;
  try { fields = JSON.parse(entry.payload); } catch { fields = null; }
  const state = entry.state;
  const pending = state === 'PENDING';
  const uncertain = ['IN_FLIGHT','UNKNOWN'].includes(state);
  const resume = state === 'READY';
  const write = pending || uncertain || resume;
  section.className = 'approval ' + (phases[state]?.[1] || 'neutral');
  const title = el('div','approval-title');
  title.append(icon(uncertain ? 'warn' : 'ticket'), el('strong','','新建模拟工单'), badge(state));
  section.append(title);
  if (fields && typeof fields.subject === 'string' && typeof fields.queue === 'string') {
    const info = el('dl','payload');
    for (const [key, val] of [['队列',fields.queue],['主题',fields.subject],['回执',entry.receipt]]) {
      if (!val) continue;
      const pair = el('div');
      pair.append(el('dt','',key),el('dd','',val));
      info.append(pair);
    }
    section.append(info);
  } else {
    section.append(el('pre','',entry.payload));
  }
  const descriptions = {
    PENDING:'请确认队列和主题与请求一致。提交只写入本地模拟工单库。',
    READY:'此前已获确认，尚待继续执行。继续后将提交这张工单。',
    IN_FLIGHT:'提交正在进行。可查证已有结果，请勿重复发起。',
    UNKNOWN:'提交后未拿到回执。先向模拟工单库核实结果，不重复写入。',
    DONE:'回执已保存。每个任务只创建一张工单。',
    CANCELLED:'已撤销这次提议，未提交工单。'
  };
  section.append(el('p','', descriptions[state] || '请重新获取服务状态。'));
  const actions = el('div','approval-actions');
  const act = (name, extra) => request(name, {task:model.task, id:entry.id, ...extra});
  if (write && !operator()) {
    actions.append(el('span','role-hint','切换到操作员可继续处理这张工单。'));
  } else if (pending || uncertain) {
    const check = el('input');
    check.type = 'checkbox';
    check.checked = pending && !!preselect;
    const label = el('label','fault');
    label.append(check, pending ? '模拟提交后回执丢失' : '模拟查证服务不可用');
    section.append(label);
    if (pending) {
      actions.append(button('secondary','撤销提议',()=>act('cancel')));
      actions.append(button('primary','确认提交',()=>act('confirm',{loseReply:check.checked}),'check'));
    } else {
      actions.append(button('primary','查证回执',()=>act('resume',{canLookup:!check.checked}),'search'));
    }
  } else if (resume) {
    actions.append(button('primary','继续提交',()=>act('resume',{canLookup:true})));
  } else if (state === 'CANCELLED' || state === 'DONE') {
    actions.append(button('secondary','另建任务',()=>request('task',{}, {focus:true}),'plus'));
  }
  section.append(actions);
}

function renderTrace() {
  const permitted = model.tools || [];
  const chosen = model.selected || [];
  $('numTools').textContent = chosen.length + ' / ' + permitted.length;
  const list = $('selected');
  list.replaceChildren();
  if (chosen.length) {
    for (const key of chosen) {
      const item = el('div','tool');
      const meta = el('div');
      meta.append(el('strong','',toolName(key)), el('code','',key));
      item.append(icon(examples.get(key)?.[2]), meta);
      list.append(item);
    }
  } else {
    const control = /^\/(confirm|cancel|resume)\b/.test(model.history.at(-1)?.input || '');
    const text = !model.history.length ? '发送请求后显示候选工具。'
      : control ? '本轮是直接操作，无需选择工具。展开对话中的调用记录可查看之前的选择。'
      : '没有选中工具。请尝试更具体的单个请求。';
    list.append(el('p','',text));
  }
  const bytes = model.bytes || 0;
  const max = model.maxBytes || 640;
  $('used').textContent = bytes + ' / ' + max + ' B';
  $('fill').style.width = Math.min(bytes / max * 100,100) + '%';
  $('limits').textContent = '全量 ' + model.fullBytes + ' B · 每轮上限 ' + (model.maxCount || 2) + ' 个';
  for (const key of ['attempts','lookups','tickets']) $(key).textContent = model[key];
}
function render(options, changed) {
  const empty = !model.history.length && !model.entry;
  $('taskName').textContent = model.task;
  const state = model.entry?.state || 'IDLE';
  const current = badge(state);
  $('taskState').className = current.className;
  $('taskState').textContent = state === 'IDLE' && !empty ? '对话中' : current.textContent;
  $('storage').textContent = model.persistent ? '工单与操作状态保存在本机' : '临时运行 · 关闭服务后清空';
  document.querySelectorAll('[data-role]').forEach(b => b.setAttribute('aria-pressed',String(b.dataset.role === model.role)));
  $('welcome').hidden = !empty;
  $('quick').hidden = empty;
  $('hint').textContent = !operator() ? '只读模式 · 可查询本地记录和固定样例'
    : model.entry ? '每项任务仅一张工单 · 另建工单请新建任务'
    : '建单请写明队列 IT 或 OPS，主题为 demo- 加 1 至 5 位数字';
  $('prompt').placeholder = operator() && !model.entry
    ? '例如「给 OPS 新建一张 demo-88 工单」'
    : '例如「查看当前工单进度」';
  taskHistory(changed);
  renderExamples();
  renderHistory();
  renderEntry(options.demo);
  renderTrace();
  fitTextarea();
  const thread = $('thread');
  thread.scrollTop = empty ? 0 : thread.scrollHeight;
}

function openModal(title, body) {
  $('modalTitle').textContent = title;
  $('modalBody').replaceChildren(body);
  $('modal').showModal();
}
$('catalog').onclick = () => {
  const content = el('div','tool-list');
  content.append(el('p','muted','点击工具填入例句，修改后再发送。工单队列可选 IT 或 OPS，主题用 demo- 加 1 至 5 位数字。'));
  for (const name of model.tools) {
    const option = examples.get(name);
    if (!option || (!operator() && name === 'open_ticket')) continue;
    const [label,sample,glyph] = option;
    const btn = button('tool-choice','',()=>{
      $('modal').close();
      $('prompt').value = sample;
      fitTextarea();
      syncControls();
      $('prompt').focus();
    },glyph);
    const text = el('span');
    const kind = name === 'open_ticket' ? '需确认'
      : ['ticket_history','ticket_status'].includes(name) ? '本地记录' : '固定样例';
    const title = el('b','',label);
    title.append(el('span','kind',kind));
    text.append(title,el('small','',sample));
    btn.append(text,el('code','',name));
    content.append(btn);
  }
  openModal('工具目录',content);
};
$('guide').onclick = () => {
  const content = el('div','guide-text');
  for (const [heading,body] of [
    ['先选择一件事','点击首页示例可直接发送。工具目录会将例句填入输入框。工单进度和操作历史读取当前任务的本地记录，其他查询使用固定样例。只输入虚构信息。'],
    ['写明队列和主题','例如「给 OPS 新建一张 demo-88 工单」。队列选 IT 或 OPS，主题用 demo- 加 1 至 5 位数字。操作员可以发起、撤销或确认工单。切换身份会影响所有任务。'],
    ['本轮工具如何选取', $('routing').textContent || '连接本机服务后，输入框下方会显示工具选择方式。'],
    ['体验回执丢失','新建任务，点击“体验回执丢失与查证”，再确认提交。工单已写入时也可能收不到回复。观察写入次数，然后点击“查证回执”。'],
    ['观察查证失败','查证前勾选“模拟查证服务不可用”即可观察暂停。恢复后再次查证，检查库内工单总数是否不变。每个任务只支持一张工单。']
  ]) {
    content.append(el('h3','',heading),el('p','',body));
  }
  openModal('使用指南',content);
};
$('closeModal').onclick = () => $('modal').close();
function closeDrawer() {
  if (!drawer) return;
  $(drawer).classList.remove('visible');
  $('veil').hidden = true;
  $('openTasks').setAttribute('aria-expanded','false');
  $('openTrace').setAttribute('aria-expanded','false');
  for (const node of document.querySelector('.workspace').children) node.inert = false;
  drawer = null;
  previousFocus?.focus();
}
function showDrawer(id, opener) {
  closeDrawer();
  previousFocus = opener;
  drawer = id;
  for (const node of document.querySelector('.workspace').children) {
    node.inert = node.id !== id && node.id !== 'veil';
  }
  $('veil').hidden = false;
  $(id).classList.add('visible');
  opener.setAttribute('aria-expanded','true');
  $(id).querySelector('.drawer-close').focus();
}
$('openTasks').onclick = e => showDrawer('sidebar',e.currentTarget);
$('openTrace').onclick = e => showDrawer('inspector',e.currentTarget);
$('veil').onclick = closeDrawer;
document.querySelectorAll('[data-close]').forEach(b => b.onclick = closeDrawer);
document.addEventListener('keydown',e => { if (e.key === 'Escape') closeDrawer(); });
window.addEventListener('resize',()=>{
  if (drawer && getComputedStyle($(drawer).querySelector('.drawer-close')).display === 'none') closeDrawer();
});
$('refresh').onclick = $('resync').onclick = () => request('state');
$('newTask').onclick = () => { closeDrawer(); request('task',{}, {focus:true}); };
document.querySelectorAll('[data-role]').forEach(b => b.onclick = () => {
  if (b.dataset.role !== model.role) request('role',{role:b.dataset.role});
});
$('demo').onclick = () => sendText(examples.get('open_ticket')[1],{demo:true});
$('prompt').addEventListener('input',()=>{fitTextarea(); syncControls();});
$('prompt').addEventListener('keydown',e => {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing && e.keyCode !== 229) {
    e.preventDefault();
    if (!$('send').disabled) $('composer').requestSubmit();
  }
});
$('composer').addEventListener('submit',e => {
  e.preventDefault();
  sendText($('prompt').value,{clear:true,focus:true});
});
request('state');
