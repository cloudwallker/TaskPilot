'use strict';

const $ = id => document.getElementById(id);
const icons = {
  logo: 'M3 10 21 3 14 21 10 14 3 10ZM10 14 21 3M5 16 3 18M8 19 6 21',
  plus: 'M5 12h14M12 5v14', close: 'M6 6l12 12M6 18 18 6',
  menu: 'M4 5h16M4 12h16M4 19h16',
  spark: 'M12 3c.6 6.4 3.6 8.2 9 9-6 1-8 3-9 9-1-6-3-8-9-9 6-1 8-3 9-9ZM19 2v4M17 4h4',
  chat: 'M5 4h14a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H9l-5 3V6a2 2 0 0 1 1-2Z',
  ticket: 'M3 5h18v5a2 2 0 0 0 0 4v5H3v-5a2 2 0 0 0 0-4ZM15 5v3m0 3v2m0 3v3',
  activity: 'M2 12h5l4-9 4 18 3-9h4',
  attach: 'M20 11 10 21a5 5 0 0 1-7-7L14 3a4 4 0 0 1 6 6L9 19a2 2 0 0 1-3-3L16 6',
  send: 'M12 20V4m-7 7 7-7 7 7', stop: 'M6 6h12v12H6z',
  refresh: 'M20 11a8 8 0 1 0-2 6M20 5v6h-6',
  resume: 'M3 12a9 9 0 1 0 3-6M3 3v5h5M10 8l6 4-6 4Z',
  pause: 'M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0ZM10 9v6m4-6v6',
  search: 'M18 10a7 7 0 1 1-14 0 7 7 0 1 1 14 0M16 16l5 5',
  paper: 'M5 3h10l4 4v14H5zM14 3v5h5M8 12h8M8 16h6',
  book: 'M4 4h13a2 2 0 0 1 2 2v14H7a3 3 0 0 1-3-3zM4 17a3 3 0 0 1 3-3h12M9 4v6l2-1 2 1V4',
  table: 'M3 4h18v16H3zM3 9h18M3 14h18M10 9v11',
  math: 'M5 3h14v18H5zM8 7h8M9 12h.2M12 12h.2M15 12h.2M9 16h.2M12 16h.2M15 16h.2',
  time: 'M21 12A9 9 0 1 1 3 12a9 9 0 0 1 18 0ZM12 6v6l4 3'
};
const toolInfo = {
  search_docs: ['资料检索','search','星桥 计算资源价格'],
  read_doc: ['段落阅读','paper','请读取 D1.1 段落并概括要点。'],
  list_docs: ['资料目录','book','列出资料'],
  calculate: ['计算器','math','计算 (129 + 47) × 0.85'],
  current_time: ['时区时间','time','时间 Asia/Shanghai'],
  table_stats: ['表格统计','table','D3|hours']
};
let state = null, thread = '', historyRows = [], creating = false, selected = '';
const streams=new Map(), sending=new Set(), stopping=new Set();
const outbox=new Map(), fallback=new Set(), recovered=new Set();
const drafts = new Map();
const element = (tag, className, text) => {
  const n = document.createElement(tag);
  if (className) n.className = className;
  if (text != null) n.textContent = text;
  return n;
};
function icon(name) {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox','0 0 24 24');
  svg.setAttribute('aria-hidden','true');
  const path = document.createElementNS(ns,'path');
  path.setAttribute('d',icons[name]);
  svg.append(path);
  return svg;
}
function glyph(name,style='glyph') {
  const i = element('i',style);
  i.append(icon(name));
  return i;
}
document.querySelectorAll('[data-icon]').forEach(n => n.prepend(icon(n.dataset.icon)));
function button(cls, text, action) {
  const b=element('button',cls,text);
  b.type='button';
  b.addEventListener('click',action);
  return b;
}
function notice(text='') {
  $('notice').textContent=text;
  $('notice').hidden=!text;
}
function showError(error) { notice(error.message || '无法连接本机，请刷新。'); }
function openSide(name) {
  for (const panel of ['nav','inspector']) $(panel).classList.toggle('open',name===panel);
  $('scrim').hidden=!name;
}
function closeSide() { openSide(''); }
$('navToggle').onclick=()=>openSide('nav');
$('traceToggle').onclick=()=>openSide('inspector');
$('scrim').onclick=closeSide;
document.querySelectorAll('[data-dismiss]').forEach(n=>n.onclick=closeSide);
document.querySelectorAll('[data-close]').forEach(n=>n.onclick=()=>$(n.dataset.close).close());
document.addEventListener('keydown',e=>{ if(e.key==='Escape' && !document.querySelector('dialog[open]')) closeSide(); });
window.addEventListener('resize',closeSide);
function modelOn() {return $('mode').value==='model';}
function pending(row) {
  return ['QUEUED','RUNNING'].includes(row.result.status);
}
function controls() {
  const offline=!state || !thread;
  ['newChat','addDoc','attach','mode','compose'].forEach(id=>$(id).disabled=offline);
  $('newChat').disabled=offline || creating;
  const count=historyRows.filter(pending).length;
  const full=state && count>=state.limits.perThread;
  $('go').disabled=offline || full || outbox.has(thread) || !$('compose').value.trim();
  $('messages').querySelectorAll('.resume-run').forEach(b=>b.disabled=offline || full || outbox.has(thread));
  $('counter').textContent=$('compose').value.length+' / 2048';
  $('bottomHint').textContent=outbox.has(thread)?(sending.has(thread)?'正在核对请求，请稍候…':'请先核对上次请求的接单结果'):
    full?'本对话已满，可切换到其他对话继续':
    count?'新请求会排在本对话的上一轮之后':modelOn()?'模型运行在本机 · 请核对重要信息':'工具模式 · 可直接输入算式或检索词';
}
function fill(value) {
  closeSide();
  $('compose').value=value;
  $('compose').dispatchEvent(new Event('input'));
  $('compose').focus();
}
$('compose').addEventListener('input',()=>{
  const area=$('compose');
  area.style.height='';
  if(area.scrollHeight>area.clientHeight) area.style.height=Math.min(area.scrollHeight,156)+'px';
  controls();
});
$('compose').addEventListener('keydown',e=>{
  if(e.key==='Enter' && !e.shiftKey && !e.isComposing) {
    e.preventDefault();
    if(!$('go').disabled) $('chat').requestSubmit();
  }
});
async function api(path,data,signal) {
  const opts=data===undefined?{}:{method:'POST',body:JSON.stringify(data),headers:{'Content-Type':'application/json'}};
  const r=await fetch('/api/agent/'+path,{...opts,cache:'no-store',redirect:'error',signal});
  if(!r.ok) {
    const problem=await r.json().catch(()=>null);
    const error=new Error(problem?.error || '本机服务出现错误');
    error.status=r.status;
    throw error;
  }
  return path==='events'?r:r.json();
}
function suggestions() {
  const smart=modelOn();
  $('welcomeText').textContent=smart?'从检索资料到分析数据，查看每一步的来源和结果。':'本地工具可以检索、计算和统计。开启模型后可连续调用工具。';
  const cards=smart?[
    ['search','跨资料计算','查单价和用量，计算本月费用','请检索资料，星桥项目本月的计算费用是多少？需要用计算器，标注两处来源。'],
    ['table','分析表格','找出各组工时的合计和均值','请用表格统计工具分析 D3 的 hours 列，告诉我合计和均值，标明来源。'],
    ['paper','起草周报','把运行报告写成一封简报','查找星桥项目本月运行报告，写一封简短的项目简报，注明资料来源。']
  ]:[
    ['search','检索资料','查找星桥项目的计价方式','星桥 计算资源价格'],
    ['table','分析表格','汇总各组工时并计算平均值','D3|hours'],
    ['math','数值计算','试算折扣后的总价','计算 (129 + 47) × 0.85']
  ];
  $('suggestions').replaceChildren();
  for(const [symbol,title,hint,prompt] of cards) {
    const b=button('suggestion','',()=>fill(prompt));
    b.append(glyph(symbol),element('strong','',title),element('span','',hint));
    b.title='填入示例请求';
    $('suggestions').append(b);
  }
  controls();
}
function renderNav() {
  $('connection').textContent=state.persistent?'本机已连接 · 自动保存':'临时会话 · 退出后清空';
  $('connection').className='';
  $('threadCount').textContent=state.threads.length;
  $('docCount').textContent=state.documents.length;
  const active=new Map(state.activeRuns.map(r=>[r.id,r]));
  for(const row of streams.values()) {
    if(pending(row)) active.set(row.id,{thread:row.thread,status:row.result.status});
    else active.delete(row.id);
  }
  const running=[...active.values()].filter(r=>r.status!=='QUEUED').length;
  $('load').hidden=!active.size;
  $('load').textContent='执行槽位 '+running+' / '+state.limits.parallelism+'  ·  排队 '+(active.size-running);
  $('threads').replaceChildren(...state.threads.map(t=>{
    const b=button('item'+(thread===t.id?' active':''),'',()=>switchTo(t.id).catch(showError));
    b.title=t.title;
    b.setAttribute('aria-current',String(thread===t.id));
    b.append(icon('chat'),element('span','',t.title));
    const runs=[...active.values()].filter(r=>r.thread===t.id);
    if(runs.length) {
      const label=runs.some(r=>r.status==='RUNNING')?'运行中':runs[0].status==='STOPPING'?'停止中':'排队中';
      b.append(element('small','run-count',label+(runs.length>1?' +1':'')));
    } else if(outbox.has(t.id)) b.append(element('small','run-count','待核对'));
    return b;
  }));
  $('documents').replaceChildren(...state.documents.map(d=>{
    const b=button('item','',()=>openDocument(d.id).catch(showError));
    b.append(element('em','',d.id),element('span','',d.title));
    b.title=d.title+' · '+d.length+' 个字符';
    return b;
  }));
  $('toolCount').textContent=Object.keys(state.tools).length;
  $('tools').replaceChildren(...Object.entries(state.tools).map(([name,description])=>{
    const [title,symbol,sample]=toolInfo[name]||[name,'spark',description];
    const b=button('','',()=>{
      if(!modelOn() && name==='read_doc') openDocument('D1').catch(showError);
      else fill(sample);
    });
    const copy=element('div');
    b.title=description;
    copy.append(element('strong','',title),element('code','',name));
    b.append(glyph(symbol),copy);
    return b;
  }));
  $('limits').textContent='每轮最多 '+state.maxSteps+' 次工具调用。资料在本机对话间共享，只读工具不会写入工单。';
}
function trace(turn) {
  const {result,waitMs,resumedFrom,reusedSteps}=turn || {};
  const panel=$('trace');
  panel.replaceChildren();
  if(!result) {
    panel.append(element('span','status','就绪'),element('h3','','等待第一条请求'),
      element('p','','运行后可查看工具参数、执行结果、模型调用次数和用时。'));
    return;
  }
  const stateLabels={DONE:'已完成',QUEUED:'排队中',RUNNING:'运行中',CANCELLED:'已停止',INTERRUPTED:'已中断',
    MODEL_UNAVAILABLE:'模型不可用',REPEATED:'重复调用',LIMIT:'达到步数上限',UNGROUNDED:'来源待核对',TIMEOUT:'执行超时',ERROR:'运行异常'};
  const ok=['DONE','RUNNING','QUEUED'].includes(result.status);
  panel.append(element('span','status'+(ok?'':' warn'),stateLabels[result.status]||'未完成'));
  if(resumedFrom) {
    panel.append(element('p','lineage','接续 '+shortId(resumedFrom)+' · 复用 '+reusedSteps+' 步'));
    panel.append(element('p','','以下统计含原任务已保存的用量。'));
  }
  if(result.status==='QUEUED') {
    panel.append(element('p','queue-note','同一对话按提交顺序执行。等待时可以切换对话，查看其他结果。'));
    return;
  }
  if(waitMs!=null) panel.append(element('p','queue-note','开始前等待 '+waitMs+' ms'));
  const metrics=element('dl');
  const count=result.steps.length;
  for (const [name,value] of [['工具调用',count+' 次'],['执行用时',result.elapsedMs==null?'…':(result.elapsedMs/1000).toFixed(2)+' s'],
    ['模型请求',result.modelCalls==null?'…':result.modelCalls+' 次'],['输入 / 输出词元',result.inputTokens==null?'…':result.inputTokens+' / '+result.outputTokens]]) {
    const pair=element('div'); pair.append(element('dt','',name),element('dd','',value)); metrics.append(pair);
  }
  panel.append(metrics);
  result.steps.forEach(step=>{
    const row=element('details');
    const summary=element('summary');
    if(step.number<=reusedSteps) summary.append(element('span','reused','复用'));
    summary.append(element('span','',step.number+'. '+step.tool),document.createTextNode(step.ok?'  ·  '+step.elapsedMs+' ms':'  ·  失败'));
    row.append(summary,element('pre','','输入\n'+(step.input||'（空）')+'\n\n结果\n'+step.output));
    row.open=step.tool==='calculate' || !step.ok;
    panel.append(row);
  });
}
function shortId(id) { return '#'+id.slice(0,8); }
function relatedTurn(id,label) {
  const text=label+' '+shortId(id);
  if(!historyRows.some(row=>row.id===id)) return element('span','relation',text);
  const link=button('relation',text,()=>{
    const target=document.getElementById('run-'+id);
    target?.focus({preventScroll:true});
    target?.scrollIntoView({block:'center'});
  });
  link.title='跳转到对应轮次';
  return link;
}
function interrupted(row) {
  const card=element('div','recovery'+(row.resumedBy?' linked':''));
  const title=element('div','answer');
  title.append(icon('pause'),document.createTextNode('运行中断 · 已保存 '+row.result.steps.length+' 步'));
  card.append(title);
  if(row.resumedBy) {
    card.append(element('p','','已从这里继续，原记录保留。'),relatedTurn(row.resumedBy,'查看后续'));
  } else if(row.resumable) {
    card.append(element('p','','已暂停。确认后沿用当时的对话和资料，已保存的步骤不会重复执行。'));
    const next=button('primary resume-run','从这里继续',()=>askToResume(row));
    next.prepend(icon('resume'));
    next.disabled=outbox.has(thread) || historyRows.filter(pending).length>=state.limits.perThread;
    card.append(next);
  } else {
    card.append(element('p','no-snapshot',row.resumeHint || '没有可用的运行快照。可重新编辑问题后发起新任务。'));
  }
  return card;
}
let resumeTarget=null;
function askToResume(row) {
  resumeTarget={thread,row};
  $('resumeQuestion').textContent=row.question;
  const steps=row.result.steps;
  $('resumeSteps').replaceChildren(element('strong','',steps.length?'复用已保存的 '+steps.length+' 步':'尚未保存工具步骤'));
  for(const step of steps) {
    const line=element('p');
    const name=Object.hasOwn(toolInfo,step.tool)?toolInfo[step.tool][0]:'工具';
    line.append(element('span','',step.number+'. '+name),element('code','',step.tool),
      element('small',step.ok?'reused':'no-snapshot',step.ok?'已完成':'已记录失败'));
    $('resumeSteps').append(line);
  }
  $('confirmResume').disabled=false;
  $('resumeDialog').showModal();
}
$('resumeDialog').addEventListener('close',()=>{resumeTarget=null;});
$('confirmResume').onclick=()=>{
  const target=resumeTarget;
  $('confirmResume').disabled=true;
  $('resumeDialog').close();
  if(!target || target.thread!==thread || outbox.has(thread)) return;
  const row=historyRows.find(r=>r.id===target.row.id);
  if(!row?.resumable || row.resumedBy) {
    notice('该轮次已变更，请查看最新进度。');
    return;
  }
  submit({thread,requestId:crypto.randomUUID(),path:'resume',id:row.id,question:row.question});
};
function renderConversation(preserveScroll=false) {
  const feed=$('feed'), top=feed.scrollTop;
  const follow=!preserveScroll || feed.scrollHeight-feed.clientHeight-top<24;
  $('messages').replaceChildren();
  $('welcome').hidden=historyRows.length>0;
  for(const row of historyRows) {
    const r=row.result;
    const turn=element('article','turn');
    turn.id='run-'+row.id;
    turn.tabIndex=-1;
    const author=element('div','author');
    author.append(glyph('logo','mark'),document.createTextNode('TaskPilot'),element('small','',row.mode==='tools'?'本地工具':row.mode));
    turn.append(element('div','question',row.question),author);
    if(row.resumedFrom) {
      const origin=element('div','origin');
      origin.append(icon('resume'),relatedTurn(row.resumedFrom,'接续自'),element('span','reused','复用 '+row.reusedSteps+' 步'));
      turn.append(origin);
    }
    if(pending(row)) {
      const last=r.steps.at(-1);
      const queued=r.status==='QUEUED';
      const status=element('div','pending',queued?'等待执行…':last?'已完成 '+last.tool+'，正在继续…':'正在处理请求…');
      if(row.reconnecting) status.append(element('span','sync-tag','正在重连 · 已收 '+row.lastSeq+' 条事件'));
      else if(fallback.has(row.id)) status.append(element('span','sync-tag','正在核对历史'));
      const current=thread;
      const stop=button('cancel-run',queued?'取消排队':'停止',()=>cancelRun(current,row.id));
      if(!$('stop'))stop.id='stop';
      stop.disabled=stopping.has(row.id);
      status.append(stop);
      turn.append(status);
    } else {
      turn.append(r.status==='INTERRUPTED'?interrupted(row):element('div','answer',r.answer));
      const links=element('div','sources');
      const refs=new Map((r.references?.length?r.references:r.steps.flatMap(s=>s.sources)).map(s=>[s.ref,s]));
      for (const source of refs.values()) {
        links.append(button('source-link',source.ref+'  '+source.title,()=>showSource(source)));
      }
      if(refs.size) turn.append(links);
      const meta=element('div','turn-meta');
      const count=row.resumedFrom?'本轮新增 '+Math.max(0,r.steps.length-row.reusedSteps)+' 步':r.steps.length+' 次工具调用';
      meta.append(button('',count+' · 查看详情',()=>{
        trace(row);
        if(matchMedia('(max-width:1040px)').matches) openSide('inspector');
        document.querySelector('.trace-scroll').scrollTop=0;
      }));
      if(recovered.has(row.id)) meta.prepend(element('span','sync-tag','已找回原任务'));
      if(r.status==='DONE') {
        meta.append(button('','保存为资料',()=>newDoc(row.question,r.answer)),
          button('','复制回答',async e=>{
            try{await navigator.clipboard.writeText(r.answer);e.target.textContent='已复制';}
            catch {notice('无法访问剪贴板，请直接选择回答文字。');}
          }));
      } else meta.append(button('','重新编辑',()=>fill(row.question)));
      turn.append(meta);
    }
    $('messages').append(turn);
  }
  const latest=historyRows.at(-1);
  trace(latest);
  feed.scrollTop=follow?feed.scrollHeight:top;
}
let switchId=0, syncId=0, poll;
function watch(row) {
  if(document.hidden || row.thread!==thread || !row.requestId || !pending(row) ||
     fallback.has(row.id) || streams.has(row.id)) return;
  streams.set(row.id,row);
  // Several tabs sharing one HTTP/1.1 origin could otherwise occupy every
  // browser connection with duplicate readers, including the cancellation slot.
  if(!navigator.locks) { follow(row); return; }
  navigator.locks.request('taskpilot.events.'+row.id,{ifAvailable:true},lock=>{
    if(streams.get(row.id)!==row) return;
    if(lock) return follow(row);
    // Another tab is reading. Reload its committed cursor before trying
    // again, so we can take over if it closes or switches conversations.
    stopWatching(row);
    schedulePoll();
  }).catch(()=>useHistory(row));
}
function stopWatching(row) {
  if(streams.get(row.id)!==row) return;
  streams.delete(row.id);
  row.controller?.abort();
}
function releaseReaders() {
  clearTimeout(poll);
  for(const row of streams.values()) stopWatching(row);
}
function useHistory(row) {
  if(streams.get(row.id)!==row) return;
  stopWatching(row);
  row.reconnecting=false;
  fallback.add(row.id);
  if(thread===row.thread) renderConversation(true);
  syncState(true).catch(schedulePoll);
}
function mergeRows(rows,id) {
  const result=rows.map(row=>{
    row.thread=id;
    const live=streams.get(row.id);
    // A committed terminal snapshot wins even if a previous reader is still reconnecting.
    if(!pending(row)) {
      if(live) stopWatching(live);
      fallback.delete(row.id);
      return row;
    }
    if(live) return live;
    watch(row);
    return row;
  });
  for(const live of streams.values()) {
    if(live.thread===id && !result.includes(live)) result.push(live);
  }
  return result;
}
async function switchTo(next) {
  const version=++switchId;
  const rows=await api('history',{thread:next});
  if(version!==switchId) return;
  if(thread) drafts.set(thread,$('compose').value);
  if(thread!==next) releaseReaders();
  thread=next;
  historyRows=mergeRows(rows,thread);
  saveSession('taskpilot.thread',thread);
  closeSide(); notice(); renderNav();renderConversation();renderOutbox();
  fill(drafts.get(thread)||'');
  if(!matchMedia('(min-width:761px)').matches) $('compose').blur();
  schedulePoll();
  if(outbox.has(thread)) reconcile(outbox.get(thread));
}
// Keep legacy runs and clients without an available stream slot in sync.
function schedulePoll() {
  clearTimeout(poll);
  if(document.hidden) return;
  if(state.activeRuns.some(r=>!streams.has(r.id)) ||
      historyRows.some(row=>pending(row) && !streams.has(row.id))) {
    poll=setTimeout(()=>syncState(true).catch(()=>{
      $('connection').className='down';
      $('connection').textContent='正在恢复连接';
      poll=setTimeout(schedulePoll,4000);
    }),1200);
  }
}
async function syncState(includeHistory=false) {
  const version=++syncId, current=thread, view=switchId;
  const snapshot=await api('state');
  const rows=includeHistory && current?await api('history',{thread:current}):null;
  if(version!==syncId) return;
  const navChanged=JSON.stringify(state)!==JSON.stringify(snapshot);
  state=snapshot;
  if(rows && current===thread && view===switchId) {
    const next=mergeRows(rows,current);
    // Committed turns are immutable. Do not reset the selected trace, scroll
    // position or copy controls when a focus notification changes nothing.
    const changed=next.length!==historyRows.length || next.some((row,i)=>{
      const old=historyRows[i];
      return row.id!==old.id || row.result.status!==old.result.status ||
        row.result.steps.length!==old.result.steps.length || row.waitMs!==old.waitMs ||
        row.resumedBy!==old.resumedBy || row.resumable!==old.resumable || row.resumeHint!==old.resumeHint;
    });
    historyRows=next;
    if(changed) renderConversation(true);
  }
  if(navChanged || $('connection').className==='down') renderNav();
  controls(); schedulePoll();
}
// Notify peers without sharing prompts. Only user-driven changes announce
// updates, so a state read can never trigger another window's refresh.
const peers=typeof BroadcastChannel==='function'?new BroadcastChannel('taskpilot.conversations'):null;
let wakeTimer;
function wake() {
  if(!thread || document.hidden || wakeTimer) return;
  wakeTimer=setTimeout(()=>{
    wakeTimer=null;
    syncState(true).catch(showError);
    if(outbox.has(thread)) reconcile(outbox.get(thread));
  },50);
}
peers?.addEventListener('message',wake);
window.addEventListener('focus',wake);
window.addEventListener('online',wake);
document.addEventListener('visibilitychange',()=>document.hidden?releaseReaders():wake());
window.addEventListener('pagehide',releaseReaders);
window.addEventListener('pageshow',event=>{ if(event.persisted) wake(); });
async function refresh(next) {
  const oldMode=state?$('mode').value:null;
  const view=switchId;
  await syncState();
  if(view!==switchId || !state) return;
  $('mode').replaceChildren(new Option('本地工具','tools'));
  if(state.model) $('mode').append(new Option(state.model,'model'));
  $('mode').value=state.model && oldMode!=='tools'?'model':'tools';
  suggestions();
  const previous=next || thread || loadSession('taskpilot.thread');
  await switchTo(state.threads.some(t=>t.id===previous)?previous:state.threads[0].id);
}
$('refresh').onclick=()=>refresh().catch(showError);
$('newChat').onclick=async()=>{
  if(creating) return;
  try {
    if(!historyRows.length && !sending.has(thread)){closeSide(); $('compose').focus(); return;}
    creating=true;
    controls();
    const created=(await api('new',{})).id;
    peers?.postMessage('changed');
    await switchTo(created);
    await syncState();
  } catch(e){showError(e);} finally{creating=false;controls();}
};
$('mode').onchange=suggestions;
function newDoc(title='',text='') {
  closeSide(); $('docForm').reset();
  $('docTitle').value=title.replace(/\s+/g,' ').slice(0,90);
  $('docBody').value=text;
  $('docHint').textContent='资料在当前工作台的对话间共享。仅导入可在本机处理的内容。';
  $('docDialog').showModal();
}
$('attach').onclick=$('addDoc').onclick=()=>newDoc();
$('import').onchange=async e=>{
  const file=e.target.files?.[0];
  if(!file) return;
  try {
    if(!/\.(csv|txt|md)$/i.test(file.name)||file.size>128000) throw new Error('请选择不超过 128 KB 的文本文件。');
    const text=new TextDecoder('utf-8',{fatal:true}).decode(await file.arrayBuffer());
    if(!text.trim() || text.length>32000 || text.includes('\0')) throw new Error('正文限 1 到 32000 个字符。');
    $('docTitle').value=file.name.slice(0,90);
    $('docBody').value=text;
    $('docHint').textContent='已读取 '+text.length+' 个字符。确认后加入资料库。';
  } catch(error) {$('docHint').textContent=error.message;}
};
$('docForm').onsubmit=async e=>{
  e.preventDefault();
  $('saveDoc').disabled=true;
  try {
    const d=await api('add',{title:$('docTitle').value,text:$('docBody').value});
    peers?.postMessage('changed');
    await syncState();
    $('docDialog').close();
    $('documents').scrollTop=$('documents').scrollHeight;
    $('compose').placeholder='已加入 '+d.id+' · '+d.title+'，请提问…';
  } catch(err){$('docHint').textContent=err.message;}
  finally{$('saveDoc').disabled=false;}
};
function showSource(source) {
  closeSide();
  selected=source.ref || source.id;
  $('sourceHeading').textContent=selected+'  '+source.title;
  $('sourceBody').textContent=source.text;
  $('sourceDialog').showModal();
  $('sourceBody').scrollTop=0;
}
async function openDocument(id){showSource(await api('read',{id}));}
$('askSource').onclick=()=>{
  $('sourceDialog').close();
  const doc=state.documents.find(d=>d.id===selected.split('.')[0]);
  fill(modelOn()?'请根据 '+selected+' 的资料，':doc?.title || selected);
};
async function cancelRun(current,id) {
  if(stopping.has(id))return;
  stopping.add(id);
  if(current===thread) renderConversation();
  try {
    await api('cancel',{thread:current,id});
    peers?.postMessage('changed');
    await syncState(true);
  } catch(error) {
    if(current===thread) showError(error);
  } finally {
    stopping.delete(id);
    if(current===thread) renderConversation();
  }
}
// Each reader owns its cursor. A partial frame, gap or foreign run cannot advance it.
function applyPacket(row,frame) {
  const fields={};
  for(const line of frame.split('\n')) {
    if(line.startsWith(':')) continue;
    const at=line.indexOf(':');
    if(at>0) fields[line.slice(0,at)]=line.slice(at+1).trimStart();
  }
  if(!fields.data) return;
  const {event,value,id,thread:owner,seq}=JSON.parse(fields.data);
  if(id!==row.id || owner!==row.thread || !Number.isSafeInteger(seq) || seq!==row.lastSeq+1 ||
     fields.event!==event || fields.id!==String(seq)) throw new Error('任务事件或顺序不匹配');
  switch(event) {
    case 'start':
      if(seq!==1 || value.id!==id || value.thread!==owner) throw new Error('任务编号不匹配');
      break;
    case 'running':
      if(seq!==2 || !Number.isSafeInteger(value.waitMs) || value.waitMs<0) throw new Error('执行状态不匹配');
      // A queued continuation already carries the parent's prefix in history.
      // Its first running frame is followed by the same prefix as step events.
      row.result.steps=[];
      row.result.status='RUNNING';
      row.waitMs=value.waitMs;
      break;
    case 'step':
      if(row.result.status!=='RUNNING' || value.number!==row.result.steps.length+1 ||
         !Array.isArray(value.sources)) throw new Error('步骤顺序不匹配');
      row.result.steps.push(value);
      break;
    case 'finish':
      if(!Array.isArray(value.steps) || typeof value.answer!=='string' ||
         !value.status || ['QUEUED','RUNNING'].includes(value.status)) throw new Error('终态无效');
      row.result=value;
      break;
    default: throw new Error('未知事件');
  }
  if(row.reconnecting) recovered.add(row.id);
  row.reconnecting=false;
  row.lastSeq=seq;
  if(thread===owner) {
    renderConversation();
    controls();
  }
  if(event!=='step') renderNav();
}
async function consume(response,row,heartbeat) {
  const reader=response.body.pipeThrough(new TextDecoderStream('utf-8',{fatal:true})).getReader();
  let buffer='';
  try {
    while(pending(row) && streams.get(row.id)===row) {
      const {done,value}=await reader.read();
      if(done) break;
      heartbeat();
      buffer=(buffer+value).replaceAll('\r\n','\n');
      let end;
      while((end=buffer.indexOf('\n\n'))>=0 && streams.get(row.id)===row && pending(row)) {
        applyPacket(row,buffer.slice(0,end));
        buffer=buffer.slice(end+2);
      }
    }
  } finally {
    await reader.cancel().catch(()=>{});
  }
}
async function follow(row) {
  const pauses=[250,750,1500];
  for(let failures=0;streams.get(row.id)===row;) {
    const after=row.lastSeq;
    row.controller=new AbortController();
    // The server emits a comment every 8 s. Even a half-open connection
    // without a TCP error must eventually reconnect from its last full frame.
    let idle;
    const heartbeat=()=>{
      clearTimeout(idle);
      idle=setTimeout(()=>row.controller.abort(),25000);
    };
    heartbeat();
    try {
      const response=await api('events',{thread:row.thread,id:row.id,after},row.controller.signal);
      await consume(response,row,heartbeat);
    } catch(error) {
      if(error.status===404 || error.status===409) failures=pauses.length;
    } finally {
      clearTimeout(idle);
    }
    if(streams.get(row.id)!==row) return;
    if(!pending(row)) break;
    if(row.lastSeq>after) failures=0;
    if(failures===pauses.length) return useHistory(row);
    row.reconnecting=true;
    if(thread===row.thread) renderConversation(true);
    await new Promise(resolve=>setTimeout(resolve,pauses[failures++]));
  }
  if(streams.get(row.id)!==row) return;
  stopWatching(row);
  if(thread===row.thread) renderConversation(true);
  if(!pending(row)) peers?.postMessage('changed');
  syncState(true).catch(schedulePoll);
}
window.addEventListener('offline',()=>{
  for(const row of streams.values()) row.controller?.abort();
});

// Persist only IDs, never prompts, document contents, results or model settings.
// The full intent lives in this tab's memory only, for an explicit same-key retry.
const receiptKey='taskpilot.outbox';
function loadSession(key) {
  try { return sessionStorage.getItem(key); } catch { return null; }
}
function saveSession(key,value) {
  try {
    if(value===null) sessionStorage.removeItem(key);
    else sessionStorage.setItem(key,value);
  } catch { /* in-memory recovery is still available */ }
}
function restoreOutbox() {
  try {
    const valid=s=>typeof s==='string' && /^[a-zA-Z0-9_-]{1,80}$/.test(s);
    for(const {thread,requestId} of JSON.parse(loadSession(receiptKey)||'[]')) {
      if(valid(thread) && valid(requestId)) outbox.set(thread,{thread,requestId});
    }
  } catch { saveSession(receiptKey,null); }
}
function persistOutbox() {
  const entries=Array.from(outbox.values(),({thread,requestId})=>({thread,requestId}));
  saveSession(receiptKey,entries.length?JSON.stringify(entries):null);
}
function renderOutbox() {
  const panel=$('outbox'),intent=outbox.get(thread);
  panel.replaceChildren();
  panel.hidden=!intent || (!intent.uncertain && sending.has(thread));
  if(panel.hidden) return;
  const busy=sending.has(thread);
  panel.append(element('p','',busy?'正在按原编号核对是否已接单…':
    (intent.message || '上次请求的接单结果未知。')+' 编号 '+shortId(intent.requestId)));
  if(busy) return;
  if(!intent.path) panel.append(element('p','','刷新后只保留请求编号，无法直接重发。'));
  panel.append(button('','核对接单',()=>reconcile(intent)));
  if(intent.path) panel.append(button('','原编号重试',()=>submit(intent)));
  panel.append(button('','放弃核对',()=>{
    if(confirm('服务可能已接单。放弃核对不会取消任务，再次发送可能重复执行。确定放弃核对？')) {
      clearIntent(intent);
      syncState(true).catch(showError);
    }
  }));
}
function clearIntent(intent) {
  if(outbox.get(intent.thread)!==intent) return;
  outbox.delete(intent.thread);
  persistOutbox();
  renderNav();renderOutbox();controls();
}
function accepted(intent,receipt) {
  const owner=intent.thread;
  if(!receipt?.id || receipt.thread!==owner || receipt.requestId!==intent.requestId ||
     (intent.path==='resume' && receipt.resumedFrom!==intent.id) ||
     (intent.path==='submit' && receipt.resumedFrom)) throw new Error('请求编号不匹配');
  if(intent.uncertain || receipt.replayed) recovered.add(receipt.id);
  const existing=thread===owner && historyRows.some(row=>row.id===receipt.id);
  if(intent.path && !existing && !streams.has(receipt.id)) {
    const row={...receipt,question:intent.question,lastSeq:0,result:{status:'QUEUED',steps:[]}};
    watch(row);
    if(thread===owner) {
      const parent=historyRows.find(item=>item.id===receipt.resumedFrom);
      if(parent) { parent.resumedBy=receipt.id; parent.resumable=false; }
      historyRows.push(row);
    }
  }
  const t=state.threads.find(t=>t.id===owner);
  if(t && !t.count && intent.question) { t.title=intent.question; t.count=1; }
  clearIntent(intent);
  if(thread===owner) renderConversation();
  peers?.postMessage('changed');
  // Include earlier turns submitted by other clients in canonical order.
  syncState(true).catch(schedulePoll);
}
async function lookup(intent) {
  intent.uncertain=true;
  renderOutbox();
  try {
    const {thread,requestId}=intent;
    accepted(intent,await api('lookup',{thread,requestId},AbortSignal.timeout(8000)));
  } catch(error) {
    intent.message=error.status===404?'暂未查到原请求，请稍后核对。':'接单结果未知，请恢复连接后核对。';
  }
}
function settled(intent) {
  sending.delete(intent.thread);
  renderOutbox(); controls();
}
async function reconcile(intent) {
  if(sending.has(intent.thread) || outbox.get(intent.thread)!==intent) return;
  sending.add(intent.thread);
  try { await lookup(intent); } finally { settled(intent); }
}
async function submit(intent) {
  const {thread:owner,path,requestId,question,model,id}=intent;
  if(sending.has(owner) || (outbox.has(owner) && outbox.get(owner)!==intent)) return;
  sending.add(owner);
  outbox.set(owner,intent);
  persistOutbox();
  notice(); controls();renderOutbox();
  const body=path==='resume'?{thread:owner,id,requestId}:{thread:owner,question,model,requestId};
  try {
    accepted(intent,await api(path,body,AbortSignal.timeout(15000)));
  } catch(error) {
    if(error.status>=400 && error.status<500) {
      clearIntent(intent);
      if(thread===owner) {
        if(path==='submit' && !$('compose').value) fill(question);
        showError(error);
      } else if(path==='submit' && !drafts.get(owner)) drafts.set(owner,question);
      syncState(true).catch(schedulePoll);
    } else await lookup(intent);
  } finally { settled(intent); }
}
$('chat').onsubmit=e=>{
  e.preventDefault();
  const question=$('compose').value.trim();
  if(!question || !thread || $('go').disabled)return;
  const intent={path:'submit',thread,question,model:modelOn(),requestId:crypto.randomUUID()};
  $('compose').value=''; $('compose').style.height='';
  submit(intent);
};
restoreOutbox();
refresh().catch(error=>{
  $('connection').className='down';
  $('connection').textContent='连接失败';
  showError(error);
});
