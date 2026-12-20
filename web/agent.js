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
  $('go').disabled=offline || full || sending.has(thread) || !$('compose').value.trim();
  $('counter').textContent=$('compose').value.length+' / 2048';
  $('bottomHint').textContent=full?'本对话已满，可切换到其他对话继续':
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
async function api(path,data,stream=false) {
  const opts=data===undefined?{}:{method:'POST',body:JSON.stringify(data),headers:{'Content-Type':'application/json'}};
  const r=await fetch('/api/agent/'+path,{...opts,cache:'no-store',redirect:'error'});
  if(!r.ok) throw new Error((await r.json()).error || '本机服务出现错误');
  return stream?r:r.json();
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
    }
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
function trace(result,waitMs) {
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
    summary.append(element('span','',step.number+'. '+step.tool),document.createTextNode(step.ok?'  ·  '+step.elapsedMs+' ms':'  ·  失败'));
    row.append(summary,element('pre','','输入\n'+(step.input||'（空）')+'\n\n结果\n'+step.output));
    row.open=step.tool==='calculate' || !step.ok;
    panel.append(row);
  });
}
function renderConversation(preserveScroll=false) {
  const feed=$('feed'), top=feed.scrollTop;
  const follow=!preserveScroll || feed.scrollHeight-feed.clientHeight-top<24;
  $('messages').replaceChildren();
  $('welcome').hidden=historyRows.length>0;
  for(const row of historyRows) {
    const r=row.result;
    const turn=element('article','turn');
    const author=element('div','author');
    author.append(glyph('logo','mark'),document.createTextNode('TaskPilot'),element('small','',row.mode==='tools'?'本地工具':row.mode));
    turn.append(element('div','question',row.question),author);
    if(pending(row)) {
      const last=r.steps.at(-1);
      const queued=r.status==='QUEUED';
      const status=element('div','pending',queued?'等待执行…':last?'已完成 '+last.tool+'，正在继续…':'正在处理请求…');
      const current=thread;
      const stop=button('cancel-run',queued?'取消排队':'停止',()=>cancelRun(current,row.id));
      if(!$('stop'))stop.id='stop';
      stop.disabled=stopping.has(row.id);
      status.append(stop);
      turn.append(status);
    } else {
      turn.append(element('div','answer',r.answer));
      const links=element('div','sources');
      const refs=new Map((r.references?.length?r.references:r.steps.flatMap(s=>s.sources)).map(s=>[s.ref,s]));
      for (const source of refs.values()) {
        links.append(button('source-link',source.ref+'  '+source.title,()=>showSource(source)));
      }
      if(refs.size) turn.append(links);
      const meta=element('div','turn-meta');
      meta.append(button('',r.steps.length+' 次工具调用 · 查看详情',()=>{
        trace(r,row.waitMs);
        if(matchMedia('(max-width:1040px)').matches) openSide('inspector');
        document.querySelector('.trace-scroll').scrollTop=0;
      }));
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
  trace(latest?.result,latest?.waitMs);
  feed.scrollTop=follow?feed.scrollHeight:top;
}
let switchId=0, syncId=0, poll;
function mergeRows(rows,id) {
  const result=rows.map(row=>streams.get(row.id)||row);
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
  thread=next;
  historyRows=mergeRows(rows,thread);
  sessionStorage.setItem('taskpilot.thread',thread);
  closeSide(); notice(); renderNav();renderConversation();
  fill(drafts.get(thread)||'');
  if(!matchMedia('(min-width:761px)').matches) $('compose').blur();
  schedulePoll();
}
// After a reload an in-flight run has no local SSE reader. Poll only while such a run exists.
function schedulePoll() {
  clearTimeout(poll);
  if(state.activeRuns.some(r=>!streams.has(r.id)) ||
      historyRows.some(row=>pending(row) && !streams.has(row.id))) {
    poll=setTimeout(()=>syncState(true).catch(showError),1200);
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
        row.result.steps.length!==old.result.steps.length || row.waitMs!==old.waitMs;
    });
    historyRows=next;
    if(changed) renderConversation(true);
  }
  if(navChanged) renderNav();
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
  },50);
}
peers?.addEventListener('message',wake);
window.addEventListener('focus',wake);
document.addEventListener('visibilitychange',wake);
async function refresh(next) {
  const oldMode=state?$('mode').value:null;
  const view=switchId;
  await syncState();
  if(view!==switchId || !state) return;
  $('mode').replaceChildren(new Option('本地工具','tools'));
  if(state.model) $('mode').append(new Option(state.model,'model'));
  $('mode').value=state.model && oldMode!=='tools'?'model':'tools';
  suggestions();
  const previous=next || thread || sessionStorage.getItem('taskpilot.thread');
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
async function consume(r,row) {
  const reader=r.body.pipeThrough(new TextDecoderStream()).getReader();
  let buffer='', done=false;
  try {
    for(;;) {
      const chunk=await reader.read();
      if(chunk.done)break;
      buffer+=chunk.value;
      let n;
      while((n=buffer.indexOf('\n\n'))>=0) {
        const line=buffer.slice(0,n).split('\n').find(s=>s.startsWith('data: '));
        buffer=buffer.slice(n+2);
        if(!line)continue;
        const packet=JSON.parse(line.slice(6));
        const {event,value,id}=packet;
        if(packet.thread!==row.thread || !id || done ||
            (row.id ? id!==row.id || event==='start' :
              event!=='start' || value.id!==id || value.thread!==row.thread)) {
          throw new Error('收到不匹配的任务事件，已停止显示。');
        }
        if(event==='start') {
          row.id=id;
          sending.delete(row.thread);
          streams.set(id,row);
          peers?.postMessage('changed');
          const t=state.threads.find(t=>t.id===row.thread);
          if(t && !t.count) {t.title=row.question;t.count=1;}
        } else if(event==='running') {
          row.result.status='RUNNING';
          row.waitMs=value.waitMs;
        } else if(event==='step') {
          row.result.steps.push(value);
        } else if(event==='finish') {
          row.result=value;
          done=true;
        }
        if(thread===row.thread) {
          historyRows=mergeRows(historyRows,thread);
          renderConversation(); controls();
        }
        if(event!=='step') renderNav();
      }
    }
    if(!done) throw new Error('响应中断，正在核对已保存的步骤。');
  } finally {
    if(!done) await reader.cancel().catch(()=>{});
  }
}
$('chat').onsubmit=async e=>{
  e.preventDefault();
  const q=$('compose').value.trim(), current=thread, model=modelOn();
  if(!q || !current || $('go').disabled)return;
  sending.add(current);
  notice();
  const row={thread:current,question:q,mode:model?state.model:'tools',result:{status:'QUEUED',steps:[]}};
  $('compose').value=''; $('compose').style.height='';
  controls();
  try {
    const response=await api('run',{thread:current,question:q,model},true);
    await consume(response,row);
  } catch(error) {
    if(current===thread) {
      if(!row.id && !$('compose').value) $('compose').value=q;
      showError(error);
    } else if(!row.id && !drafts.get(current)) drafts.set(current,q);
  } finally {
    if(row.id) {
      streams.delete(row.id);
      peers?.postMessage('changed');
    }
    else sending.delete(current);
    controls();
    // The stream contains only our run. Other clients may have submitted
    // earlier turns to this conversation, so also read the canonical history.
    syncState(true).catch(showError);
  }
};
refresh().catch(error=>{
  $('connection').className='down';
  $('connection').textContent='连接失败';
  showError(error);
});
