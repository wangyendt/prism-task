'use strict';
// All dynamic presentation uses DOM text nodes. Do not interpret service output as HTML.
const $ = id => document.getElementById(id);
const safe = v => String(v ?? '').replace(new RegExp('L' + '20', 'gi'), '媒体');
const el = (tag, cls, value) => { const n = document.createElement(tag); if (cls) n.className = cls; if (value !== undefined) n.textContent = safe(value); return n; };
const add = (parent, ...nodes) => { nodes.flat().filter(Boolean).forEach(n => parent.append(n)); return parent; };
const button = (label, action, cls = '') => {
  const b = el('button', cls, label); b.type = 'button';
  b.addEventListener('click', async () => {
    try { await action(b); } catch (e) { toast(e.message || '操作失败，请重试'); }
  }); return b;
};
const row = (...nodes) => add(el('div', 'row'), ...nodes);
const card = (title, ...nodes) => add(el('section', 'card'), title ? el('h2', '', title) : null, ...nodes);
const hint = (value, cls='') => el('p', 'hint '+cls, value);
const label = value => el('div', 'eyebrow', value);
const badge = (value, cls='') => el('span', 'badge '+cls, value);
const divider = () => el('div', 'divider');
const bytes = n => n < 1024 ? n + ' B' : n < 1048576 ? (n/1024).toFixed(1)+' KiB' : (n/1048576).toFixed(1)+' MiB';
const asNum = v => Number(v);
const uid = () => crypto.randomUUID().replaceAll('-', '');
let state = {config: {}, jobs: [], characters: {groups:[],items:[]}, voices:[], library:{version:1,folders:[],items:[]}, storageBytes:0};
let page = 'create', engine = 'codex', workflowTab = 'director', filter = 'all', mediaTask = 'text_to_image';
let submitRunning = false, toastTimer;
const engines = {codex:'CodexTask',media:'媒体工坊',llm:'本地模型',workflow:'工作流'};
const tabs = {create:'创作',workflows:'工作流',library:'素材库',history:'任务',settings:'连接'};
const libraryUI={folderId:'__all__',type:'all',favoriteOnly:false,includeSubfolders:true,query:'',expanded:new Set(),lastFolderByType:{}};
const terminal = new Set(['completed','failed','cancelled','needs_input']);
const LOCAL_ASR = 'sensevoice-small-int8';
const statusLabels = {submitting:'提交中',uploading:'上传中',downloading:'下载中',queued:'排队中',running:'处理中',upscaling:'超清增强中',completed:'已完成',failed:'处理失败',cancelled:'已取消',needs_input:'需要补充输入'};
const statusClass = j => 'status-'+(Object.hasOwn(statusLabels,j.status)?j.status:'queued');
const retryable = j => j.status==='failed'||j.status==='cancelled';
const transferring = status => status==='uploading'||status==='downloading';
const studioErrors = {
  REF_NO_FACE:'参考图未检测到清晰人脸，请更换正面清晰单人照',
  REF_MULTIPLE_FACES:'参考图检测到多张人脸，请使用单人参考照',
  REF_OVERSIZE:'参考图分辨率超过 800 万像素上限，请压缩后重试',
  VIDEO_NO_FACE:'视频中未检测到可用人脸，请检查源视频画面',
  VIDEO_LIMIT:'视频超过允许的分辨率、帧数或时长限制，请先裁剪压缩',
  OUTPUT_LIMIT:'成片体积超过网关上限，请缩短时长或关闭超清后重试'
};
const describeError = value => Object.hasOwn(studioErrors,value)?studioErrors[value]:safe(value);
const safeErrorCode = value => typeof value==='string' && /^[A-Z0-9_]{1,64}$/.test(value) && !value.includes('L'+'20') ? value : '';
function withErrorCode(message, value){
  const code=safeErrorCode(value), suffix='（错误码：'+code+'）';
  return code&&!message.includes(suffix)?message+suffix:message;
}
function jobError(j){
  const code=j.status==='failed'?safeErrorCode(j.result?.errorCode)||safeErrorCode(j.errorCode):'';
  const message=describeError(j.errorMessage||j.pollError||j.result?.errorMessage||(j.status==='failed'?'任务处理失败，请检查素材或稍后重试':''));
  return withErrorCode(message,code);
}
const progressNumber=n=>typeof n==='number'&&Number.isFinite(n)&&n>=0;
function realProgress(p){
  if(progressNumber(p?.percent)&&p.percent<=100)return Math.max(0,Math.min(100,p.percent));
  if(progressNumber(p?.current)&&progressNumber(p?.total)&&p.total>0)return Math.min(100,p.current/p.total*100);
  return null;
}
function progressSummary(j){
  const p=j.progress;
  if(!p||terminal.has(j.status)||transferring(j.status))return '';
  if(progressNumber(p.queuePosition)&&p.queuePosition>0&&(!p.phase||p.phase==='queued'||p.phase==='queue'))
    return '排队中 · 第 '+p.queuePosition+' 位';
  const parts=[];
  if(typeof p.label==='string'&&p.label.trim())parts.push(p.label.trim());
  const seconds=progressNumber(p.secondsDone)&&progressNumber(p.secondsTotal)&&p.secondsTotal>0;
  if(seconds)parts.push(p.secondsDone.toFixed(1)+'s / '+p.secondsTotal.toFixed(1)+'s');
  const units={frames:'帧',images:'张',items:'项',chunks:'段',segments:'段',shots:'镜',steps:'步'};
  if(progressNumber(p.current)&&progressNumber(p.total)&&p.total>0){
    const count=p.current+' / '+p.total+(Object.hasOwn(units,p.unit)?' '+units[p.unit]:'');
    if(seconds&&p.unit==='frames')parts[parts.length-1]+='（'+count+'）';
    else parts.push(count);
  }
  if(p.unit!=='steps'&&progressNumber(p.step)&&progressNumber(p.steps)&&p.steps>0)parts.push('步数 '+p.step+'/'+p.steps);
  const percent=realProgress(p);
  if(percent!==null)parts.push(Math.round(percent)+'%');
  if(Array.isArray(p.gpus)&&p.gpus.length>1)parts.push('并行 '+p.gpus.length+' 卡');
  return parts.join(' · ').replaceAll('） · ','）· ');
}
function statusProgress(status,elapsedMs,done=0,total=0,progress=null){
  if(transferring(status))return total>0?Math.max(0,Math.min(100,done*100/total)):0;
  const real=realProgress(progress);
  if(!terminal.has(status)&&real!==null)return real;
  const t=Math.max(0,elapsedMs)/1000;
  return ({submitting:12,queued:22,running:30+54*(1-Math.exp(-t/90)),
    upscaling:86+10*(1-Math.exp(-t/45)),completed:100,failed:100,cancelled:100,needs_input:70})[status]??0;
}
function durationText(ms){
  const n=Math.floor(Math.max(0,ms)/1000);
  return n<60?n+' 秒':Math.floor(n/60)+' 分 '+n%60+' 秒';
}
const liveProgress=new Map();
function jobProgress(j){
  const active=!terminal.has(j.status),block=el('div','job-progress '+statusClass(j)+(active?' is-active':''));
  const meta=el('div','job-progress-meta'),track=el('div','job-progress-track'),fill=el('div','job-progress-fill');
  track.setAttribute('role','progressbar');track.setAttribute('aria-valuemin','0');track.setAttribute('aria-valuemax','100');
  add(block,meta,add(track,fill));
  const update=()=>{
    const current=state.jobs.find(x=>x.localId===j.localId)||j;
    const now=Date.now(),live=!terminal.has(current.status),elapsed=current.created?Math.max(0,(live?now:current.finished||current.created)-current.created):0;
    const progress=statusProgress(current.status,now-(current.statusSince||current.created||now),current.transferBytes,current.transferTotal,current.progress);
    if(transferring(current.status)){
      const done=current.transferBytes||0,total=current.transferTotal||0;
      const mib=n=>(n/1048576).toFixed(1);
      meta.textContent=(current.status==='uploading'?'上传中':current.stage==='排队下载结果'?'排队下载结果':'下载作品')+' · '+mib(done)+(total>0?' / '+mib(total)+' MiB · '+Math.round(progress)+'%':' MiB · 等待总大小');
    }else meta.textContent=safe((progressSummary(current)||(statusLabels[current.status]||'处理中')+(current.stage&&current.stage!==statusLabels[current.status]?' · '+current.stage:''))+
      (live&&current.created?' · 已用时 '+durationText(elapsed):current.finished&&current.created?' · 用时 '+durationText(elapsed):''));
    fill.style.width=progress+'%';track.setAttribute('aria-valuenow',String(Math.round(progress)));
  };
  update();if(active)liveProgress.set(block,update);return block;
}
function tickProgress(){
  for(const [node,update] of liveProgress){
    if(!node.isConnected)liveProgress.delete(node);else update();
  }
}
function statusBadge(j){return badge(statusLabels[j.status]||'处理中',statusClass(j));}

const modes = {text:'生文',image:'生图',vision:'识图'};
const ups = {restore:'SeedVR2（推荐）',alternate:'RealESRGAN',fast:'2× SPAN'};
const codex = {mode:'text', model:'', manual:false, effort:'', prompt:'', instructions:'', size:'1024x1024', quality:'auto', images:[]};
const llm = {model:'',prompt:'',system:'',maxTokens:1024,thinking:false};
const drafts = {};
// Keep a historical model visible even if the current service catalog changed.
const restoredModels = new WeakSet();
const groups = {
  '语音': ['asr','tts'], '图像':['text_to_image','image_to_image','multi_image'],
  '视频':['text_to_video','image_to_video','first_last','reference_video','extend_video','motion_transfer','video.studio'],
  '增强与视觉':['image_upscale','video_upscale','depth','pose','segment']
};
const taskNames = {asr:'语音识别 (ASR)',tts:'语音合成 (TTS)',text_to_image:'文生图',image_to_image:'图生图',multi_image:'双图分镜',
  text_to_video:'文生视频',image_to_video:'单图生视频',first_last:'首尾帧',reference_video:'多图生视频',
  extend_video:'视频续写',motion_transfer:'动作迁移','video.studio':'视频换脸',image_upscale:'图片超分',video_upscale:'视频超分',
  depth:'深度图',pose:'姿态图',segment:'物体分割',extract:'视频提取'};
const generation = new Set([...groups['图像'],...groups['视频'].filter(t=>t!=='video.studio')]);
const videos = new Set(groups['视频'].filter(t=>t!=='video.studio'));
const fallback = {asr:['paraformer'],tts:['voxcpm2'],text_to_image:['flux','qwen','portrait'],image_to_image:['flux','qwen','zimage'],
  multi_image:['flux'],text_to_video:['h3','h3_eros'],image_to_video:['h3','h3_eros'],first_last:['h3','h3_eros'],reference_video:['h3','h3_eros','depth'],extend_video:['h3','h3_eros'],
  motion_transfer:['wan','tara'],image_upscale:['restore','alternate','fast'],video_upscale:['restore','alternate','fast'],
  depth:['default'],pose:['default'],segment:['default']};
const draft = task => drafts[task] ||= {profile:'',prompt:'',width:videos.has(task)?832:1024,height:videos.has(task)?480:1024,
  frames:73,seed:'',voice:'',ttsMode:'default',prompt_text:'',mode:'swap',algorithm:'v4',variant:'1a',activeFrames:'',upscale:false,upscaleMode:'restore',consent:false,slots:{},loras:[]};
function toast(message, persistent=false) { const t=$('toast'); t.textContent=safe(message); t.classList.add('show'); clearTimeout(toastTimer); if(!persistent)toastTimer=setTimeout(()=>t.classList.remove('show'),4200); }
async function api(path, body, method=body===undefined?'GET':'POST') {
  const options = {method, cache:'no-store', headers:{}};
  if (method !== 'GET') { options.headers['Content-Type']='application/json'; options.body=JSON.stringify(body ?? {}); }
  if(method==='POST'&&(/^(media|codex)\/submit$/.test(path)||/\/retry$/.test(path))){
    return new Promise((resolve,reject)=>{
      const xhr=new XMLHttpRequest();
      xhr.open(method,'/api/'+path);
      xhr.setRequestHeader('Content-Type','application/json');
      xhr.upload.onprogress=e=>{
        toast(e.lengthComputable?'正在传送到本机服务 '+Math.floor(e.loaded*100/e.total)+'%…':'正在传送到本机服务…',true);
      };
      xhr.onload=()=>{
        try{
          const data=JSON.parse(xhr.responseText);
          if(xhr.status<200||xhr.status>=300)throw Error(describeError(data.error||'操作失败，请重试'));
          resolve(data);
        }catch(e){reject(e);}
      };
      xhr.onerror=()=>reject(Error('本机服务未连接，请启动桌面服务后重试'));
      xhr.send(options.body);
    });
  }
  let reply;
  try { reply=await fetch('/api/'+path,options); } catch { throw Error('本机服务未连接，请启动桌面服务后重试'); }
  let data; try { data=await reply.json(); } catch { throw Error('本机服务响应异常'); }
  if (!reply.ok) throw Error(describeError(data.error || '操作失败，请重试'));
  return data;
}
async function reload(renderNow=true) {
  state=await api('state'); $('connection').lastChild.textContent=' 本机工作台';
  if (renderNow) render();
}
let startupMediaRefreshStarted=false;
async function refreshStartupMediaCatalog(){
  if(startupMediaRefreshStarted)return;
  startupMediaRefreshStarted=true;
  const {hasMediaToken,mediaBase}=state.config;
  if(!hasMediaToken||!mediaBase)return;
  const previous=JSON.stringify(state.mediaCatalog);
  try{
    const fetched=await api('media/refresh',{});
    if(!state.config.hasMediaToken||state.config.mediaBase!==mediaBase)return;
    const current=JSON.stringify(state.mediaCatalog);
    // A manual refresh or connection reload may have installed a newer catalog.
    if(current===JSON.stringify(fetched)||current!==previous)return;
    state.mediaCatalog=fetched;
    const focused=document.activeElement?.tagName?.toUpperCase();
    if(focused==='INPUT'||focused==='TEXTAREA'||$('dialog').open||$('gallery').open)return;
    const x=window.scrollX||0,y=window.scrollY||0;
    render();window.scrollTo?.(x,y);
  }catch{/* Startup refresh is advisory; leave the cached catalog and UI intact. */}
}
function navigate(next) { page=next; render(); window.scrollTo(0,0); }
function render() {
  const nav=$('nav'); nav.replaceChildren(...Object.entries(tabs).map(([k,v])=>button(v,()=>navigate(k),page===k?'active':'')));
  const main=$('workspace'); main.replaceChildren();
  if (page==='create') {
    main.append(segments(engines,engine,k=>{engine=k;render();},['codex','media','llm']));
    main.append(engine==='codex'?codexView():engine==='media'?mediaView():llmView());
  } else if(page==='workflows') main.append(workflowsView());
  else if(page==='library') main.append(libraryPageView());
  else if(page==='history') main.append(historyView());
  else main.append(settingsView());
}
function hero(kicker,title,description,mark=false) {
  const head=el('div','hero');
  add(head,add(el('div'),el('div','eyebrow',kicker),el('h1','',title),hint(description)));
  if(mark){const img=el('img');img.src='/icon.svg';img.alt='';head.append(img);}
  return head;
}
function choices(options, current, change, cls='pills') {
  const parent=el('div',cls);
  for(const [key,name] of Object.entries(options)) {
    const b=button(name,()=>change(key),String(current)===key?'active':'');
    b.setAttribute('aria-pressed',String(String(current)===key)); parent.append(b);
  } return parent;
}
function segments(options,current,change,keys=Object.keys(options)) {
  return choices(Object.fromEntries(keys.map(k=>[k,options[k]])),current,change,'segments');
}
function field(name, obj, key, opts={}) {
  const wrap=el('label','field'); wrap.append(el('span','',name));
  const input=el(opts.options?'select':opts.area?'textarea':'input');
  if(opts.options){
    for(const [value,display] of Object.entries(opts.options)){ const o=el('option','',display);o.value=value;input.append(o); }
  } else if(!opts.area) input.type=opts.type || 'text';
  input.value=opts.options||opts.type==='password'||opts.type==='number'?(obj[key]??''):safe(obj[key]??''); input.placeholder=opts.placeholder||'';
  if(opts.min!==undefined) input.min=opts.min; if(opts.max!==undefined) input.max=opts.max;
  if(opts.step!==undefined) input.step=opts.step;
  if(opts.maxLength!==undefined) input.maxLength=opts.maxLength;
  if(opts.disabled) input.disabled=true;
  input.addEventListener('input',()=>{obj[key]=opts.number?Number(input.value):input.value;opts.onInput?.(obj[key]);});
  if(opts.onChange) input.addEventListener('change',()=>opts.onChange(obj[key]));
  wrap.append(input); return wrap;
}
function check(name,obj,key,change) {
  const wrap=el('label','check'),input=el('input');input.type='checkbox';input.checked=!!obj[key];
  input.addEventListener('change',()=>{obj[key]=input.checked;change?.(input.checked);});
  return add(wrap,input,el('span','',name));
}
function pillField(title,options,obj,key,change=render) {
  return add(el('div'),label(title),choices(options,obj[key],v=>{obj[key]=v;change?.();}));
}
function details(title,...nodes){return add(el('details'),el('summary','',title),...nodes);}
function hasRichSyntax(text){
  const source=String(text??'');
  return /\\(?:\(|\[|begin\{)|\$\$|\*\*|\*[^\s*][^*]*\*|`[^`]+`|^\s*(?:#{1,6}\s|[-*]\s|\d+\.\s|>|\|.*\||`{3,}|~{3,})/m.test(source)
    || /\$[^\s$][^$\n]*\$/.test(source);
}
// A pointer press precedes blur, even on platforms where buttons don't take focus.
let promptPointerButton=false;
document.addEventListener('pointerdown',e=>{promptPointerButton=!!e.target.closest?.('button');},true);
for(const event of ['pointerup','pointercancel'])document.addEventListener(event,()=>{promptPointerButton=false;},true);
function promptField(obj,key='prompt',placeholder='描述你想创作的内容',onInput,cast) {
  const f=el('div','field prompt-field'),input=el('textarea'),preview=el('div','prompt-rendered');
  input.placeholder=placeholder;input.value=safe(obj[key]??'');input.setAttribute('aria-label','提示词');
  input.addEventListener('input',()=>{obj[key]=input.value;onInput?.();});
  preview.tabIndex=0;preview.setAttribute('role','button');preview.setAttribute('aria-label','编辑提示词原文');
  let rendered=false,blurTimer;
  const cancelBlur=()=>{clearTimeout(blurTimer);document.removeEventListener('pointerdown',cancelBlur,true);};
  const refresh=()=>preview.replaceChildren(formattedText(obj[key]??''),el('div','prompt-caption','渲染预览 · 点击编辑原文'));
  const setMode=(show,focus=false,keepHeight=false)=>{
    cancelBlur();
    if(show){preview.style.height=keepHeight?input.offsetHeight+'px':'';preview.style.maxHeight=keepHeight?'none':'';refresh();}
    rendered=show;input.hidden=show;preview.hidden=!show;
    toggle.textContent=show?'编辑原文':'预览渲染';
    if(focus){input.focus();input.setSelectionRange(input.value.length,input.value.length);}
  };
  const toggle=button('预览渲染',()=>setMode(!rendered,rendered),'compact');
  input.addEventListener('focus',cancelBlur);
  input.addEventListener('blur',e=>{
    cancelBlur();
    if(rendered||!hasRichSyntax(obj[key])||promptPointerButton||e.relatedTarget?.closest?.('button'))return;
    document.addEventListener('pointerdown',cancelBlur,true);
    blurTimer=setTimeout(()=>{
      cancelBlur();
      if(input.isConnected&&document.activeElement!==input&&!document.activeElement?.closest?.('button'))setMode(true,false,true);
    },180);
  });
  preview.addEventListener('click',()=>setMode(false,true));
  preview.addEventListener('keydown',e=>{if(e.key==='Enter'||e.key===' '){e.preventDefault();setMode(false,true);}});
  const insert=(value,replace=false)=>{
    cancelBlur();obj[key]=safe(replace?value:[obj[key],value].filter(Boolean).join('\n'));input.value=obj[key];
    if(rendered)refresh();else input.focus();
    onInput?.();
  };
  const pick=el('input');pick.type='file';pick.accept='.txt,text/plain';pick.hidden=true;
  pick.onchange=async()=>{if(pick.files[0])insert(await pick.files[0].text());pick.value='';};
  f.addEventListener('dragover',e=>e.preventDefault());
  f.addEventListener('drop',async e=>{if(e.dataTransfer.files.length){e.preventDefault();const file=e.dataTransfer.files[0];if(file.type==='text/plain'||file.name.endsWith('.txt'))insert(await file.text());}});
  add(f,el('span','','提示词'),input,preview);
  setMode(hasRichSyntax(obj[key]));
  const tools=row(button('🎙 语音输入',()=>dictate(insert),'compact'),button('导入文本',()=>pick.click(),'compact'),
    button('从素材库导入',()=>openLibraryPicker({type:'text',onPickText:insert}),'compact'),
    button('☆ 收藏',()=>bookmarkText(obj[key],{source:libraryInputSource(),title:''}),'compact'),toggle,pick);
  const root=add(el('div'),f,tools);
  if(cast){
    const insertName=name=>{
      cancelBlur();
      const focused=!rendered&&document.activeElement===input;
      const start=focused?input.selectionStart:input.value.length,end=focused?input.selectionEnd:start;
      const addition=(!focused&&input.value&&!/\s$/.test(input.value)?' ':'')+name;
      input.value=input.value.slice(0,start)+addition+input.value.slice(end);
      obj[key]=input.value;
      if(focused)input.setSelectionRange(start+addition.length,start+addition.length);
      if(rendered)refresh();
      onInput?.();
    };
    root.refreshCastNames=()=>{
      const names=cast.map(c=>({name:String(c.name??'').trim(),chipLabel:c.chipLabel})).filter(c=>c.name);
      const chips=el('div','row cast-name-chips');
      for(const {name,chipLabel} of names){
        const chip=button(chipLabel||'+ '+name,()=>insertName(name),'compact');
        // Preserve the textarea selection through a pointer click.
        chip.addEventListener('pointerdown',e=>{if(!rendered&&document.activeElement===input)e.preventDefault();});
        chips.append(chip);
      }
      root.replaceChildren(f,...(names.length?[chips]:[]),tools);
    };
    root.refreshCastNames();
  }
  return root;
}
const dismissibleDialogs=new WeakSet();
function isBackdropEvent(dialogEl,e){
  if(!e||e.target!==dialogEl)return false;
  if(typeof dialogEl.getBoundingClientRect==='function'){
    const r=dialogEl.getBoundingClientRect();
    if(r&&r.width>0&&r.height>0&&typeof e.clientX==='number'&&typeof e.clientY==='number')
      return e.clientX<r.left||e.clientX>r.right||e.clientY<r.top||e.clientY>r.bottom;
  }
  return true;
}
function enableBackdropDismiss(dialogEl,onDismiss){
  if(dismissibleDialogs.has(dialogEl))return;
  dismissibleDialogs.add(dialogEl);
  let armed=false;
  dialogEl.addEventListener('pointerdown',e=>{armed=isBackdropEvent(dialogEl,e);});
  dialogEl.addEventListener('pointercancel',()=>{armed=false;});
  dialogEl.addEventListener('click',e=>{
    const dismiss=armed&&isBackdropEvent(dialogEl,e);
    armed=false;
    if(dismiss)onDismiss();
  });
}
enableBackdropDismiss($('dialog'),closeDialog);
enableBackdropDismiss($('gallery'),()=>$('gallery').close());

let dialogCleanup=null;
const libraryDialogStack=[];
function renderDialogContent(dialogEl,title,content){
  const head=add(el('div','dialog-head'),el('h2','',title),button('关闭',closeDialog,'compact'));
  dialogEl.replaceChildren(add(el('div','dialog-surface'),head,content));
}
function openDialog(title,content,cleanup) {
  const d=$('dialog'); while(d.open)closeDialog();
  d.className='';
  dialogCleanup=cleanup||null;
  d.onclose=()=>{if(!d.open){const fn=dialogCleanup;dialogCleanup=null;fn?.();}};
  renderDialogContent(d,title,content);
  d.showModal(); return d;
}
function closeDialog(){const d=$('dialog');if(d.open){const fn=dialogCleanup;dialogCleanup=null;fn?.();
  const previous=libraryDialogStack.pop();
  if(previous){d.replaceChildren(...previous.nodes);d.className=previous.className;dialogCleanup=previous.cleanup;viewedJob=previous.viewedJob;}
  else d.close();
}}
// Library pickers and editors can be opened from another form (or a job result).
// Preserve the live form rather than rebuilding it and losing unsaved inputs.
function openLibraryModal(title,content,wide=false){
  const d=$('dialog');
  if(d.open){
    libraryDialogStack.push({nodes:Array.from(d.children),className:d.className||'',cleanup:dialogCleanup,viewedJob});
    dialogCleanup=null;viewedJob=null;renderDialogContent(d,title,content);
  }else openDialog(title,content);
  d.className=wide?'dialog-wide':'';return d;
}
function libraryModalActive(content){const d=$('dialog');return d.open&&d.children[0]?.children[1]===content;}
$('dialog').addEventListener('cancel',e=>{if(libraryDialogStack.length){e.preventDefault();closeDialog();}});
function ask(title,defaults,fields,action) {
  const data={...defaults},form=el('div','stack');
  for(const [name,key,opts] of fields)form.append(field(name,data,key,opts));
  form.append(button('确认',async b=>{b.disabled=true;try{await action(data);closeDialog();}finally{b.disabled=false;}},'primary'));
  openDialog(title,form);
}
const b64 = blob => new Promise((resolve,reject)=>{const r=new FileReader();r.onload=()=>resolve(r.result.split(',')[1]);r.onerror=()=>reject(Error('无法读取素材'));r.readAsDataURL(blob);});
function fromB64(data,mime){const str=atob(data),raw=new Uint8Array(str.length);for(let i=0;i<str.length;i++)raw[i]=str.charCodeAt(i);return new Blob([raw],{type:mime});}
const assetURL = a => a.url || (a.url=URL.createObjectURL(a.blob));
function fileAsset(blob,name=blob.name||'素材'){return {blob,name,mime:blob.type,url:URL.createObjectURL(blob)};}
async function assetBlob(a){if(a.blob)return a.blob;const r=await fetch(a.url,{cache:'no-store'});if(!r.ok)throw Error('无法读取本地素材');return r.blob();}
async function localAsset(a){return fileAsset(await assetBlob(a),a.name||a.filename||'素材');}
// History owns the reference URL, not the restored draft. Keep the bytes and
// original metadata locally so deleting a job cannot invalidate the composer.
async function detachAsset(a){
  if(!a||!a.blob&&(a.available===false||!a.url))return null;
  try{
    const local=a.blob?{blob:a.blob,url:a.url?.startsWith('blob:')?a.url:URL.createObjectURL(a.blob),name:a.name||a.filename,mime:a.blob.type}:await localAsset(a);
    return {...a,...local,name:a.name||local.name,mime:a.mime||local.mime,size:a.size??local.blob.size};
  }catch{return null;}
}
function mimeFor(file,kind){
  const ext=file.name?.split('.').pop()?.toLowerCase();
  const known=({jpg:'image/jpeg',jpeg:'image/jpeg',png:'image/png',webp:'image/webp',gif:'image/gif',mp3:'audio/mpeg',wav:'audio/wav',
    flac:'audio/flac',m4a:'audio/mp4',aac:'audio/aac',ogg:'audio/ogg',amr:'audio/amr',webm:kind+'/webm',mp4:'video/mp4',mov:'video/quicktime'})[ext] || '';
  return kind==='audio'&&known.startsWith('audio/')?known:file.type||known;
}
async function imagePrepared(blob,maxPixels=3000000,maxEdge=3072) {
  const bitmap=await createImageBitmap(blob,{imageOrientation:'from-image'});
  try{
    const scale=Math.min(1,maxEdge/Math.max(bitmap.width,bitmap.height),Math.sqrt(maxPixels/(bitmap.width*bitmap.height)));
    const c=el('canvas');c.width=Math.max(1,Math.floor(bitmap.width*scale));c.height=Math.max(1,Math.floor(bitmap.height*scale));
    const ctx=c.getContext('2d');ctx.fillStyle='#fff';ctx.fillRect(0,0,c.width,c.height);ctx.drawImage(bitmap,0,0,c.width,c.height);
    return await new Promise((resolve,reject)=>c.toBlob(b=>b?resolve(b):reject(Error('图片处理失败')),'image/jpeg',.92));
  }finally{bitmap.close();}
}
async function fileToAsset(file,kind,prepare=0){
  const mime=mimeFor(file,kind);
  if(!mime.startsWith(kind+'/'))throw Error('请选择正确格式的'+({image:'图片',audio:'音频',video:'视频'})[kind]);
  if(file.size> (kind==='image'?20:kind==='video'?92:48)*1048576 && (kind!=='image'||!prepare))throw Error('素材过大，请压缩后重试');
  let blob=file.type===mime?file:new Blob([file],{type:mime});
  if(prepare && kind==='image')blob=await imagePrepared(blob,prepare);
  return fileAsset(blob,file.name||'素材');
}
function mediaPreview(asset,kind,open=true) {
  const u=assetURL(asset);
  if(kind==='image'){
    const img=el('img','thumb');img.alt=safe(asset.name||'参考图');
    img.onerror=()=>img.replaceWith(el('span','missing-image','图片已不可用'));
    if(open)img.onclick=()=>gallery([asset]);img.src=u;return img;
  }
  const player=el(kind);player.src=u;player.controls=true;player.preload='metadata';if(kind==='video')player.playsInline=true;return player;
}
const actions = (...nodes) => add(el('div','actions'),...nodes);
const assetCaption = a => (a.name||a.filename||'素材')+' · '+bytes(a.blob?.size||a.size||0);
function mediaCaption(a){
  const caption=add(el('div','media-caption'),el('span','media-filename',a.name||a.filename||'素材'),el('span','media-size','· '+bytes(a.blob?.size||a.size||0)));
  caption.title=safe(assetCaption(a));return caption;
}
function imageOpen(assets,i,cls){
  const a=assets[i],open=button('',()=>gallery(assets,i),cls);
  open.setAttribute('aria-label',safe('全屏查看 '+(a.name||a.filename||'图片 '+(i+1))));
  return add(open,mediaPreview(a,'image',false));
}
function mediaThumbGrid(assets,{remove,replace,extra,bookmark=true}={}){
  const grid=el('div','media-thumb-grid');
  assets.forEach((a,i)=>{
    const tile=el('div','media-thumb'),frame=el('div','media-thumb-frame');
    const removeButton=remove?button('×',()=>remove(i),'thumb-remove danger'):null;
    if(removeButton)removeButton.setAttribute('aria-label','移除参考图 '+(i+1));
    const replaceButton=replace?button('替换',()=>replace(i),'compact thumb-replace'):null;
    if(replaceButton)replaceButton.setAttribute('aria-label','替换参考图 '+(i+1));
    add(tile,add(frame,imageOpen(assets,i,'thumb-open'),el('span','thumb-index','#'+(i+1)),removeButton),mediaCaption(a),replaceButton,
      bookmark?bookmarkAssetButton('image',a):null,extra?.(a,i));
    grid.append(tile);
  });return grid;
}
function catalogLimit(name,fallback){
  const value=state.mediaCatalog?.limits?.[name];
  return Number.isSafeInteger(value)&&value>0?value:fallback;
}
function mediaBodyLimit(){return Math.min(128*1048576,catalogLimit('max_body_bytes',128*1048576));}
function videoLimits(studioMode){
  const studio=['swap','refine','wan_refine','upscale'].includes(studioMode);
  return {maxDuration:studioMode==='wan_refine'?20:studio?Math.min(300,catalogLimit('studio_max_seconds',300)):250/24,
    maxFrames:studioMode==='wan_refine'?480:studio?9000:250,maxPixels:studio?2073600:1250000,maxEdge:2048};
}
function videoLimitMode(task,d){
  return task==='video_upscale'?'upscale':task==='video.studio'?d.mode:null;
}
function videoExceeds(video,mime,limits){
  return !Number.isFinite(video.duration)||video.duration<=0||video.duration>limits.maxDuration+
    (limits.maxFrames===250 ? .001 : 0)||video.videoWidth*video.videoHeight>limits.maxPixels||
    Math.max(video.videoWidth,video.videoHeight)>limits.maxEdge||mime!=='video/mp4';
}
function videoMetadata(player,asset,studioMode){
  const info=badge('读取视频信息…');
  player.onloadedmetadata=()=>{
    const limits=videoLimits(studioMode),duration=limits.maxDuration,pixels=limits.maxPixels;
    const exceeds=videoExceeds(player,asset.mime,limits);
    info.textContent=player.videoWidth+'×'+player.videoHeight+' · '+player.duration.toFixed(1)+' 秒'+(exceeds?' · 需裁剪 / 压缩':'');
    info.className='badge '+(exceeds?'warn':'');
    if(exceeds)info.title='网关限制：MP4 · '+duration.toFixed(1)+' 秒 · ≤'+pixels.toLocaleString()+' 像素';
  };
  player.onerror=()=>{info.textContent='无法读取视频信息';info.className='badge warn';};
  return info;
}
function fileInput(kind,assets,receive,{multiple=false,batch=false,singlePreview=false,prepare=0,studioMode=null,remove,replace,caption,title,capacity=()=>multiple?20:1,countLabel,resumeCamera,extraction={text:''},libraryReceive}={}) {
  const box=el('div','drop drop-compact'+(kind==='video'?' video-slot-card':'')),pick=el('input');
  pick.type='file';pick.accept=kind+'/*'+(kind==='audio'?',.mp3,.wav,.flac,.m4a,.aac,.ogg,.amr,.webm':'');pick.multiple=multiple;pick.hidden=true;
  const attach=async a=>{if(kind==='video')cancelInlineExtraction(extraction);await receive(a);};
  const importFiles=async files=>{
    const selected=Array.from(files),limit=Math.max(0,capacity());
    const prepared=[];let failed=0,lastError;
    for(const file of selected.slice(0,limit)){
      if(capacity()<=0)break;
      try{
        const asset=await fileToAsset(file,kind,prepare);
        if(batch)prepared.push(asset);else await attach(asset);
      }catch(e){if(!batch)throw e;failed++;lastError=e;}
    }
    if(batch&&prepared.length)await receive(prepared);
    if(failed&&!prepared.length)throw lastError;
    if(failed)toast('已导入 '+prepared.length+' 张图片，跳过无法读取的图片'+(selected.length>limit?'及超出数量限制的图片':''));
    else if(multiple&&selected.length>limit)toast('已导入当前可添加的图片数量');
  };
  pick.onchange=async()=>{try{await importFiles(pick.files);}catch(e){toast(e.message);}pick.value='';};
  box.tabIndex=0;box.setAttribute('aria-label',safe((title||'素材')+' · 拖放 '+kind));
  box.ondragover=e=>{e.preventDefault();box.classList.add('drag');};
  box.ondragleave=()=>box.classList.remove('drag');
  box.ondrop=async e=>{e.preventDefault();box.classList.remove('drag');try{await importFiles(e.dataTransfer.files);}catch(err){toast(err.message);}};
  box.onpaste=async e=>{if(kind!=='image')return;const files=[...e.clipboardData.files].filter(f=>f.type.startsWith('image/'));if(files.length){e.preventDefault();try{await importFiles(files);}catch(err){toast(err.message);}}};
  const loaded=assets.length>0, name=title||({image:multiple?'参考图':'图片',video:'源视频',audio:'音频'})[kind];
  const choose=button(caption||(multiple?'添加图片':loaded?'替换':kind==='video'?'选择视频':kind==='image'?'选择图片':'选择 / 导入素材'),()=>pick.click(),'compact');
  const capture=kind==='image'?button(loaded&&!multiple?'拍照':'相机拍照',()=>camera('image',async a=>{
    if(capacity()<=0)throw Error('已达到可添加的图片数量');
    const asset=prepare?fileAsset(await imagePrepared(a.blob,prepare),a.name):a;
    await receive(batch?[asset]:asset);
  },resumeCamera),'compact'):
    kind==='video'?button('相机录像',()=>camera('video',attach),'compact'):button('录制音频',()=>recordAudio(receive),'compact');
  choose.disabled=capture.disabled=capacity()<=0;
  const libraryPick=button('从素材库导入',()=>openLibraryPicker({type:kind,multiple,capacity:Math.max(0,capacity()),onPick:async (selected,items)=>{
    const list=(multiple?selected:[selected]).slice(0,Math.max(0,capacity()));
    if(libraryReceive){await libraryReceive(list,multiple?items:[items]);return;}
    const prepared=[];
    for(const a of list){
      if(capacity()<=0)break;
      const asset=await prepareLibraryAsset(a,kind,prepare);
      if(batch)prepared.push(asset);else await attach(asset);
    }
    if(batch&&prepared.length)await receive(prepared.slice(0,Math.max(0,capacity())));
  }}),'compact');libraryPick.disabled=capacity()<=0;
  const summary=add(el('div','drop-summary'),add(el('div','drop-title'),el('span','',name),countLabel?badge(countLabel):null),
    hint(kind==='image'?(multiple?'拖放 / Ctrl+V 粘贴 / 多选批量导入':'拖放 / Ctrl+V 粘贴'):kind==='audio'?'拖放音频 · MP3 / WAV / FLAC / M4A / AAC / OGG / AMR / WebM':'拖放 · MP4 / WebM'));
  const controls=actions(choose,capture,libraryPick);
  if(!loaded||multiple&&!singlePreview){
    add(box,add(el('div','drop-header'),summary,controls),pick);
    if(loaded)box.append(mediaThumbGrid(assets,{remove,replace}));
  }else{
    const a=assets[0],preview=kind==='image'?imageOpen(assets,0,'single-thumb thumb-open'):mediaPreview(a,kind,false);
    const metadata=kind==='video'?videoMetadata(preview,a,studioMode):null;
    const removeButton=remove?button('移除',()=>{if(kind==='video')cancelInlineExtraction(extraction);remove(0);},'compact danger'):null;
    if(removeButton)removeButton.setAttribute('aria-label',safe('移除'+name));
    const trim=kind==='video'?button('裁剪 / 压缩',()=>trimDialog(a,studioMode,attach),'compact'):null;
    const edit=actions(trim,choose,capture,libraryPick,bookmarkAssetButton(kind,a,{source:libraryInputSource(name)}),removeButton);
    const info=add(el('div','media-info'),summary,mediaCaption(a),metadata,edit);
    add(box,pick,add(el('div',kind==='audio'?'fileTile':'media-horizontal'),preview,info));
  }
  if(kind==='video')box.append(inlineExtractionBar(extraction,receive));
  return box;
}
// The asset library owns independent copies of media. Drafts detach them on
// import so deleting a library entry does not break an unfinished creation.
const libraryTypes={all:'全部',text:'文本',image:'图片',video:'视频',audio:'音频'};
const librarySmart={__all__:'全部素材',__starred__:'★ 星标收藏',__unfiled__:'未分类'};
const libraryData=()=>state.library||{version:1,folders:[],items:[]};
function libraryInputSource(taskLabel=''){
  return {module:page==='workflows'?workflowTab:engine,role:'input',taskLabel:taskLabel||(page==='workflows'?workflowTab:engine==='media'?taskNames[mediaTask]:'提示词')};
}
function libraryTreeMaps(){
  const folderById=new Map(),childrenByParent=new Map();
  for(const f of libraryData().folders){folderById.set(f.id,f);const p=f.parentId??null;if(!childrenByParent.has(p))childrenByParent.set(p,[]);childrenByParent.get(p).push(f);}
  return {folderById,childrenByParent};
}
function folderPath(id){
  const {folderById}=libraryTreeMaps(),path=[],seen=new Set();
  while(folderById.has(id)&&!seen.has(id)){seen.add(id);const f=folderById.get(id);path.unshift(f);id=f.parentId;}
  return path;
}
function descendantIds(id){
  const {childrenByParent}=libraryTreeMaps(),seen=new Set([id]),pending=[id];
  while(pending.length)for(const f of childrenByParent.get(pending.pop())||[])if(!seen.has(f.id)){seen.add(f.id);pending.push(f.id);}
  seen.delete(id);return seen;
}
function flattenFolderOptions(excludeIds=new Set()){
  const {childrenByParent}=libraryTreeMaps(),entries=[],seen=new Set();
  const visit=(parent,depth)=>{for(const f of childrenByParent.get(parent)||[]){if(seen.has(f.id)||excludeIds.has(f.id))continue;seen.add(f.id);entries.push([f.id,'　'.repeat(depth)+ (depth?'└─ ':'')+f.name]);visit(f.id,depth+1);}};
  visit(null,0);return entries;
}
function libraryFolderSelect(value,onChange,excludeIds){
  const select=el('select');select.setAttribute('aria-label','素材目录');
  const update=next=>{select.replaceChildren(...[['','未分类 / 根目录'],...flattenFolderOptions(excludeIds)].map(([id,name])=>{const o=el('option','',name);o.value=id;return o;}));select.value=next||'';};
  update(value);select.addEventListener('change',()=>onChange(select.value||null));select.addEventListener('input',()=>onChange(select.value||null));
  select.refresh=update;return select;
}
function realLibraryFolder(id){return libraryData().folders.some(f=>f.id===id)?id:null;}
function revealLibraryFolder(view,id){for(const f of folderPath(id).slice(0,-1))view.expanded.add(f.id);}
function selectLibraryFolder(id){libraryUI.folderId=id;revealLibraryFolder(libraryUI,id);}
async function libraryMutation(path,body,method='POST'){
  const result=await api('library/'+path,body,method);state.library=result.library;
  if(page==='library')render();return result;
}
function libraryFolderDialog(folder=null,parentId=null,onSaved){
  const data={name:folder?.name||'',parentId:folder?folder.parentId:parentId},form=el('div','stack');
  const excluded=folder?new Set([folder.id,...descendantIds(folder.id)]):new Set();
  const name=field('目录名称',data,'name',{maxLength:80}),parent=libraryFolderSelect(data.parentId,id=>data.parentId=id,excluded);
  add(form,name,add(el('label','field'),el('span','','上级目录'),parent),button('确认',async b=>{
    if(!data.name.trim())throw Error('请输入目录名称');b.disabled=true;
    try{const result=await libraryMutation(folder?'folders/'+folder.id:'folders',data,folder?'PUT':'POST');
      if(libraryModalActive(form)){closeDialog();if(onSaved)onSaved(result.folder);else{selectLibraryFolder(result.folder.id);if(page==='library')render();}}
    }finally{b.disabled=false;}
  },'primary'));
  openLibraryModal(folder?'重命名 / 移动目录':'新建目录',form);
}
function deleteLibraryFolder(folder){
  const data={mode:'move_to_parent'},form=el('div','stack');
  add(form,hint('删除「'+folder.name+'」？'),field('删除方式',data,'mode',{options:{move_to_parent:'仅删除目录，内容移至上级',delete_all:'删除目录及所有子目录和素材',reject_nonempty:'仅允许删除空目录'}}),
    button('确认删除',async b=>{b.disabled=true;try{
      const affected=libraryUI.folderId===folder.id||data.mode==='delete_all'&&descendantIds(folder.id).has(libraryUI.folderId);
      await libraryMutation('folders/'+folder.id,data,'DELETE');if(affected)selectLibraryFolder(folder.parentId||'__unfiled__');if(libraryModalActive(form))closeDialog();if(page==='library')render();
    }finally{b.disabled=false;}},'danger'));
  openLibraryModal('删除目录',form);
}
const libraryDragType='text/x-prism-library-item';
function renderFolderTree({selectedId,expanded,countsByFolder,totalCount,starredCount,unfiledCount,onSelect,onRefresh,onCreateFolder,onRenameFolder,onDeleteFolder,onDropItem,readOnly=false}){
  const tree=el('div','library-tree'),{childrenByParent}=libraryTreeMaps(),seen=new Set();
  const drop=(node,id)=>{if(!readOnly&&onDropItem){node.addEventListener('dragover',e=>{if(Array.from(e.dataTransfer.types||[]).includes(libraryDragType)){e.preventDefault();node.classList.add('drag');}});node.addEventListener('dragleave',()=>node.classList.remove('drag'));node.addEventListener('drop',async e=>{const item=e.dataTransfer.getData(libraryDragType);if(!item)return;e.preventDefault();e.stopPropagation?.();node.classList.remove('drag');try{await onDropItem(item,id);}catch(err){toast(err.message);}});}};
  for(const [id,name] of Object.entries(librarySmart)){
    const entry=add(el('div','library-tree-row'+(selectedId===id?' selected':'')),button(name,()=>onSelect(id),'library-tree-label'),badge(({__all__:totalCount,__starred__:starredCount,__unfiled__:unfiledCount})[id]));
    if(id==='__unfiled__')drop(entry,null);tree.append(entry);
  }
  const visit=(parent,depth)=>{for(const f of childrenByParent.get(parent)||[]){
    if(seen.has(f.id))continue;seen.add(f.id);const children=childrenByParent.get(f.id)||[],open=expanded.has(f.id),entry=el('div','library-tree-row'+(selectedId===f.id?' selected':''));
    entry.style.paddingLeft=(8+depth*13)+'px';
    const toggle=button(open?'▾':'▸',()=>{if(open)expanded.delete(f.id);else expanded.add(f.id);onRefresh();},'library-tree-toggle');toggle.disabled=!children.length;toggle.setAttribute('aria-label',safe((open?'收起 ':'展开 ')+f.name));toggle.setAttribute('aria-expanded',String(open));
    add(entry,toggle,button(f.name,()=>onSelect(f.id),'library-tree-label'),badge(countsByFolder.get(f.id)||0));
    if(!readOnly){for(const [caption,action,title] of [['+',()=>onCreateFolder(f.id),'新建子目录'],['✎',()=>onRenameFolder(f),'重命名 / 移动'],['×',()=>onDeleteFolder(f),'删除目录']]){const b=button(caption,action,'library-tree-icon');b.title=title;b.setAttribute('aria-label',title+' '+safe(f.name));entry.append(b);}}
    drop(entry,f.id);tree.append(entry);if(open)visit(f.id,depth+1);
  }};
  visit(null,0);return tree;
}
function libraryMatchesFolder(item,view,descendants){
  if(view.folderId==='__all__')return true;if(view.folderId==='__starred__')return !!item.favorite;
  if(view.folderId==='__unfiled__')return !item.folderId;
  return item.folderId===view.folderId||view.includeSubfolders&&(descendants||descendantIds(view.folderId)).has(item.folderId);
}
function librarySearch(item,query){const q=query.trim().toLocaleLowerCase();return !q||[item.title,item.text,...(item.tags||[]),item.source?.taskLabel,folderPath(item.folderId).map(f=>f.name).join('/')].some(v=>String(v??'').toLocaleLowerCase().includes(q));}
function libraryCounts(items){
  const counts=new Map();for(const i of items)for(const f of folderPath(i.folderId))counts.set(f.id,(counts.get(f.id)||0)+1);return counts;
}
function libraryMediaAsset(item){
  if(item.available===false||!/^\/media\/library\/[A-Za-z0-9_.-]+$/.test(item.url||''))return null;
  return {...item,name:item.title||item.filename};
}
async function detachedLibraryAsset(item){
  const asset=libraryMediaAsset(item);if(!asset)throw Error('素材文件已不可用');const local=await localAsset(asset);return {...local,mime:item.mime||local.mime,name:asset.name,libraryItemId:item.id,text:item.text};
}
async function prepareLibraryAsset(asset,kind,prepare=0){
  const blob=await assetBlob(asset),converted=await fileToAsset(blob,kind,prepare);
  if(asset.libraryItemId&&asset.url?.startsWith('blob:'))URL.revokeObjectURL(asset.url);
  return {...converted,name:asset.name,libraryItemId:asset.libraryItemId,text:asset.text};
}
function libraryPreview(item){
  if(item.type==='text')return add(el('div','library-text-preview'),el('p','',String(item.text||'').slice(0,320)),hint((item.text||'').length+' 字'));
  const asset=libraryMediaAsset(item);return asset?mediaPreview(asset,item.type):hint('媒体文件已不可用','warning');
}
function bookmarkText(text,options={}){
  if(!String(text??'').trim()){toast('请输入文本后再收藏');return;}
  openSaveToLibraryDialog({type:'text',text,...options});
}
function bookmarkAssetButton(type,asset,options={}){
  return button('☆ 收藏',()=>openSaveToLibraryDialog({type,title:asset.name||asset.filename,asset,text:asset.text||'',source:libraryInputSource(),...options}),'compact');
}
function libraryTextEditor(name,obj,key,opts={}){
  const editor=field(name,obj,key,{area:true,...opts}),input=editor.querySelector('textarea');
  const insert=(value,replace)=>{obj[key]=safe(replace?value:[obj[key],value].filter(Boolean).join('\n'));input.value=obj[key];opts.onInput?.(obj[key]);};
  return add(el('div'),editor,row(button('从素材库导入',()=>openLibraryPicker({type:'text',onPickText:insert}),'compact'),button('☆ 收藏',()=>bookmarkText(opts.bookmarkValue?.()??obj[key],{source:libraryInputSource(name)}),'compact')));
}
function openSaveToLibraryDialog(options){
  const {type,item,asset,fromArtifact,fromReference,source,tags}=options;
  const remembered=Object.hasOwn(options,'defaultFolderId')?options.defaultFolderId:libraryUI.lastFolderByType[type];
  const data={title:item?.title??options.title??'',text:item?.text??options.text??'',folderId:item?item.folderId:realLibraryFolder(remembered),favorite:item?.favorite??true,tags:(item?.tags||tags||[]).join(', ')};
  const form=el('div','stack'),preview=el('div','library-save-preview');let replacement=null;
  const sourceFile=fromArtifact||fromReference,sourcePreview=typeof sourceFile==='string'&&/^[A-Za-z0-9_.-]+$/.test(sourceFile)?{url:'/media/'+(fromArtifact?'artifacts/':'references/')+sourceFile,name:data.title||sourceFile}:null;
  const draw=()=>{const media=replacement||asset||(item&&libraryMediaAsset(item))||sourcePreview;preview.replaceChildren(type==='text'?libraryPreview({type,text:data.text}):media?mediaPreview(media,type):hint('使用已保存的媒体文件'));};draw();
  const select=libraryFolderSelect(data.folderId,id=>data.folderId=id);
  const addFolder=button('+ 新建目录',()=>libraryFolderDialog(null,data.folderId,folder=>{data.folderId=folder.id;select.refresh(folder.id);}), 'compact');
  add(form,row(badge(libraryTypes[type])),preview,field('标题',data,'title'),add(el('label','field'),el('span','','保存目录'),row(select,addFolder)),
    field(type==='text'?'正文内容':'说明 / 提示词 / 原文（可选）',data,'text',{area:true,maxLength:type==='text'?200000:20000,onInput:()=>{if(type==='text')draw();}}),
    field('标签（逗号或空格分隔）',data,'tags'),check('★ 设为星标收藏',data,'favorite'));
  if(item&&type!=='text'){
    const pick=el('input');pick.type='file';pick.accept=type+'/*';pick.hidden=true;pick.onchange=async()=>{try{if(pick.files[0]){replacement=await fileToAsset(pick.files[0],type);draw();}}catch(e){toast(e.message);}finally{pick.value='';}};
    add(form,pick,button('替换媒体文件',()=>pick.click(),'compact'));
  }
  form.append(button(item?'保存修改':'收藏到素材库',async b=>{
    b.disabled=true;try{
      const originalTags=item?.tags||tags||[],tagList=data.tags===originalTags.join(', ')?originalTags:data.tags.split(/[,，]/.test(data.tags)?/[,，]+/:/\s+/);
      const body={title:data.title,folderId:data.folderId,favorite:data.favorite,text:data.text,tags:[...new Set(tagList.map(t=>t.trim()).filter(Boolean))]};
      if(!item)Object.assign(body,{type,source:source||{role:'import'}});
      if(type!=='text'&&(!item||replacement)){
        if(!replacement&&fromArtifact)body.fromArtifact=fromArtifact;
        else if(!replacement&&fromReference)body.fromReference=fromReference;
        else {const a=replacement||asset;if(!a)throw Error('请选择媒体文件');const blob=await assetBlob(a);Object.assign(body,{mime:a.mime||blob.type,dataBase64:await b64(blob)});}
      }
      await libraryMutation(item?'items/'+item.id:'items',body,item?'PUT':'POST');libraryUI.lastFolderByType[type]=data.folderId;if(libraryModalActive(form))closeDialog();toast(item?'已保存修改':'已收藏到素材库');
    }finally{b.disabled=false;}
  },'primary'));
  openLibraryModal(item?'编辑素材':'收藏到素材库',form);
}
function moveLibraryItem(item){
  const data={folderId:item.folderId},form=el('div','stack');
  add(form,hint(item.title),libraryFolderSelect(data.folderId,id=>data.folderId=id),button('确认移动',async b=>{b.disabled=true;try{await libraryMutation('items/'+item.id,data,'PUT');if(libraryModalActive(form))closeDialog();}finally{b.disabled=false;}},'primary'));
  openLibraryModal('移动素材',form);
}
function libraryCard(item,pickerActions=null){
  const tile=el('article','library-asset'),preview=el('div','library-asset-preview');
  add(preview,libraryPreview(item));
  const star=button(item.favorite?'★':'☆',()=>libraryMutation('items/'+item.id,{favorite:!item.favorite},'PUT'),'compact library-star'+(item.favorite?' starred':''));star.setAttribute('aria-label',item.favorite?'取消星标':'设为星标');
  const path=folderPath(item.folderId).map(f=>f.name).join(' / ')||'未分类';
  add(tile,preview,add(el('div','library-asset-head'),el('h3','',item.title),pickerActions?badge(item.favorite?'★':'☆'):star),
    row(badge(libraryTypes[item.type]),badge(path),item.source?.role?badge(({input:'输入',output:'输出',import:'导入'})[item.source.role]||item.source.role):null),
    item.tags?.length?add(el('div','library-tags'),...item.tags.map(t=>badge(t))):null,
    item.type==='text'?details('查看全文',el('pre','resulttext',item.text)):item.text?details('查看备注',el('pre','resulttext',item.text)):null);
  if(pickerActions){tile.append(pickerActions);return tile;}
  tile.draggable=true;tile.addEventListener('dragstart',e=>{e.dataTransfer.setData(libraryDragType,item.id);e.dataTransfer.effectAllowed='move';});
  const asset=item.type==='text'?null:libraryMediaAsset(item),use=button('使用',()=>useLibraryItem(item),'compact primary');use.disabled=item.type!=='text'&&!asset;
  const extension=item.filename?.match(/\.[^.]+$/)?.[0]||'',downloadName=item.title?.endsWith(extension)?item.title:(item.title||'素材')+extension;
  add(tile,actions(item.type==='text'?button('复制',()=>copyText(item.text),'compact'):asset?download({...asset,filename:downloadName}):null,use,
    button('编辑',()=>openSaveToLibraryDialog({type:item.type,item}),'compact'),button('移动',()=>moveLibraryItem(item),'compact'),
    button('删除',async()=>{if(confirm('删除素材「'+safe(item.title)+'」？'))await libraryMutation('items/'+item.id,{},'DELETE');},'compact danger')));
  return tile;
}
function libraryFileKind(file){
  if(/\.(txt|md)$/i.test(file.name||'')||file.type==='text/plain'||file.type==='text/markdown')return 'text';
  const ext=file.name?.split('.').pop()?.toLowerCase();
  if(['mp3','wav','flac','m4a','aac','ogg','amr'].includes(ext))return 'audio';
  const kind=file.type?.split('/')[0];if(['image','video','audio'].includes(kind))return kind;
  if(['jpg','jpeg','png','webp','gif'].includes(ext))return 'image';if(['mp4','mov','webm'].includes(ext))return 'video';
  throw Error('请选择文本、图片、视频或音频文件');
}
async function importLibraryFiles(files,folderId){
  let count=0;const errors=[];
  for(const file of files)try{
    const type=libraryFileKind(file),body={type,title:file.name,folderId,favorite:true,source:{role:'import'}};
    if(type==='text')body.text=await file.text();else{const asset=await fileToAsset(file,type);Object.assign(body,{mime:asset.mime,dataBase64:await b64(asset.blob)});URL.revokeObjectURL(asset.url);}
    await libraryMutation('items',body);count++;
  }catch(e){errors.push(e.message);}
  toast('已导入 '+count+' 个素材'+(errors.length?' · '+errors.length+' 个失败：'+errors[0]:''));
}
function libraryBrowser(view,{readOnly=false,pickerActions}={}){
  const layout=el('div','library-layout'),sidebar=el('aside','library-sidebar'),main=el('div','library-main'),tree=el('div'),bar=el('div'),crumb=el('div','library-breadcrumbs'),grid=el('div','library-grid');
  const select=id=>{view.folderId=id;revealLibraryFolder(view,id);refresh();};
  const search=field('搜索素材',view,'query',{placeholder:'标题、正文、标签、来源…',onInput:()=>refreshGrid()});
  const refreshGrid=()=>{
    const descendants=descendantIds(view.folderId),items=libraryData().items.filter(i=>(view.type==='all'||i.type===view.type)&&libraryMatchesFolder(i,view,descendants)&&(!view.favoriteOnly||i.favorite)&&librarySearch(i,view.query));
    grid.replaceChildren(...(items.length?items.map(i=>libraryCard(i,pickerActions?.(i))):[hint('没有符合条件的素材，可调整筛选或导入新素材。')]));
  };
  const refresh=()=>{
    if(!Object.hasOwn(librarySmart,view.folderId)&&!realLibraryFolder(view.folderId))view.folderId='__all__';
    const items=libraryData().items,typed=items.filter(i=>view.type==='all'||i.type===view.type);
    tree.replaceChildren(renderFolderTree({selectedId:view.folderId,expanded:view.expanded,countsByFolder:libraryCounts(typed),totalCount:typed.length,starredCount:typed.filter(i=>i.favorite).length,unfiledCount:typed.filter(i=>!i.folderId).length,
      onSelect:select,onRefresh:refresh,readOnly,onCreateFolder:id=>libraryFolderDialog(null,id),onRenameFolder:f=>libraryFolderDialog(f),onDeleteFolder:deleteLibraryFolder,
      onDropItem:(id,folderId)=>libraryMutation('items/'+id,{folderId},'PUT')}));
    const path=folderPath(view.folderId);crumb.replaceChildren(button('全部素材',()=>select('__all__'),'compact'),...(path.length?path.map(f=>button(f.name,()=>select(f.id),'compact')):view.folderId==='__all__'?[]:[badge(librarySmart[view.folderId])]));
    if(!readOnly&&path.length){const current=path.at(-1);add(crumb,button('编辑目录',()=>libraryFolderDialog(current),'compact'),button('删除目录',()=>deleteLibraryFolder(current),'compact danger'));}
    const descendants=descendantIds(view.folderId),folderItems=items.filter(i=>libraryMatchesFolder(i,view,descendants));
    bar.replaceChildren(...(!readOnly?[choices(Object.fromEntries(Object.entries(libraryTypes).map(([k,v])=>[k,v+' ('+folderItems.filter(i=>k==='all'||i.type===k).length+')'])),view.type,k=>{view.type=k;refresh();})]:[]),
      row(check('★ 仅星标',view,'favoriteOnly',refreshGrid),realLibraryFolder(view.folderId)?check('含子目录',view,'includeSubfolders',refresh):null));
    refreshGrid();
  };
  add(sidebar,label('目录'),tree);add(main,crumb,bar,search,grid);add(layout,sidebar,main);revealLibraryFolder(view,view.folderId);refresh();
  if(!readOnly){main.addEventListener('dragover',e=>{if(Array.from(e.dataTransfer.types||[]).includes('Files')){e.preventDefault();main.classList.add('drag');}});main.addEventListener('dragleave',()=>main.classList.remove('drag'));main.addEventListener('drop',async e=>{if(!e.dataTransfer.files?.length)return;e.preventDefault();main.classList.remove('drag');await importLibraryFiles(Array.from(e.dataTransfer.files),realLibraryFolder(view.folderId));});}
  return {layout,refresh,refreshGrid};
}
function libraryPageView(){
  const pane=el('div'),pick=el('input');pick.type='file';pick.multiple=true;pick.hidden=true;pick.accept='text/plain,.txt,.md,image/*,video/*,audio/*,.m4a,.amr,.webm';
  pick.onchange=async()=>{try{await importLibraryFiles(Array.from(pick.files),realLibraryFolder(libraryUI.folderId));}finally{pick.value='';}};
  const items=libraryData().items;
  add(pane,hero('LIBRARY / 素材库','你的创作素材','收藏提示词、参考图、视频与音色，在所有创作模块中复用。'),
    row(button('+ 新建文本',()=>openSaveToLibraryDialog({type:'text',defaultFolderId:realLibraryFolder(libraryUI.folderId),source:{role:'import'}}),'primary'),button('+ 导入文件',()=>pick.click()),button('+ 新建目录',()=>libraryFolderDialog(null,realLibraryFolder(libraryUI.folderId))),pick,
      badge(items.length+' 个素材 · '+bytes(items.reduce((n,i)=>n+(i.size||0),0)))),libraryBrowser(libraryUI).layout);
  return pane;
}
function openLibraryPicker({type,multiple=false,capacity=1,title,onPick,onPickText}){
  const limit=Math.max(0,Number(capacity)||0),selected=new Map(),counter=badge('已选 0 / '+limit),form=el('div','stack');
  const view={folderId:realLibraryFolder(libraryUI.lastFolderByType[type])||'__all__',type,query:'',favoriteOnly:false,includeSubfolders:true,expanded:new Set(libraryUI.expanded)};
  let busy=false;const finish=async items=>{if(busy||!items.length)return;busy=true;try{
    const assets=await Promise.all(items.map(detachedLibraryAsset));
    if(!libraryModalActive(form)){for(const a of assets)URL.revokeObjectURL(a.url);return;}
    closeDialog();await onPick?.(multiple?assets:assets[0],multiple?items:items[0]);
  }finally{busy=false;}};
  const confirmButton=button('确认导入',()=>finish([...selected.values()]),'primary');confirmButton.disabled=true;
  const update=()=>{counter.textContent='已选 '+selected.size+' / '+limit;confirmButton.disabled=!selected.size;};
  const pickerActions=item=>{
    if(type==='text')return row(...[['追加',false],['替换',true]].map(([name,replace])=>button(name,()=>{closeDialog();return onPickText?.(item.text,replace,item);},'compact')));
    if(!multiple){const b=button('选择',()=>finish([item]),'compact primary');b.disabled=item.available===false||!limit;return b;}
    const choice={selected:selected.has(item.id)},control=check('选择',choice,'selected',value=>{
      if(value&&selected.size>=limit){choice.selected=false;control.querySelector('input').checked=false;toast('最多选择 '+limit+' 个素材');return;}
      if(value)selected.set(item.id,item);else selected.delete(item.id);update();
    });control.querySelector('input').disabled=item.available===false||!limit;return control;
  };
  add(form,libraryBrowser(view,{readOnly:true,pickerActions}).layout,type!=='text'&&multiple?row(counter,confirmButton):null);
  openLibraryModal(title||'从素材库导入 · '+libraryTypes[type],form,true);
}
async function addLibraryCast(d,assets,items){
  const limit=castCapacity(d);for(let i=0;i<Math.min(limit,assets.length);i++){
    const image=await prepareLibraryAsset(assets[i],'image',3000000),item=items[i];
    if(!castCapacity(d))break;d.cast.push({id:uid(),name:item.title||defaultCharacterName(image.name,d.cast.length+1),description:item.text||'',image});
  }render();
}
function useLibraryItem(item){
  const form=el('div','stack'),type=item.type;
  const textTo=(obj,key,next)=>()=>{obj[key]=[obj[key],item.text].filter(Boolean).join('\n');next();};
  const create=next=>{engine=next;closeDialog();navigate('create');};
  const workflow=next=>{workflowTab=next;if(next==='kids')kids.tab='story';closeDialog();navigate('workflows');};
  const media=(task,slot)=>async()=>{const d=draft(task),asset=await detachedLibraryAsset(item);d.slots[slot]=await prepareLibraryAsset(asset,type,type==='image'?(task==='video.studio'?8000000:3000000):0);d.consent=false;
    if(task==='tts'){d.ttsMode='clone';d.prompt_text=(item.text||'').slice(0,1000);}if(task==='reference_video'&&d.profile==='depth')d.profile='';if(task==='video.studio'&&d.mode==='upscale')d.mode='swap';mediaTask=task;create('media');};
  const action=(label,fn)=>button(label,fn,'compact');
  if(type==='text')add(form,action('CodexTask 提示词',textTo(codex,'prompt',()=>create('codex'))),action('本地模型提示词',textTo(llm,'prompt',()=>create('llm'))),
    ...[...generation,'tts','segment'].map(t=>action('媒体工坊 · '+taskNames[t],textTo(draft(t),'prompt',()=>{mediaTask=t;create('media');}))),
    action('导演分镜 · 第一镜',()=>{if(!director.shots.length)director.shots.push({prompt:'',frames:124,characterIds:[]});textTo(director.shots[0],'prompt',()=>workflow('director'))();}),
    action('小朋友故事创意',textTo(kids,'premise',()=>workflow('kids'))),action('剧本创意',textTo(script,'premise',()=>workflow('script'))));
  if(type==='image')add(form,action('CodexTask 参考图',async()=>{codex.images.push(await detachedLibraryAsset(item));create('codex');}),
    ...[['image_to_video','image'],['reference_video','ref0'],['image_to_image','image'],['multi_image','actor'],['multi_image','partner'],['first_last','first'],['first_last','last'],['image_upscale','image'],['depth','image'],['pose','image'],['segment','image'],['motion_transfer','actor'],['video.studio','ref0']].map(([t,s])=>action(taskNames[t]+' · '+slotLabel(s),media(t,s))),
    ...[[director,'director','导演角色'],[kids,'kids','小朋友角色'],[script,'script','剧本角色']].map(([d,w,name])=>action(name,async()=>{if(!castCapacity(d))throw Error('最多八位参考角色（含已预留槽位）');await addLibraryCast(d,[await detachedLibraryAsset(item)],[item]);workflow(w);} )));
  if(type==='video')add(form,...['extend_video','motion_transfer','video.studio','video_upscale'].map(t=>action(taskNames[t],media(t,'video'))));
  if(type==='audio')add(form,action('TTS 参考音色克隆',media('tts','audio')),action('语音识别 (ASR)',media('asr','audio')));
  openLibraryModal('使用素材 · '+item.title,form);
}
function gallery(assets,start=0) {
  const d=$('gallery');if(d.open)d.close();
  let idx=start,zoom=1,rotation=0,x=0,y=0,drag=null;
  const image=el('img'),view=add(el('div','viewport'),image),info=badge('');
  const dl=el('a','button','下载原图');dl.setAttribute('download','');nativeDownload(dl);
  function transform(){image.style.transform='translate('+x+'px,'+y+'px) rotate('+rotation+'deg) scale('+zoom+')';}
  function show(){const a=assets[idx];image.src=assetURL(a);image.alt=safe(a.name||'图片');info.textContent=(idx+1)+' / '+assets.length;dl.href=image.src;dl.download=safe(a.name||a.filename||'prism-image');zoom=1;rotation=0;x=y=0;transform();}
  function move(n){idx=(idx+n+assets.length)%assets.length;show();}
  const toolbar=row(button('←',()=>move(-1)),info,button('→',()=>move(1)),button('放大',()=>{zoom=Math.min(8,zoom*1.2);transform();}),button('缩小',()=>{zoom=Math.max(.2,zoom/1.2);transform();}),button('旋转 90°',()=>{rotation+=90;transform();}),button('重置',show),dl,button('关闭',()=>d.close()));
  d.replaceChildren(add(el('div','gallery-surface'),toolbar,view));
  view.onwheel=e=>{e.preventDefault();zoom=Math.max(.2,Math.min(8,zoom*Math.exp(-e.deltaY*.002)));transform();};
  const distance=e=>Math.hypot(e.clientX-drag.startX,e.clientY-drag.startY);
  view.onpointerdown=e=>{
    drag={id:e.pointerId,startX:e.clientX,startY:e.clientY,x,y,blank:e.target===view&&zoom<=1.01&&!drag};
    view.setPointerCapture(e.pointerId);
  };
  view.onpointermove=e=>{
    if(!drag||drag.id!==e.pointerId)return;
    if(distance(e)>=6)drag.blank=false;
    x=drag.x+e.clientX-drag.startX;y=drag.y+e.clientY-drag.startY;transform();
  };
  view.onpointerup=e=>{
    if(!drag||drag.id!==e.pointerId)return;
    const dismiss=drag.blank&&e.target===view&&zoom<=1.01&&distance(e)<6;
    drag=null;
    if(dismiss)d.close();
  };
  view.onpointercancel=()=>{drag=null;};
  image.draggable=false;
  d.onkeydown=e=>{if(e.key==='ArrowLeft')move(-1);if(e.key==='ArrowRight')move(1);};
  show();d.showModal();
}
async function camera(kind,receive,resume) {
  if(!navigator.mediaDevices?.getUserMedia)throw Error('当前浏览器不支持相机');
  let stream=await navigator.mediaDevices.getUserMedia({video:true,audio:kind==='video'});
  const video=el('video');video.srcObject=stream;video.muted=true;video.playsInline=true;await video.play();
  const controls=row(),status=hint('相机已开启');let recorder,timer,started=0,closed=false;
  const cleanup=()=>{closed=true;if(recorder?.state==='recording')recorder.stop();stream.getTracks().forEach(t=>t.stop());clearInterval(timer);
    if(resume)queueMicrotask(()=>{if(!$('dialog').open)resume();});
  };
  const finish=async a=>{await receive(a);closeDialog();};
  if(kind==='image')controls.append(button('拍照并使用',async()=>{const c=el('canvas');c.width=video.videoWidth;c.height=video.videoHeight;c.getContext('2d').drawImage(video,0,0);await finish(fileAsset(await new Promise(r=>c.toBlob(r,'image/jpeg',.95)),'相机照片.jpg'));},'primary'));
  else{
    if(!window.MediaRecorder){cleanup();throw Error('当前浏览器不支持视频录制');}
    controls.append(button('开始录像',b=>{
      const mime=['video/mp4','video/webm;codecs=vp8,opus','video/webm'].find(v=>MediaRecorder.isTypeSupported(v));
      recorder=new MediaRecorder(stream,mime?{mimeType:mime}:{});const chunks=[];
      recorder.ondataavailable=e=>{if(e.data.size)chunks.push(e.data);};
      recorder.onstop=async()=>{clearInterval(timer);if(closed)return;const type=recorder.mimeType.split(';')[0];try{await finish(fileAsset(new Blob(chunks,{type}),'相机录像.'+(type.includes('mp4')?'mp4':'webm')));}catch(e){toast(e.message);}};
      recorder.start();started=Date.now();b.disabled=true;timer=setInterval(()=>status.textContent='录制中 '+((Date.now()-started)/1000).toFixed(1)+' 秒',200);
    },'primary'),button('结束并使用',()=>{if(recorder?.state==='recording')recorder.stop();}));
  }
  openDialog(kind==='image'?'相机拍照':'相机录像',add(el('div','stack'),video,status,controls),cleanup);
}
function wavBlob(chunks,sampleRate) {
  const count=chunks.reduce((n,c)=>n+c.length,0),source=new Float32Array(count);let at=0;
  for(const c of chunks){source.set(c,at);at+=c.length;}
  const length=Math.floor(count*16000/sampleRate),buf=new ArrayBuffer(44+length*2),v=new DataView(buf);
  const str=(p,s)=>{for(let i=0;i<s.length;i++)v.setUint8(p+i,s.charCodeAt(i));};
  str(0,'RIFF');v.setUint32(4,36+length*2,true);str(8,'WAVE');str(12,'fmt ');v.setUint32(16,16,true);
  v.setUint16(20,1,true);v.setUint16(22,1,true);v.setUint32(24,16000,true);v.setUint32(28,32000,true);
  v.setUint16(32,2,true);v.setUint16(34,16,true);str(36,'data');v.setUint32(40,length*2,true);
  for(let i=0;i<length;i++){const a=Math.floor(i*sampleRate/16000),b=Math.max(a+1,Math.floor((i+1)*sampleRate/16000));let sum=0;for(let j=a;j<Math.min(b,count);j++)sum+=source[j];const x=Math.max(-1,Math.min(1,sum/Math.max(1,b-a)));v.setInt16(44+i*2,x<0?x*32768:x*32767,true);}
  return new Blob([buf],{type:'audio/wav'});
}
// Poll only the small ASR status endpoint, without rerendering prompt or settings input fields.
const asrPanels=new Set(),voicePanels=new Set();let asrPolling=false,asrRevision=0;
function updateAsr(status){
  state.asr=status;asrRevision++;
  for(const item of asrPanels){if(item.node.isConnected===false)asrPanels.delete(item);else item.update(status);}
  for(const item of voicePanels){if(item.node.isConnected===false)voicePanels.delete(item);else item.update();}
}
function updateVoicePack(pack){state.polish=pack.polish;updateAsr(pack.asr);}
async function pollAsr(){
  for(const item of asrPanels)if(item.node.isConnected===false)asrPanels.delete(item);
  for(const item of voicePanels)if(item.node.isConnected===false)voicePanels.delete(item);
  if(asrPolling||(!asrPanels.size&&!voicePanels.size&&!state.asr?.downloading&&!state.asr?.streaming?.downloading&&!state.polish?.downloading))return;
  asrPolling=true;const revision=asrRevision;
  try{const status=await api('local/voice-pack/status');if(revision===asrRevision)updateVoicePack(status);}catch{}finally{asrPolling=false;}
}
function asrPanel(onStatus=()=>{}){
  const node=el('div','stack');let busy=false,previous='';
  const command=async(path,method='POST')=>{
    busy=true;update(state.asr||{});
    try{updateAsr(await api('local/asr/'+path,{},method));}
    finally{busy=false;update(state.asr||{});}
  };
  function update(status){
    const signature=JSON.stringify([status,busy]);if(signature===previous)return;previous=signature;
    const ready=status.nativeAvailable&&status.downloaded&&!status.downloading;
    const title=!status.nativeAvailable?'离线引擎不可用':status.downloading?(status.cancelling?'正在取消下载…':'引擎已内置 · 正在下载'):ready?'引擎已内置 · 模型已就绪':'引擎已内置 · 未下载';
    const progress=el('progress');progress.max=100;progress.value=status.progress||0;progress.style.width='100%';
    const download=button('下载离线语音模型 (~228 MB)',()=>command('download'),'primary');
    const cancel=button('取消下载',()=>command('cancel'));
    const remove=button('删除模型',()=>{if(confirm('删除本地离线语音模型？'))return command('model','DELETE');},'danger');
    download.disabled=busy||!status.nativeAvailable||!!status.downloading;
    cancel.disabled=busy||!!status.cancelling;
    remove.disabled=busy||!!status.downloading;
    node.replaceChildren(badge(title,ready?'ready':'warn'),
      hint('首次下载校验后即可完全离线识别，中英文混合、自动标点与数字规范化；音频不上传。'),
      row(...(status.downloading?[cancel]:[status.downloaded?null:download,remove].filter(Boolean))));
    if(status.downloading)node.append(progress,hint((status.progress||0)+'% · '+bytes(status.downloadedBytes||0)+' / '+bytes(status.totalBytes||0)));
    if(status.error)node.append(hint(status.error,'warning'));
    onStatus(ready);
  }
  asrPanels.add({node,update});update(state.asr||{});return node;
}
function voiceReady(){return !!((state.asr?.nativeAvailable&&state.asr?.downloaded)||(state.asr?.streaming?.nativeAvailable&&state.asr?.streaming?.downloaded));}
function voicePackPanel(onStatus=()=>{}){
  const node=el('div','voice-pack stack');let busy=false,previous='';
  const models=()=>[
    ['1 · Zipformer 中英流式识别','local/asr/streaming',state.asr?.streaming||{}],
    ['2 · SenseVoice-Small INT8 终稿','local/asr',state.asr?.sensevoice||state.asr||{}],
    ['3 · Qwen3-0.6B Q4_K_M 润色','local/polish',state.polish||{}]
  ];
  async function command(path,method='POST'){
    busy=true;update();
    try{await api(path,{},method);updateVoicePack(await api('local/voice-pack/status'));}
    finally{busy=false;update();}
  }
  function update(){
    const items=models(),signature=JSON.stringify([items,busy]);onStatus();if(signature===previous)return;previous=signature;
    const all=button('一键下载全套端侧语音模型',()=>command('local/voice-pack/download-all'),'primary');
    all.disabled=busy||!items.some(([, ,s])=>s.nativeAvailable&&!s.downloaded&&!s.downloading);
    node.replaceChildren(hint('模型校验通过后完全离线运行，音频与文字不上传。'),all);
    for(const [title,path,s] of items){
      const status=!s.nativeAvailable?'引擎不可用':s.downloading?'正在下载…':s.downloaded?'模型已就绪':'未下载';
      const line=add(el('div','voice-model'),row(el('strong','',title),badge(status,s.downloaded?'ready':'warn')),hint(bytes(s.totalBytes||0)));
      const download=button('下载',()=>command(path+'/download')),cancel=button('取消下载',()=>command(path+'/cancel'));
      const remove=button('删除模型',()=>{if(confirm('删除此端侧模型？'))return command(path+'/model','DELETE');},'danger');
      download.disabled=busy||!s.nativeAvailable;cancel.disabled=busy||!!s.cancelling;remove.disabled=busy;
      if(s.downloading){const progress=el('progress');progress.max=100;progress.value=s.progress||0;line.append(progress,hint((s.progress||0)+'% · '+bytes(s.downloadedBytes||0)),cancel);}
      else line.append(s.downloaded?remove:download);
      if(s.error)line.append(hint(s.error,'warning'));
      node.append(line);
    }
  }
  voicePanels.add({node,update});update();return node;
}
async function localTranscribe(asset,saveToHistory=false,autoPolish=false){
  const blob=await assetBlob(asset);
  return api('local/asr/transcribe',{mime:asset.mime||blob.type,dataBase64:await b64(blob),saveToHistory,taskLabel:'离线语音识别',...(autoPolish?{autoPolish:true}:{})});
}
async function micProcessor(ctx,media,onFrame){
  const source=ctx.createMediaStreamSource(media);
  if(ctx.audioWorklet&&typeof AudioWorkletNode!=='undefined'){
    try{
      await ctx.audioWorklet.addModule('/audio-worklet.js');
      const node=new AudioWorkletNode(ctx,'prism-mic',{numberOfInputs:1,numberOfOutputs:1,outputChannelCount:[1]});
      node.port.onmessage=e=>onFrame(e.data);
      source.connect(node);node.connect(ctx.destination);return node;
    }catch{/* Older WebViews may not support the worklet; keep the fallback live. */}
  }
  const node=ctx.createScriptProcessor(2048,1,1),mute=ctx.createGain();
  mute.gain.value=1e-6;
  node.onaudioprocess=e=>onFrame(e.inputBuffer.getChannelData(0));
  source.connect(node);node.connect(mute);mute.connect(ctx.destination);return node;
}
async function recordAudio(receive,{transcribe=false,autoStart=false}={}) {
  if(!navigator.mediaDevices?.getUserMedia||!window.AudioContext)throw Error('当前浏览器不支持麦克风录音');
  const stream=await navigator.mediaDevices.getUserMedia({audio:true});
  let ctx,processor,handleFrame=()=>{};
  try{
    ctx=new AudioContext();processor=await micProcessor(ctx,stream,data=>handleFrame(data));await ctx.resume();
  }catch(e){stream.getTracks().forEach(t=>t.stop());ctx?.close().catch(()=>{});throw e;}
  let chunks=[],recording=false,started=0,asset=null,count=0,closed=false;
  const meter=el('meter');meter.min=0;meter.max=1;meter.value=0;
  const status=hint('准备录制 · 16 kHz PCM WAV · 最长 120 秒'),preview=el('div'),controls=row();
  const cleanup=()=>{closed=true;recording=false;clearInterval(timer);stream.getTracks().forEach(t=>t.stop());ctx.close().catch(()=>{});};
  const use=button(transcribe?'识别录音':'使用录音',async()=>{await useAudio();},'primary');use.disabled=true;
  function begin(){chunks=[];count=0;asset=null;recording=true;started=Date.now();start.disabled=true;stop.disabled=false;use.disabled=true;preview.replaceChildren();}
  const start=button('开始录音',begin);
  function finish(){
    if(!recording)return false;recording=false;start.disabled=false;stop.disabled=true;
    if(!count){status.textContent='录音为空，请重新录制';return false;}
    asset=fileAsset(wavBlob(chunks,ctx.sampleRate),'录音.wav');chunks=[];
    preview.replaceChildren(mediaPreview(asset,'audio'));status.textContent='录音完成 · '+bytes(asset.blob.size);use.disabled=false;return true;
  }
  async function useAudio(){
    if(!asset||closed)return;start.disabled=true;stop.disabled=true;use.disabled=true;
    if(transcribe)status.textContent='正在离线识别…';
    try{await receive(asset);if(!closed)closeDialog();}
    finally{if(!closed){start.disabled=false;use.disabled=false;status.textContent='录音已就绪，可重试';}}
  }
  const stop=button(transcribe?'停止并识别':'停止录音',async()=>{if(finish()&&transcribe)await useAudio();},transcribe?'primary':'');stop.disabled=true;
  handleFrame=data=>{
    if(closed)return;let peak=0;for(const n of data)peak=Math.max(peak,Math.abs(n));meter.value=peak;
    if(recording){const slice=data.subarray(0,Math.min(data.length,ctx.sampleRate*120-count));chunks.push(new Float32Array(slice));count+=slice.length;if(count>=ctx.sampleRate*120)finish();}
  };
  const timer=setInterval(()=>{if(recording)status.textContent='录制中 '+((Date.now()-started)/1000).toFixed(1)+' 秒 · 16 kHz WAV';},200);
  controls.append(start,stop,use);
  openDialog(transcribe?'离线语音输入 · SenseVoice-Small':'麦克风录音',add(el('div','stack'),status,meter,controls,preview),cleanup);
  if(autoStart)begin();
}
// Audio is resampled to PCM16, not a WAV header. A single promise chain
// preserves the chunk order and ensures finish follows the last audio block.
function pcm16Blob(chunks,sampleRate){return wavBlob(chunks,sampleRate).slice(44,undefined,'application/octet-stream');}
const voicePrefs={autoPolish:true};
function dictate(insert) {
  const content=el('div','stack'),status=hint('准备就绪 · 完全离线'),dot=el('span','voice-dot'),activeMic=hint('');
  const mic=el('select','voice-mic'),language=el('select','voice-language');
  mic.setAttribute('aria-label','麦克风');language.setAttribute('aria-label','识别语言');
  const option=(value,name)=>{const o=el('option','',name);o.value=value;return o;};
  language.append(option('zh','中文/中英（推荐）'),option('auto','多语自动'));language.value='zh';
  let selectedId='';try{selectedId=localStorage.getItem('prism.voice.mic')||'';}catch{}
  function setDevices(devices){
    const inputs=devices.filter(d=>d.kind==='audioinput'&&d.deviceId);
    mic.replaceChildren(option('','系统默认麦克风'),...inputs.map((d,i)=>option(d.deviceId,d.label||'麦克风 '+(i+1))));
    if(selectedId&&!inputs.some(d=>d.deviceId===selectedId))mic.append(option(selectedId,'上次选择的麦克风'));
    mic.value=selectedId;
  }
  async function refreshDevices(){
    try{const devices=await navigator.mediaDevices?.enumerateDevices?.();if(!closed&&devices)setDevices(devices);}catch{}
  }
  setDevices([]);
  const fill=el('div','voice-level-fill'),level=add(el('div','voice-level-bar'),fill),levelText=el('span','voice-level-value','0%');
  level.setAttribute('role','meter');level.setAttribute('aria-label','麦克风音量');level.setAttribute('aria-valuemin','0');level.setAttribute('aria-valuemax','100');
  const silentWarning=el('p','voice-silent-warning','未检测到麦克风声音，请在上方切换麦克风输入设备，或检查 Windows 录音音量/权限');
  silentWarning.setAttribute('role','alert');silentWarning.hidden=true;
  let started=0,maxPeak=0,intervalPeak=0;
  function setLevel(peak){
    const pct=Math.min(100,Math.round(peak*1000)/10);
    fill.style.width=pct+'%';levelText.textContent=pct+'%';level.setAttribute('aria-valuenow',String(pct));
  }
  setLevel(0);
  const committed=el('span','voice-committed'),partial=el('span','voice-partial');
  const text=add(el('div','voice-transcript'),committed,partial);text.setAttribute('aria-live','polite');
  let ctx,media,processor,sid,timer,closed=false,active=false,busy=false,queue=Promise.resolve(),queued=0,chunks=[],failure=null;
  let raw='',polished='',showRaw=false;
  let edits={raw:null,polished:null};
  const editor=el('textarea','voice-editor');editor.setAttribute('aria-label','编辑语音转写');
  editor.placeholder='识别结束后可在此编辑文字';
  const currentEdit=()=>showRaw?'raw':'polished';
  function updateEditor(){
    text.hidden=!active;editor.hidden=active;editor.disabled=busy;
    if(!active){editor.style.height='auto';editor.style.height=Math.max(120,Math.min(300,editor.scrollHeight||120))+'px';}
    for(const b of actions)b.disabled=active||busy||!editor.value.trim();
  }
  editor.addEventListener('input',()=>{edits[currentEdit()]=editor.value;updateEditor();});
  function display(result){committed.textContent=safe(result.committedText||'');partial.textContent=safe(result.partialText||'');text.scrollTop=text.scrollHeight;}
  function showFinal(){
    editor.value=edits[currentEdit()]??(showRaw?raw:polished);
    toggle.textContent=showRaw?'查看优化版':'恢复原文';toggle.disabled=active||busy||raw===polished;
    updateEditor();
  }
  function stopCapture(){active=false;clearInterval(timer);processor?.disconnect();media?.getTracks().forEach(t=>t.stop());ctx?.close().catch(()=>{});ctx=null;media=null;processor=null;dot.classList.remove('live');setLevel(0);}
  function cancel(id){if(id)api('local/asr/stream/cancel',{sessionId:id}).catch(()=>{});}
  function cleanup(){closed=true;stopCapture();cancel(sid);sid=null;}
  function flush(){
    if(active){
      setLevel(intervalPeak);intervalPeak=0;
      silentWarning.hidden=Date.now()-started<=2500||maxPeak>=.005;
    }
    if(!chunks.length||!sid||failure)return;
    const audio=pcm16Blob(chunks,ctx.sampleRate);chunks=[];
    if(!audio.size)return;
    const id=sid;queued++;
    queue=queue.then(async()=>{
      if(closed||failure)return;
      const result=await api('local/asr/stream/chunk',{sessionId:id,dataBase64:await b64(audio)});
      if(!closed)display(result);
    }).catch(e=>{failure=e;status.textContent=safe(e.message);}).finally(()=>queued--);
  }
  async function start(){
    if(busy||active||closed)return;
    busy=true;begin.disabled=true;mic.disabled=true;language.disabled=true;toggle.disabled=true;for(const b of actions)b.disabled=true;
    raw=polished='';showRaw=false;edits={raw:null,polished:null};display({});showFinal();failure=null;queue=Promise.resolve();chunks=[];
    status.textContent='正在启动离线识别…';activeMic.textContent='';silentWarning.hidden=true;maxPeak=intervalPeak=0;
    try{
      if(!navigator.mediaDevices?.getUserMedia||!window.AudioContext)throw Error('当前浏览器不支持麦克风录音');
      const capture=await navigator.mediaDevices.getUserMedia({audio:{deviceId:selectedId?{exact:selectedId}:undefined,echoCancellation:true,noiseSuppression:true,autoGainControl:true,channelCount:1}});
      if(closed){capture.getTracks().forEach(t=>t.stop());return;}media=capture;
      activeMic.textContent='当前麦克风：'+(media.getAudioTracks?.()[0]?.label||'系统默认麦克风');
      refreshDevices();
      const result=await api('local/asr/stream/start',{language:language.value});if(closed){cancel(result.sessionId);return;}sid=result.sessionId;
      const audioCtx=ctx=new AudioContext();
      const node=await micProcessor(audioCtx,media,data=>{
        if(!active)return;
        let peak=0;for(const n of data)peak=Math.max(peak,Math.abs(n));
        maxPeak=Math.max(maxPeak,peak);intervalPeak=Math.max(intervalPeak,peak);
        chunks.push(new Float32Array(data));
        if(queued>40||failure){failure ||= Error('实时识别积压，请重新开始');finish().catch(e=>toast(e.message));}
      });
      if(closed){node.disconnect();return;}processor=node;await audioCtx.resume();
      if(closed)return;active=true;started=Date.now();dot.classList.add('live');stop.disabled=false;status.textContent='正在聆听 · 实时转写';
      timer=setInterval(flush,120);
    }catch(e){stopCapture();cancel(sid);sid=null;status.textContent=safe(e.message);}
    finally{busy=false;mic.disabled=false;language.disabled=active;begin.disabled=active||!voiceReady();showFinal();}
  }
  async function finish(){
    if(!active||busy)return;busy=true;stop.disabled=true;begin.disabled=true;mic.disabled=true;language.disabled=true;
    try{
      flush();stopCapture();updateEditor();status.textContent='正在生成终稿…';await queue;
      if(closed)return;if(failure)throw failure;
      const result=await api('local/asr/stream/finish',{sessionId:sid});sid=null;if(closed)return;
      raw=polished=result.rawText;showFinal();const latency='终稿 '+result.seconds.toFixed(2)+'s';
      if(voicePrefs.autoPolish&&raw){
        status.textContent=latency+' · 正在端侧优化…';
        try{const p=await api('local/polish/run',{text:raw,mode:'auto'});if(closed)return;polished=p.polishedText||raw;
          status.textContent=latency+' · 优化 '+p.seconds.toFixed(2)+'s · '+(p.engine==='rule'?'规则清理':'Qwen3-0.6B');
        }catch{polished=result.ruleCleanedText||raw;status.textContent=latency+' · 规则清理';}
      }else status.textContent=raw?latency:'未识别到文字，请重试';
    }catch(e){cancel(sid);sid=null;status.textContent=safe(e.message);}
    finally{busy=false;if(!closed){mic.disabled=language.disabled=false;begin.disabled=!voiceReady();showFinal();}}
  }
  const begin=button('开始说话',start,'primary'),stop=button('停止',finish,'primary');stop.disabled=true;
  const toggle=button('恢复原文',()=>{showRaw=!showRaw;showFinal();});toggle.disabled=true;
  const actions=[
    button('一键插入提示词',()=>{insert(editor.value);closeDialog();},'primary'),
    button('替换提示词',()=>{insert(editor.value,true);closeDialog();}),
    button('复制',()=>copyText(editor.value))
  ];showFinal();
  const warm=()=>{if(voicePrefs.autoPolish&&state.polish?.downloaded&&state.polish?.nativeAvailable)api('local/polish/warmup',{}).catch(()=>{});};
  const warmAsr=()=>api('local/asr/warmup',{language:language.value}).catch(()=>{});
  mic.onchange=()=>{selectedId=mic.value;try{localStorage.setItem('prism.voice.mic',selectedId);}catch{}if(active)finish().catch(e=>toast(e.message));};
  language.onchange=warmAsr;
  const packs=voicePackPanel(()=>{begin.disabled=busy||active||!voiceReady();});
  add(content,add(el('label','field'),el('span','','麦克风'),mic),row(el('span','hint','识别语言'),language),
    row(dot,status,activeMic),row(level,levelText),silentWarning,text,editor,row(begin,stop,toggle),check('说完自动优化 (Qwen3-0.6B)',voicePrefs,'autoPolish',warm),row(...actions),
    details('端侧语音套件 · 模型管理',packs));
  const packDetails=content.children[content.children.length-1];packDetails.open=!(state.asr?.downloaded&&state.asr?.streaming?.downloaded&&state.polish?.downloaded);
  openDialog('🎙 语音输入',content,cleanup);warmAsr();warm();refreshDevices();pollAsr();
}
function trimDialog(asset,studioMode,receive) {
  const {maxDuration}=videoLimits(studioMode);
  const pv=mediaPreview(asset,'video'),settings={startSec:0,endSec:0},info=hint('读取视频信息…'),content=el('div','stack');
  const startSlider=el('input'),endSlider=el('input');
  for(const slider of [startSlider,endSlider]){slider.type='range';slider.min=0;slider.max=1;slider.step=.01;slider.style.width='100%';}
  startSlider.setAttribute('aria-label','裁剪起点');endSlider.setAttribute('aria-label','裁剪终点');
  const end=field('结束（秒）',settings,'endSec',{type:'number',number:true,step:.01,onInput:v=>{endSlider.value=v;}});
  const start=field('开始（秒）',settings,'startSec',{type:'number',number:true,step:.01,onInput:v=>{startSlider.value=v;pv.currentTime=v;}});
  startSlider.oninput=()=>{settings.startSec=Number(startSlider.value);start.querySelector('input').value=settings.startSec;pv.currentTime=settings.startSec;};
  endSlider.oninput=()=>{settings.endSec=Number(endSlider.value);end.querySelector('input').value=settings.endSec;pv.currentTime=settings.endSec;};
  pv.onloadedmetadata=()=>{settings.endSec=Math.min(pv.duration,maxDuration);end.querySelector('input').value=settings.endSec;
    startSlider.max=endSlider.max=pv.duration;startSlider.value=0;endSlider.value=settings.endSec;
    info.textContent=pv.videoWidth+'×'+pv.videoHeight+' · '+pv.duration.toFixed(2)+' 秒 · '+bytes(asset.blob?.size||asset.size||0);};
  add(content,pv,info,start,startSlider,end,endSlider,hint(state.ffmpegAvailable?'输出 H.264/AAC MP4，24fps，自动压缩。':'本机视频转换组件不可用，请检查应用安装。'),
    button('裁剪并使用',async b=>{b.disabled=true;try{const blob=await assetBlob(asset);const result=await api('local/trim-video',{...settings,studioMode,mime:blob.type,dataBase64:await b64(blob)});if(!result.available)throw Error('本机视频转换组件不可用');await receive(fileAsset(fromB64(result.dataBase64,result.mime),'裁剪视频.mp4'));closeDialog();}finally{b.disabled=false;}},'primary'));
  openDialog('裁剪 / 压缩视频',content);
}
function slotExtraction(d,slot){
  return (d.inlineExtracts ||= {})[slot] ||= {text:''};
}
async function releaseInlineExtraction(id,cancel=false){
  if(!id)return;
  if(cancel)try{await api('extract/inline/'+id+'/cancel',{});}catch{}
  try{await api('extract/inline/'+id,{},'DELETE');}catch{}
}
function cancelInlineExtraction(s){
  const run=s.run;
  if(!run)return;
  s.run=null;s.status='cancelled';s.errorMessage='';s.errorCode='';s.update?.();
  return releaseInlineExtraction(run.id,true);
}
async function startInlineExtraction(s,receive){
  if(s.run)return cancelInlineExtraction(s);
  const text=s.text.trim();
  if(!text){s.errorMessage='请输入抖音分享链接';s.errorCode='';s.status='failed';s.update?.();return;}
  const run=s.run={id:null};
  const active=()=>s.run===run;
  Object.assign(s,{status:'running',stage:'正在提取抖音视频…',errorMessage:'',errorCode:'',transferBytes:0,transferTotal:0});
  s.update?.();
  try{
    let snapshot=await api('extract/inline',{text});
    run.id=snapshot.id;
    if(!active())return;
    while(active()){
      Object.assign(s,snapshot);s.update?.();
      if(snapshot.status==='completed'){
        const reply=await fetch('/api/extract/inline/'+run.id+'/file',{cache:'no-store'});
        if(!reply.ok)throw Error('视频下载失败，请重新提取');
        const blob=await reply.blob();
        await releaseInlineExtraction(run.id);run.id=null;
        if(active()){
          s.run=null;s.text='';s.update?.();
          await receive(fileAsset(blob.type==='video/mp4'?blob:new Blob([blob],{type:'video/mp4'}),snapshot.filename||'抖音视频.mp4'));
        }
        return;
      }
      if(terminal.has(snapshot.status))return;
      await new Promise(resolve=>setTimeout(resolve,1000));
      if(active())snapshot=await api('extract/inline/'+run.id);
    }
  }catch(e){
    if(active()){s.status='failed';s.errorMessage=e.message||'视频提取失败';}
  }finally{
    const cancelled=!active()||!terminal.has(s.status);
    if(active()){s.run=null;s.update?.();}
    await releaseInlineExtraction(run.id,cancelled||s.status==='failed'&&!s.errorCode);
  }
}
function inlineExtractionBar(s,receive){
  const wrapper=el('div','inline-extract'),input=el('input','inline-extract-input');
  input.type='text';input.placeholder='直接粘贴抖音分享链接提取到此处…';input.value=s.text;
  input.setAttribute('aria-label','抖音分享链接');input.oninput=()=>s.text=input.value;
  const action=button('提取',()=>startInlineExtraction(s,receive),'compact');
  input.onkeydown=e=>{if(e.key==='Enter'){e.preventDefault();if(!s.run)return startInlineExtraction(s,receive);}};
  const detail=el('div','inline-extract-status'),progress=el('progress','inline-extract-progress');
  progress.max=100;progress.setAttribute('aria-label','视频提取进度');
  s.update=()=>{
    const busy=!!s.run,done=s.transferBytes||0,total=s.transferTotal||0;
    action.textContent=busy?'取消':'提取';input.disabled=busy;
    if(!busy)input.value=s.text;
    const percent=total?Math.min(100,Math.floor(done*100/total)):0;
    detail.textContent=s.status==='failed'?withErrorCode(s.errorMessage||'视频提取失败',s.errorCode):
      s.status==='cancelled'?'已取消':busy?s.status==='downloading'?(s.stage==='排队下载结果'?'排队下载结果':'下载中')+' · '+(done/1048576).toFixed(1)+(total?' / '+(total/1048576).toFixed(1)+' MiB · '+percent+'%':' MiB'):s.stage||'正在提取抖音视频…':'';
    detail.hidden=!detail.textContent;detail.className='inline-extract-status'+(s.status==='failed'?' warning':'');
    progress.hidden=!busy;
    if(s.status==='downloading'&&total)progress.value=percent;else progress.removeAttribute('value');
  };
  detail.setAttribute('role','status');
  add(wrapper,add(el('div','inline-extract-row'),input,action),detail,progress);s.update();return wrapper;
}
function extractDialog(receive,text=''){
  engine='media';mediaTask='extend_video';const s=slotExtraction(draft(mediaTask),'video');
  cancelInlineExtraction(s);Object.assign(s,{text,status:'',errorCode:'',errorMessage:''});
  navigate('create');
  $('workspace').querySelector('.inline-extract-input')?.focus();
}
function profileName(task,id){
  const k=id.toLowerCase();
  if(k==='restore'||k.includes('seedvr'))return 'SeedVR2';
  if(k==='alternate'||k.includes('esrgan'))return 'RealESRGAN';
  if(k==='fast'||k.includes('span'))return '2× SPAN';
  if(k.includes('flux'))return 'FLUX.3'+(task==='image_to_image'?' 编辑':'');
  if(k.includes('qwen'))return task==='image_to_image'?'Qwen 编辑':'Qwen 2.1';
  if(/zimage|z-image|realistic|portrait/.test(k))return task==='image_to_image'?'Z-Image 重绘':'写实定妆';
  if(k.includes('wan'))return task==='motion_transfer'?'Wan Animate 2':'Wan';
  if(k.includes('eros'))return 'H3 Eros Max';
  if(k.includes('h3')||k==='tara')return task==='motion_transfer'?'H3 TARA':'H3';
  if(k==='depth')return 'H3 + Depth';
  if(k===LOCAL_ASR)return '离线极速 · SenseVoice-Small (本机)';
  if(k==='voxcpm2')return 'VoxCPM2';if(k.includes('paraformer'))return '云端 · Paraformer';if(k.includes('cosyvoice'))return 'CosyVoice';
  if(k==='default')return ({depth:'Depth Anything V2',pose:'RT-DETR + SDPose',segment:'SAM 3.1'})[task]||'服务默认';
  return safe(id);
}
function supportsH3Loras(task,profile){
  if(['text_to_video','image_to_video','first_last','extend_video'].includes(task))return ['h3','h3_eros'].includes(profile);
  if(task==='reference_video')return ['h3','h3_eros','depth'].includes(profile);
  if(task==='motion_transfer')return profile==='tara';
  return task==='director'&&['h3md','h3md_ref','h3md_eros','h3md_ref_eros'].includes(profile);
}
function inferLoraGroup(name){
  const key=String(name??'').toLowerCase();
  return key.includes('ref2v')?'ref2va':key.includes('i2v')||key.includes('fl2v')?'i2v':'general';
}
function loraTaskContext(task,profile){
  if(!supportsH3Loras(task,profile))return '';
  if(task==='director')return profile.startsWith('h3md_ref')?'director':'fl2va';
  return ['reference_video','motion_transfer'].includes(task)?'ref2va':'fl2va';
}
const referenceLoraContext=context=>['ref2va','director'].includes(context);
const loraGroupOrder=context=>referenceLoraContext(context)?['general','ref2va','i2v']:['general','i2v','ref2va'];
const recommendedLoraGroup=context=>referenceLoraContext(context)?'ref2va':'i2v';
const loraGroupLabel=group=>({general:'通用（全 H3）',ref2va:'多图 / 导演推荐 (REF2VA)',i2v:'单图 / 首尾帧推荐 (I2V)'})[group];
const loraStem=name=>name.split(/[\\/]/).at(-1).toLowerCase().replace(/\.safetensors$/,'');
function availableLoraPresets(catalog,context){
  const names=new Map();
  for(const lora of catalog){const stem=loraStem(lora.name);if(!names.has(stem))names.set(stem,lora.name);}
  const motion=names.get('h3_motion_boosterv2'),realism=names.get('hmnsfw_v4'),reference=names.get('mysticxxx_mmh3-v5-ref2va');
  const result=[];
  if(motion){
    result.push({label:'动态增强',selections:[{name:motion,strength:0.6}]});
    if(realism)result.push({label:'综合写实',selections:[{name:motion,strength:0.5},{name:realism,strength:0.6}]});
    if(reference&&referenceLoraContext(context))result.push({label:'多图/导演推荐',selections:[{name:motion,strength:0.5},{name:reference,strength:0.7}]});
  }
  return result;
}
const totalLoraStrength=selected=>selected.reduce((total,lora)=>total+lora.strength,0);
// Ignore one ULP of binary floating-point noise at the decimal threshold.
const highLoraWeight=selected=>selected.length>4||totalLoraStrength(selected)>2.5+2*Number.EPSILON;
function validStrength(value){return Number.isFinite(value)&&value>=0&&value<=2;}
function validH3Loras(loras){
  return Array.isArray(loras)&&loras.length<=6&&loras.every(l=>l&&typeof l.name==='string'&&l.name.trim()&&validStrength(l.strength))&&
    new Set(loras.map(l=>l.name)).size===loras.length;
}
function restoreLoras(loras){
  const selected=[];
  for(const l of Array.isArray(loras)?loras:[])if(validH3Loras([...selected,l]))selected.push({name:l.name,strength:l.strength});
  return selected;
}
function catalogH3Loras(){
  const options=new Map();
  for(const l of Array.isArray(state.mediaCatalog?.h3_loras)?state.mediaCatalog.h3_loras:[]){
    if(l&&typeof l.name==='string'&&l.name.trim()&&validStrength(l.default_strength)&&!options.has(l.name)){
      const group=['general','ref2va','i2v'].includes(l.group)?l.group:inferLoraGroup(l.name);
      const string=(value,fallback)=>typeof value==='string'&&value.trim()?value:fallback;
      options.set(l.name,{name:l.name,label:string(l.label,l.name),default_strength:l.default_strength,group,
        group_label:string(l.group_label,loraGroupLabel(group)),recommended_for:Array.isArray(l.recommended_for)?l.recommended_for.filter(v=>typeof v==='string'&&v.trim()):[],
        note:string(l.note,'')});
    }
  }
  return options;
}
function attachLoras(job,loras=[]){
  if(!supportsH3Loras(job.capability,job.profile))return;
  if(!validH3Loras(loras))throw Error('H3 LoRA 须为 0–6 个不同名称，权重 0.0–2.0');
  if(loras.length)job.loras=loras.map(l=>({name:l.name,strength:l.strength}));
}
function h3LoraControls(d,title='H3 LoRA',context='fl2va',onWeightChange){
  d.loras??=[];
  const options=catalogH3Loras(),section=el('div','h3-loras');
  const summary=el('span','h3-lora-summary-text'),warning=hint('已挂权重偏高（建议单次 ≤4 个、总权重 ≤2.5，避免画面过拟合或畸变）','warning h3-lora-warning');
  summary.setAttribute('aria-live','polite');warning.setAttribute('aria-live','polite');
  const updateSummary=()=>{
    const total=totalLoraStrength(d.loras);
    summary.textContent='已挂 '+d.loras.length+' / 6'+(d.loras.length?' · 总权重 '+(Number.isFinite(total)?(Math.round(total*10)/10).toFixed(1):'—'):'');
    warning.hidden=!highLoraWeight(d.loras);
  };
  updateSummary();
  add(section,label(title+' · 最多 6 个'),add(el('div','h3-lora-summary'),summary,
    d.loras.length?button('清空',()=>{d.loras=[];render();},'compact'):null),warning);
  const presets=availableLoraPresets(options.values(),context);
  if(presets.length)section.append(choices(Object.fromEntries(presets.map(p=>[p.label,p.label])),null,label=>{
    const preset=availableLoraPresets(catalogH3Loras().values(),context).find(p=>p.label===label);
    if(!preset){toast('目录已变化，请重新选择预设');render();return;}
    d.loras=preset.selections.map(l=>({...l}));render();
  }));
  section.append(hint(options.size?'将 .safetensors 放入服务端 models/loras/ 后刷新目录':
    '暂无可用 H3 LoRA（将 .safetensors 放入服务端 models/loras/ 后刷新目录）'));
  // Historical mounts remain visible/removable, but never make presets available.
  for(const l of d.loras)if(!options.has(l.name)){
    const group=inferLoraGroup(l.name);
    options.set(l.name,{name:l.name,label:l.name+'（目录未列出）',default_strength:0.6,group,group_label:loraGroupLabel(group),note:''});
  }
  for(const group of loraGroupOrder(context)){
    const items=[...options.values()].filter(l=>l.group===group);
    if(!items.length)continue;
    const recommended=group===recommendedLoraGroup(context),groupNode=el('div','h3-lora-group');
    add(groupNode,add(el('div','h3-lora-group-heading'),el('span','',safe(items[0].group_label)+(!recommended&&group!=='general'?' · Hybrid 可混搭':'')),
      recommended?badge('推荐','ready'):null));
    for(const l of items){
      const selected=d.loras.find(x=>x.name===l.name),toggle={enabled:!!selected};
      const item=el('div','h3-lora-item');
      add(item,check(safe(l.label),toggle,'enabled',enabled=>{
        if(enabled&&d.loras.length>=6)toast('最多挂载 6 个 H3 LoRA');
        else if(enabled)d.loras.push({name:l.name,strength:l.default_strength});
        else d.loras=d.loras.filter(x=>x.name!==l.name);
        render();
      }));
      if(l.note)item.append(hint(safe(l.note),'h3-lora-note'));
      if(selected){
        const strengths=['0.3','0.5','0.6','0.8','1.0'];
        const weight=field('权重 0.0–2.0',selected,'strength',{type:'number',min:0,max:2,step:'any',
          onInput:value=>{selected.strength=value.trim()===''?NaN:Number(value);updateSummary();onWeightChange?.();}});
        // Keep the raw numeric field editable, but never serialize an invalid weight.
        add(item,choices(Object.fromEntries(strengths.map(v=>[v,v])),selected.strength===1?'1.0':String(selected.strength),v=>{selected.strength=Number(v);render();}),weight);
      }
      groupNode.append(item);
    }
    section.append(groupNode);
  }
  return section;
}
function profiles(task){
  const catalog=state.mediaCatalog, routes=catalog?.routes?.[task];
  const ids=routes&&Object.keys(routes).length?Object.keys(routes).filter(k=>catalog.tasks?.[routes[k]]?.enabled!==false):fallback[task]||[];
  if(task==='asr')return {[LOCAL_ASR]:profileName(task,LOCAL_ASR),paraformer:profileName(task,'paraformer')};
  return Object.fromEntries(ids.map(k=>[k,profileName(task,k)]));
}
function codexControls(d){
  const c=el('div'),models=state.codexCatalog?.models||[];
  if(!d.model&&!d.manual&&models.length)d.model=models[0].id;
  const model=models.find(m=>m.id===d.model);
  const opts=Object.fromEntries([['','请选择模型'],...models.map(m=>[m.id,m.displayName||m.id])]);
  if(!d.manual&&d.model&&!model)opts[d.model]=d.model+'（不在目录中）';
  if(d.manual)add(c,hint('手动模型 ID：'+d.model),button('更改手动 ID',()=>manualModel(d),'compact'));
  else add(c,field('模型 / MODEL',d,'model',{options:opts,onChange:()=>{d.effort='';render();}}));
  add(c,row(button('手动 ID',()=>manualModel(d),'compact'),d.manual?button('使用服务目录',()=>{d.manual=false;d.model=models[0]?.id||'';d.effort='';render();},'compact'):null,
    button('刷新模型',async()=>{await api('codex/refresh',{force:true});await reload();toast('模型目录已刷新');},'compact')));
  if(!models.length)add(c,hint('暂无模型目录，请在连接页配置服务后刷新。','warning'));
  else add(c,hint((state.codexCatalog.stale?'本地缓存 · ':'')+(state.codexCatalog.source||'服务目录')+' · '+(state.codexCatalog.updatedAt||'动态目录')));
  const levels=Object.fromEntries([['','服务默认'],...(model?.reasoningLevels||[]).map(v=>[v,v])]);
  if(d.effort&&!Object.hasOwn(levels,d.effort))levels[d.effort]=d.effort+'（自定义）';
  add(c,divider(),label('思考等级'),choices(levels,d.effort,v=>{d.effort=v;render();}),button('自定义等级',()=>ask('自定义思考等级',{effort:d.effort},[['等级','effort',{}]],v=>{d.effort=v.effort;render();}),'compact'));
  return c;
}
function manualModel(d){ask('手动模型 ID',{model:d.model},[['模型 ID','model',{}]],v=>{if(!v.model.trim())throw Error('请输入模型 ID');d.model=v.model.trim();d.manual=true;d.effort='';render();});}
function imageOptions(d){return add(el('div'),pillField('输出尺寸',{'1024x1024':'1024 × 1024','1024x1536':'1024 × 1536','1536x1024':'1536 × 1024',auto:'auto'},d,'size'),
  pillField('生成质量',{auto:'auto',low:'low',medium:'medium',high:'high'},d,'quality'));}
function codexView(){
  const pane=el('div');
  add(pane,hero('CODEX TASK / DESKTOP STUDIO','一个想法。三种可能。','写下来，画出来，看明白。',true),
    segments(modes,codex.mode,v=>{codex.mode=v;render();}));
  const form=card('创作设置',codexControls(codex),divider(),promptField(codex,'prompt','写下你的想法'),
    details('系统提示词 / instructions +',libraryTextEditor('系统提示词（可选）',codex,'instructions',{maxLength:20000})));
  if(codex.mode==='image')add(form,divider(),imageOptions(codex));
  add(form,divider(),hint('图片直接传给所选模型，不进行压缩或重绘。'),
    fileInput('image',codex.images,a=>{codex.images.push(a);render();},{multiple:true,countLabel:codex.images.length+' 张',remove:i=>{codex.images.splice(i,1);render();}}));
  add(form,button('提交任务',()=>submitTask(()=>submitCodex(codex)),'primary submit'));
  return add(pane,form);
}
async function submitCodex(d,extra={}){
  if(!d.prompt?.trim())throw Error('请输入提示词');if(!d.model)throw Error('请选择模型或输入模型 ID');
  if(!d.manual&&state.codexCatalog?.models?.length&&!state.codexCatalog.models.some(m=>m.id===d.model))throw Error('该模型已不在目录中，请重新选择或切换到手动 ID');
  const images=await Promise.all((d.images||[]).map(async a=>({name:a.name||'参考图',mimeType:a.mime,dataBase64:await b64(await assetBlob(a))})));
  return api('codex/submit',{mode:d.mode||'text',prompt:d.prompt,model:d.model,effort:d.effort||undefined,instructions:d.instructions?.trim()||undefined,size:d.size,quality:d.quality,images,...extra});
}
const submitIdleWaiters=new Set();
function releaseSubmission(){
  submitRunning=false;
  for(const resolve of submitIdleWaiters)resolve();
  submitIdleWaiters.clear();
}
async function submitTask(fn,goHistory=true,waitForTurn=false){
  // Reference assets queue only the short submission, never the inference/download.
  // Other callers retain their existing double-submit protection.
  if(waitForTurn)while(submitRunning)await new Promise(resolve=>submitIdleWaiters.add(resolve));
  if(submitRunning)throw Error('正在提交，请稍候');
  submitRunning=true;toast('正在准备素材…',true);
  try{const job=await fn();if(job?.status)rememberJob(job);else await reload(false);toast('任务已提交');if(goHistory){filter='all';navigate('history');}void pollAll();return job;}
  finally{releaseSubmission();}
}
const slotLabels={audio:'音频',video:'源视频',image:'输入图片',first:'首帧',last:'尾帧',actor:'人物 / 全身参考图',partner:'第二张人物参考图',scene:'场景参考图',depth:'深度参考图',audio_source:'音轨源视频（可选）'};
function slotLabel(slot){return slot.startsWith('ref')?'参考图 '+(Number(slot.slice(3))+1):slotLabels[slot]||slot;}
function requiredSlots(t,d){
  if(t==='tts'&&d.ttsMode==='clone')return ['audio'];
  if(t==='video.studio')return d.mode==='upscale'?['video']:d.mode==='wan_refine'?['video','ref0','actor']:['video','ref0'];
  if(t==='reference_video')return d.profile==='depth'?['actor','partner','scene','depth']:['ref0'];
  return ({asr:['audio'],image_to_image:['image'],image_to_video:['image'],image_upscale:['image'],depth:['image'],pose:['image'],segment:['image'],
    first_last:['first','last'],multi_image:['actor','partner'],extend_video:['video'],video_upscale:['video'],motion_transfer:['actor','video']})[t]||[];
}
function allowedSlots(t,d){
  const slots=[...requiredSlots(t,d)];
  if(t==='reference_video'&&d.profile!=='depth')for(let i=1;i<6;i++)slots.push('ref'+i);
  if(t==='video.studio'&&d.mode!=='upscale'){for(let i=1;i<5;i++)slots.push('ref'+i);if(d.mode==='refine')slots.push('audio_source');}
  return slots;
}
function slotKind(slot){return slot==='audio'?'audio':slot==='video'||slot==='audio_source'?'video':'image';}
function hasDimensions(t,d){return generation.has(t)&&!(t==='image_to_image'&&['qwen','zimage'].includes(d.profile));}
const dimensionSourcePriority=['image','first','ref0','video','actor','last','partner','scene','ref1','ref2','ref3','ref4','ref5'];
function dimensionSourceSlots(t,d){
  const allowed=allowedSlots(t,d);
  return hasDimensions(t,d)?dimensionSourcePriority.filter(slot=>allowed.includes(slot)):[];
}
function dimensionSourceSlot(t,d){return dimensionSourceSlots(t,d).find(slot=>d.slots[slot]);}
let dimensionFitRequest=0;
async function probeSourceDimensions(asset,kind){
  const blob=await assetBlob(asset);
  if(kind==='image'&&typeof createImageBitmap==='function'){
    const bitmap=await createImageBitmap(blob,{imageOrientation:'from-image'});
    try{return [bitmap.width,bitmap.height];}finally{bitmap.close();}
  }
  const video=kind==='video',media=video?el('video'):new Image(),url=URL.createObjectURL(blob);
  try{
    if(video)media.preload='metadata';
    await new Promise((resolve,reject)=>{
      if(video)media.onloadedmetadata=resolve;else media.onload=resolve;
      media.onerror=()=>reject(Error('无法读取素材尺寸'));
      media.src=url;
    });
    return video?[media.videoWidth,media.videoHeight]:[media.naturalWidth,media.naturalHeight];
  }finally{media.removeAttribute('src');if(video)media.load();URL.revokeObjectURL(url);}
}
async function matchSourceDimensions(t,d){
  const request=++dimensionFitRequest,slot=dimensionSourceSlot(t,d),asset=d.slots[slot];
  if(!asset){toast(dimensionSourceSlots(t,d).includes('video')?'请先添加参考图片或视频':'请先添加输入图片');return;}
  const profile=d.profile;
  const current=()=>request===dimensionFitRequest&&page==='create'&&engine==='media'&&mediaTask===t&&drafts[t]===d&&
    d.profile===profile&&dimensionSourceSlot(t,d)===slot&&d.slots[slot]===asset;
  try{
    const [srcW,srcH]=await probeSourceDimensions(asset,slotKind(slot));
    if(!current())return;
    const fitted=fitDimensions(srcW,srcH,videos.has(t));
    if(!fitted)throw Error('无法读取素材尺寸');
    [d.width,d.height]=fitted;render();
    toast(`已按素材比例填写 ${d.width} × ${d.height}（原尺寸 ${srcW} × ${srcH}）`);
  }catch{if(current())toast('无法读取素材尺寸，请检查图片或视频格式');}
}
function dimensions(d,t){
  const options=['768×896','832×1408','1024×1024','832×480','512×320','512×896'];
  const sourceSlots=t?dimensionSourceSlots(t,d):[],manualEdit=()=>{if(t)dimensionFitRequest++;};
  return add(el('div'),label('尺寸 / 32 的倍数 · ≤125 万像素'),choices(Object.fromEntries(options.map(v=>[v,v])),d.width+'×'+d.height,v=>{manualEdit();[d.width,d.height]=v.split('×').map(Number);render();}),
    add(el('div','grid'),field('宽度',d,'width',{type:'number',number:true,min:320,max:1536,step:32,onInput:manualEdit}),field('高度',d,'height',{type:'number',number:true,min:320,max:1536,step:32,onInput:manualEdit})),
    sourceSlots.length?button(sourceSlots.includes('video')?'按素材比例自动填写':'按原图比例自动填写',()=>matchSourceDimensions(t,d),'compact'):null);
}
function validDimensions(w,h){return Number.isInteger(w)&&Number.isInteger(h)&&w>=320&&h>=320&&w<=1536&&h<=1536&&w%32===0&&h%32===0&&w*h<=1250000;}
function fitDimensions(srcWidth,srcHeight,video){
  if(!Number.isFinite(srcWidth)||!Number.isFinite(srcHeight)||srcWidth<=0||srcHeight<=0)return null;
  const ratio=srcWidth/srcHeight,target=video?400000:1048576;
  let best=null,bestScore=Infinity,bestDelta=Infinity;
  for(let w=320;w<=1536;w+=32)for(let h=320;h<=1536;h+=32){
    if(!validDimensions(w,h))continue;
    const area=w*h,delta=Math.abs(area-target);
    const score=Math.abs(Math.log((w/h)/ratio))+0.12*Math.abs(Math.log(area/target));
    if(!best||score<bestScore||(score===bestScore&&(delta<bestDelta||(delta===bestDelta&&w<best[0])))){
      best=[w,h];bestScore=score;bestDelta=delta;
    }
  }
  return best;
}
function validH3(f){return Number.isInteger(f)&&f>=39&&f<=243&&(f-5)%17===0;}
function validWan(f,replacement){return Number.isInteger(f)&&f>=41&&f<=(replacement?81:177)&&(f-1)%4===0;}
function frameControls(d,studio=false){
  const wan=studio||d.profile.toLowerCase().includes('wan');
  const values=wan?(studio?[41,73,81]:[41,73,81,177]):[39,56,73,90,124,175,243];
  return add(el('div'),label(wan?'帧数 / 4n+1':'帧数 / 5+17n'),choices(Object.fromEntries(values.map(v=>[v,v])),d.frames,v=>{d.frames=Number(v);render();}),
    field('自定义帧数',d,'frames',{type:'number',number:true}));
}
const VIDEO_UPSCALE_HINT='全长度视频均按所选模型多卡并行超清，自动调用空闲 GPU 并保留原音轨。';
function upscaleControls(d,video=true){
  return add(el('div'),label('超清增强'),check('生成后自动超清',d,'upscale'),pillField('增强模型',ups,d,'upscaleMode'),
    video?hint(VIDEO_UPSCALE_HINT):null);
}
const upscalePayload=d=>d.upscale?{enabled:true,mode:d.upscaleMode}:undefined;
function studioOptions(d){
  const form=add(el('div'),pillField('高级视频工坊模式',{swap:'原片换脸',refine:'精修',wan_refine:'重绘+精修',upscale:'纯 2× 超分'},d,'mode',()=>{d.consent=false;render();}));
  if(d.mode!=='upscale')add(form,pillField('算法',{v4:'V4 高精（默认）',fast:'Fast 快速'},d,'algorithm'),pillField('HyperSwap',{ '1a':'HyperSwap 1A','1b':'1B','1c':'1C'},d,'variant'),check('2× SPAN 超清',d,'upscale'));
  add(form,check('我确认已获得所有人物及素材的使用授权',d,'consent'));
  if(!state.config.hasStudioToken)add(form,hint('请在连接页配置高级视频工坊密钥。','warning'));
  return form;
}
function referenceSlots(t,d){return allowedSlots(t,d).filter(slot=>slot.startsWith('ref'));}
function referenceAssets(d,keys){return keys.map(k=>d.slots[k]).filter(Boolean);}
function setReferences(d,keys,assets){
  keys.forEach((k,i)=>{if(assets[i])d.slots[k]=assets[i];else delete d.slots[k];});
  d.consent=false;render();
}
function referenceInput(t,d,keys){
  const studio=t==='video.studio',prepare=studio?8000000:3000000,assets=referenceAssets(d,keys);
  const remaining=()=>keys.length-referenceAssets(d,keys).length;
  return fileInput('image',assets,a=>{
    const current=referenceAssets(d,keys);if(current.length>=keys.length)throw Error('参考图已满');
    setReferences(d,keys,[...current,a]);
  },{multiple:true,prepare,capacity:remaining,title:'参考图',countLabel:assets.length+' / '+keys.length,
    remove:i=>{const current=referenceAssets(d,keys);current.splice(i,1);setReferences(d,keys,current);},
    replace:i=>openDialog('替换参考图 '+(i+1),fileInput('image',[assets[i]],a=>{
      const current=referenceAssets(d,keys);if(i>=current.length)throw Error('参考图已移除');
      current[i]=a;setReferences(d,keys,current);closeDialog();
    },{prepare, title:'参考图 '+(i+1)}))});
}
function mediaSlots(t,d){
  const studio=t==='video.studio',slots=allowedSlots(t,d),refs=referenceSlots(t,d),container=el('div','media-slots');
  const named=slots.filter(slot=>slotKind(slot)==='image'&&!refs.includes(slot));
  const destinations=slot=>{
    const current=allowedSlots(t,d);
    return current.includes(slot)?[slot,...current.filter(k=>k!==slot&&slotKind(k)==='image'&&!d.slots[k])]:[];
  };
  const single=slot=>{
    const multi=slotKind(slot)==='image'&&slots.filter(k=>slotKind(k)==='image').length>1;
    return fileInput(slotKind(slot),d.slots[slot]?[d.slots[slot]]:[],value=>{
      if(multi){
        const keys=destinations(slot);
        value.slice(0,keys.length).forEach((a,i)=>d.slots[keys[i]]=a);
        if(value.length>keys.length)toast('已导入当前可添加的图片数量');
      }else if(drafts[t]===d)d.slots[slot]=value;
      d.consent=false;render();
    },{
      title:slotLabel(slot),prepare:studio?8000000:3000000,studioMode:videoLimitMode(t,d),
      extraction:slotKind(slot)==='video'?slotExtraction(d,slot):undefined,
      multiple:multi,batch:multi,singlePreview:true,capacity:()=>multi?destinations(slot).length:1,
      caption:multi?(d.slots[slot]?'替换 / 多选':'选择图片'):undefined,
      remove:()=>{delete d.slots[slot];d.consent=false;render();}});
  };
  for(const slot of slots){
    if(refs.includes(slot)){if(slot===refs[0])container.append(referenceInput(t,d,refs));}
    else if(named.length>1&&named.includes(slot)){if(slot===named[0])container.append(add(el('div','slot-grid'),...named.map(single)));}
    else container.append(single(slot));
  }return container;
}
const voiceStem=name=>String(name||'').replace(/\.[^.]+$/,'').trim()||'新音色';
const voiceAsset=item=>({...item,voiceId:item.id});
function selectVoice(d,item){
  if(!item||d.slots.audio?.voiceId===item.id){delete d.slots.audio;d.prompt_text='';}
  else {d.slots.audio=voiceAsset(item);d.prompt_text=item.transcript||'';}
  d.consent=false;render();
}
async function voiceImportEntries(files){
  const texts=new Map(),audio=[];
  for(const file of files){
    if(/\.txt$/i.test(file.name))texts.set(voiceStem(file.name).toLowerCase(),file);
    else audio.push(file);
  }
  return Promise.all(audio.map(async file=>{
    const name=voiceStem(file.name),txt=texts.get(name.toLowerCase());
    return {name,transcript:txt?(await txt.text()).replace(/^\uFEFF/,'').slice(0,1000):'',asset:await fileToAsset(file,'audio')};
  }));
}
async function saveVoice(entry,id){
  const body={name:entry.name,transcript:entry.transcript||''};
  if(entry.asset){const blob=await assetBlob(entry.asset);Object.assign(body,{mime:entry.asset.mime||blob.type,dataBase64:await b64(blob)});}
  return api(id?'voices/'+id:'voices',body,id?'PUT':'POST');
}
function voiceEdit(d,item,asset=null){
  const v={name:item?.name||voiceStem(asset?.name),transcript:item?.transcript??(asset&&asset===d.slots.audio?d.prompt_text:''),asset};
  const form=el('div'),preview=el('div'),title=item?'编辑音色':'存入音色素材库';
  const refresh=()=>preview.replaceChildren(fileInput('audio',v.asset?[v.asset]:item?[item]:[],a=>{v.asset=a;refresh();openDialog(title,form);},{title:'参考音频'}));
  refresh();
  add(form,field('说话人名称',v,'name'),field('参考音频原文（可选）',v,'transcript',{area:true,maxLength:1000}),preview,
    button('保存音色',async b=>{b.disabled=true;try{const saved=await saveVoice(v,item?.id);
      if((item&&d.slots.audio?.voiceId===item.id)||asset){d.slots.audio=voiceAsset(saved);d.prompt_text=saved.transcript||'';d.consent=false;}
      closeDialog();await reload();}finally{b.disabled=false;}},'primary'));
  openDialog(title,form);
}
function voiceBatchDialog(files){
  return voiceImportEntries(files).then(items=>{
    if(!items.length)throw Error('请选择参考音频');
    const form=el('div');
    for(const item of items)add(form,card('',mediaPreview(item.asset,'audio'),field('说话人名称',item,'name'),field('参考音频原文（可选）',item,'transcript',{area:true,maxLength:1000})));
    add(form,button('保存全部音色',async b=>{
      b.disabled=true;try{
      for(const item of items){if(!item.name.trim()||item.transcript.length>1000)throw Error('请检查名称与原文（最多 1000 字）');}
      // Remove committed rows from the pending list so retry won't create duplicates.
      while(items.length){await saveVoice(items[0]);items.shift();}
      closeDialog();await reload();}finally{b.disabled=false;}
    },'primary'));
    openDialog('批量导入参考音频',form);
  });
}
function voiceLibrary(d){
  const pane=el('div','voice-library'),pick=el('input'),drop=el('div','voice-drop');
  pick.type='file';pick.accept='audio/*,.mp3,.wav,.flac,.m4a,.aac,.ogg,.amr,.webm,.txt';pick.multiple=true;pick.hidden=true;
  const load=files=>voiceBatchDialog([...files]).catch(e=>toast(e.message));
  pick.addEventListener('change',()=>{if(pick.files.length)void load(pick.files);pick.value='';});
  drop.addEventListener('dragover',e=>e.preventDefault());drop.addEventListener('drop',e=>{e.preventDefault();void load(e.dataTransfer.files);});
  const importVoice=async (asset,item)=>{d.slots.audio=await prepareLibraryAsset(asset,'audio');d.prompt_text=(item.text||'').slice(0,1000);d.consent=false;render();};
  add(drop,pick,row(button('批量导入参考音频',()=>pick.click()),button('录制新音色',()=>recordAudio(a=>voiceEdit(d,null,a))),
    button('从素材库导入音频',()=>openLibraryPicker({type:'audio',onPick:importVoice}))),hint('拖放音频和同名 UTF-8 TXT 自动配对'));
  add(pane,label('音色素材库'),drop);
  const list=el('div','voice-grid');
  for(const item of state.voices||[]){
    const selected=d.slots.audio?.voiceId===item.id;
    const tile=el('div','voice-card'+(selected?' selected':''));
    add(tile,button(item.name+(selected?' · 已选择':''),()=>selectVoice(d,item),selected?'active':'compact'),
      hint(bytes(item.size)+' · '+item.mime),mediaPreview(item,'audio'),item.transcript?hint(item.transcript.slice(0,120)):null,
      row(button('编辑 / 改名',()=>voiceEdit(d,item),'compact'),button('删除',async()=>{
        if(confirm('删除此音色？')){await api('voices/'+item.id,{},'DELETE');if(selected){delete d.slots.audio;d.prompt_text='';d.consent=false;}await reload();}
      },'compact danger')));
    list.append(tile);
  }
  add(pane,list,label('本次参考音频 / 临时参考音频'),fileInput('audio',d.slots.audio?[d.slots.audio]:[],a=>{d.slots.audio=a;d.prompt_text='';d.consent=false;render();},
    {title:'参考音频',libraryReceive:(assets,items)=>importVoice(assets[0],items[0]),remove:()=>{delete d.slots.audio;d.prompt_text='';d.consent=false;render();}}),
    d.slots.audio&&!d.slots.audio.voiceId?button('存入音色素材库',()=>voiceEdit(d,null,d.slots.audio)):null,
    d.slots.audio&&!d.slots.audio.voiceId?button('☆ 收藏到素材库',()=>openSaveToLibraryDialog({type:'audio',title:d.slots.audio.name,asset:d.slots.audio,text:d.prompt_text,source:libraryInputSource('参考音色')}),'compact'):null,
    field('参考音频原文（可选，填了克隆更稳）',d,'prompt_text',{area:true,maxLength:1000}),
    check('我确认已获得该参考音色的使用授权',d,'consent'),
    state.config.hasStudioToken?null:hint('请在连接设置配置高级视频工坊密钥。','warning'));
  return pane;
}
function mediaView(){
  const d=draft(mediaTask),t=mediaTask,studio=t==='video.studio',pane=el('div'),selector=card('选择任务');
  for(const [group,tasks] of Object.entries(groups))add(selector,label(group),choices(Object.fromEntries(tasks.map(k=>[k,taskNames[k]])),t,k=>{if(mediaTask!==k)dimensionFitRequest++;mediaTask=k;render();}));
  add(pane,hero('MEDIA / 媒体工坊','让创意流动','语音、影像、视频与视觉增强，按任务选择模型。'),selector);
  const form=card(taskNames[t]);
  if(t==='tts')form.append(segments({default:'默认音色',clone:'参考音色克隆'},d.ttsMode,k=>{d.ttsMode=k;d.consent=false;render();}));
  if(t==='tts'&&d.ttsMode==='clone')add(form,hint('VoxCPM2 Clone'),voiceLibrary(d));
  else if(studio)form.append(studioOptions(d));else{
    const p=profiles(t);if(!Object.hasOwn(p,d.profile)&&(!d.profile||!restoredModels.has(d)))d.profile=t==='asr'&&!state.asr?.nativeAvailable?'paraformer':Object.keys(p)[0]||'';
    if(d.profile&&!Object.hasOwn(p,d.profile))p[d.profile]=d.profile+'（原模型）';
    add(form,choices(p,d.profile,v=>{if(d.profile!==v)dimensionFitRequest++;d.profile=v;render();}),Object.keys(p).length?null:hint('此任务暂无可用模型','warning'));
    if(t==='asr'&&d.profile===LOCAL_ASR)add(form,asrPanel(),check('识别后自动润色',d,'autoPolish'),hint('支持 WAV 录音或导入音频，最长 120 秒。'));
    if(t==='asr'&&d.profile!==LOCAL_ASR)add(form,hint('云端识别会将所选音频发送至已配置的媒体服务。'));
  }
  if(t!=='tts'||d.ttsMode!=='clone')form.append(mediaSlots(t,d));
  let pictureRefs;
  if(t==='image_to_video')form.append(hint('单图生视频以输入图片为首帧。直接描述人物外观、位置与动作（例如画面左侧穿蓝衣的女孩微笑挥手），无需编号标签。'));
  if(t==='first_last')form.append(hint('首尾帧模式直接描述首帧到尾帧之间的人物动作、神态和镜头过渡。'));
  if(t==='reference_video'&&d.profile!=='depth'){
    form.append(hint('多图生视频按参考图顺序绑定人物 / 主体：在提示词中用 <Picture 1>、<Picture 2>… 指代对应的参考图。'));
    pictureRefs=referenceSlots(t,d).filter(k=>d.slots[k]).map(k=>{const name=pictureTag(Number(k.slice(3))+1);return {name,chipLabel:'+ 插入 '+name};});
  }
  if(generation.has(t)||['tts','segment'].includes(t)||studio&&d.mode==='wan_refine')form.append(promptField(d,'prompt',t==='tts'?'输入要朗读的文字':'描述你想创作的内容',undefined,pictureRefs));
  if(supportsH3Loras(t,d.profile))form.append(h3LoraControls(d,'H3 LoRA',loraTaskContext(t,d.profile)));
  if(generation.has(t)){
    add(form,hasDimensions(t,d)?dimensions(d,t):hint('此模型输出尺寸随参考图自动确定。'),videos.has(t)?frameControls(d):null,
      field('随机种子（可选）',d,'seed',{type:'number'}),upscaleControls(d,videos.has(t)));
  }
  if(t==='video_upscale')form.append(hint(VIDEO_UPSCALE_HINT));
  if(t==='tts')add(form,d.ttsMode==='clone'?null:field('音色 / 语气描述（可选）',d,'voice',{area:true}),field('随机种子（可选）',d,'seed',{type:'number'}),hint('朗读文本最多 500 字。'));
  if(studio&&d.mode==='wan_refine')add(form,frameControls(d,true),field('有效动作帧数（可选）',d,'activeFrames',{type:'number'}));
  form.append(button('提交媒体任务',()=>submitTask(()=>submitMedia(t,d)),'primary submit'));
  return add(pane,form);
}
async function mediaFiles(slots,studioMode=null){
  const out={},limits=videoLimits(studioMode);let total=0,encoded=0;
  for(const [slot,a] of Object.entries(slots)){
    let blob=await assetBlob(a);
    if(blob.type.startsWith('image/'))blob=await imagePrepared(blob,studioMode?8000000:3000000);
    if(blob.type.startsWith('video/')){
      const video=el('video');video.preload='metadata';const url=URL.createObjectURL(blob);
      try{
        await new Promise((resolve,reject)=>{video.onloadedmetadata=resolve;video.onerror=()=>reject(Error('无法读取视频信息，请裁剪或转换格式'));video.src=url;});
        if(videoExceeds(video,blob.type,limits))throw Error('请先裁剪 / 压缩视频至网关限制（MP4、'+limits.maxDuration.toFixed(1)+' 秒以内）');
      }finally{video.removeAttribute('src');URL.revokeObjectURL(url);}
    }
    const fileLimit=(blob.type.startsWith('video/')?92:blob.type.startsWith('image/')?20:48)*1048576;
    total+=blob.size;encoded+=4*Math.ceil(blob.size/3);
    if(blob.size>fileLimit||total>92*1048576||encoded>=mediaBodyLimit())throw Error('素材合计过大，请缩短视频或减少图片');
    out[slot]={mime:blob.type,data:await b64(blob)};
  }return out;
}
async function submitMedia(t,d,extra={}){
  if(t==='tts'&&d.ttsMode==='clone'){
    if(!d.consent||!state.config.hasStudioToken)throw Error('请确认参考音色授权并配置连接设置中的高级视频工坊密钥');
    if(!d.slots.audio)throw Error('请选择参考音频');
    if(!d.prompt.trim()||d.prompt.length>500)throw Error('朗读文本须为 1–500 字');
    if(d.prompt_text.length>1000)throw Error('参考音频原文最多 1000 字');
    const job={task:'audio.clone',prompt:d.prompt,consent:true};
    if(d.prompt_text)job.prompt_text=d.prompt_text;
    if(d.seed!==''){if(!Number.isSafeInteger(Number(d.seed)))throw Error('随机种子无效');job.seed=Number(d.seed);}
    const result=await api('media/submit',{kind:'studio',job,files:await mediaFiles({audio:d.slots.audio}),taskLabel:'语音合成 (TTS · 参考音色)',...extra});
    d.consent=false;return result;
  }
  const studio=t==='video.studio';
  if(studio&&(!d.consent||!state.config.hasStudioToken))throw Error('请确认素材授权并配置高级视频工坊密钥');
  if(!studio&&!d.profile)throw Error('请选择模型');
  for(const slot of requiredSlots(t,d))if(!d.slots[slot])throw Error('请添加'+slotLabel(slot));
  if(t==='asr'&&d.profile===LOCAL_ASR){
    if(!state.asr?.downloaded)throw Error('请先下载离线语音模型');
    return localTranscribe(d.slots.audio,true,!!d.autoPolish);
  }
  const job=studio?{task:'video.studio',mode:d.mode,algorithm:d.algorithm,variant:d.variant,consent:true,upscale:d.upscale||d.mode==='upscale'}:{capability:t,profile:d.profile};
  if(generation.has(t)||['tts','segment'].includes(t)||studio&&d.mode==='wan_refine'){
    if(!d.prompt.trim())throw Error('请输入提示词');job.prompt=d.prompt;
  }
  if(t==='tts'&&d.prompt.length>500)throw Error('朗读文本最多 500 字');
  if(hasDimensions(t,d)){if(!validDimensions(d.width,d.height))throw Error('请检查画面尺寸');job.width=d.width;job.height=d.height;}
  if((generation.has(t)||t==='tts')&&d.seed!==''){if(!Number.isSafeInteger(Number(d.seed)))throw Error('随机种子无效');job.seed=Number(d.seed);}
  if(videos.has(t)||studio&&d.mode==='wan_refine'){
    if(!(studio||d.profile.toLowerCase().includes('wan')?validWan(d.frames,studio):validH3(d.frames)))throw Error('请检查帧数');
    job.frames=d.frames;
    if(studio&&d.activeFrames!==''){const n=Number(d.activeFrames);if(!Number.isInteger(n)||n<1||n>d.frames)throw Error('有效动作帧数无效');job.active_frames=n;}
  }
  if(t==='tts'&&d.voice.trim())job.voice=d.voice;
  attachLoras(job,d.loras);
  const slots=Object.fromEntries(allowedSlots(t,d).filter(k=>d.slots[k]).map(k=>[k,d.slots[k]]));
  const result=await api('media/submit',{kind:studio?'studio':'media',job,files:await mediaFiles(slots,videoLimitMode(t,d)),
    upscale:generation.has(t)?upscalePayload(d):undefined,taskLabel:taskNames[t],...extra});
  if(studio)d.consent=false;return result;
}
const THINKING_WARNING='提示：rprmax 模型开启深度思考跑长任务易耗尽生成长度并报 EMPTY，建议关闭深度思考或改用 abliterix / 397b。';
const gpuLabel=m=>m.gpus_required<=1?'单卡起步 · 多卡自动加速':'至少 '+m.gpus_required+' 卡 · 自动多卡并行';
function llmControls(d,compact=false){
  const models=state.llmCatalog?.models||[],c=el('div'),warning=el('div');
  const updateWarning=()=>warning.replaceChildren(...(d.thinking&&d.model.toLowerCase().includes('rprmax')?[hint(THINKING_WARNING,'warning thinking-warning')]:[]));
  const ready=models.filter(m=>m.ready&&m.runnable);
  if(!ready.some(m=>m.id===d.model)&&(!d.model||!restoredModels.has(d)))d.model=ready[0]?.id||'';
  if(d.model&&!ready.some(m=>m.id===d.model))c.append(hint('原模型 '+d.model+' 尚未就绪，请刷新或选择其他模型。','warning'));
  if(!models.length)c.append(hint('暂无模型状态，请配置连接后刷新。','warning'));
  else if(compact){
    c.append(field('选择已就绪的模型',d,'model',{options:Object.fromEntries([...ready.map(m=>[m.id,m.id+" · "+gpuLabel(m)]),...(d.model&&!ready.some(m=>m.id===d.model)?[[d.model,d.model+"（原模型）"]]:[])]),onInput:updateWarning}));
  }else{
    const grid=el('div','grid three');
    for(const m of models){
      const b=button('',()=>{d.model=m.id;render();},'model '+(m.id===d.model?'active':''));
      b.disabled=!(m.ready&&m.runnable);
      add(b,el('h3','',m.id),hint(m.repo||''),row(badge(gpuLabel(m)),badge(!m.ready?'下载中 / 未下载':m.runnable?'已就绪':'可用卡数不足',m.ready&&m.runnable?'ready':'warn')));
      grid.append(b);
    }c.append(grid);
  }
  add(c,button('刷新状态',async()=>{await api('llm/refresh',{});await reload();toast('模型状态已刷新');},'compact'),divider(),
    pillField('生成长度 / max_tokens',{512:'512',1024:'1024',2048:'2048',4096:'4096',8192:'8192',16384:'16384'},d,'maxTokens'),check('深度思考',d,'thinking',updateWarning),warning);
  updateWarning();
  if(!compact)c.append(details('系统提示词 +',libraryTextEditor('系统提示词（可选）',d,'system')));
  return c;
}
function llmView(){return add(el('div'),hero('LOCAL / 本地模型','在本地模型中思考','选择已就绪的模型，按最低卡数启动，自动使用可用空闲卡并行推理。'),
  card('模型状态与生成设置',llmControls(llm),divider(),promptField(llm,'prompt','想和本地模型讨论什么？'),button('开始生成',()=>submitTask(()=>submitLlm(llm)),'primary submit')));}
function submitLlm(d,extra={}){
  if(!state.llmCatalog?.models?.some(m=>m.id===d.model&&m.ready&&m.runnable))throw Error('请选择已就绪的模型');
  if(!d.prompt?.trim())throw Error('请输入提示词');
  return api('media/submit',{kind:'llm',job:{profile:d.model,prompt:d.prompt,max_tokens:Number(d.maxTokens),enable_thinking:!!d.thinking,system_prompt:d.system||undefined},...extra});
}
const videoDefaults=()=>({width:832,height:480,seed:'',upscale:false,upscaleMode:'restore',videoModel:'h3',loras:[]});
const textDefaults=()=>({engine:'codex',model:'',manual:false,effort:'',maxTokens:2048,thinking:false,system:'',twoStage:true});
const director={...videoDefaults(),cast:[],shots:[{prompt:'',frames:124,characterIds:[]}],bible:null,notes:''};
const kids={...videoDefaults(),tab:'library',group:'',name:'',appearance:'',imageEngine:'codex',model:'',manual:false,effort:'',size:'1536x1024',quality:'auto',
  imageProfile:'flux',imageWidth:1024,imageHeight:1024,imageUpscale:false,imageUpscaleMode:'restore',cast:[],premise:'',seconds:10,count:0,expand:true,text:textDefaults(),lastOutline:null,shots:[],bible:null,assets:[],notes:'',
  ipName:'',ipNotes:'',ipCount:6,sheetStyle:'expressions',discoverText:textDefaults(),roster:[],rosterIp:'',rosterStyle:'',discovering:false,manualOpen:false};
const kidsBatch={active:false,group:'',total:0,done:0,failed:0,currentName:'',cancel:false,queue:[]};
const sheetStyles={single:'标准全身设定图',turnaround:'多角度三视图',expressions:'多角度 + 多表情图鉴（推荐）'};
const script={target:'director',cast:[],premise:'',style:'',seconds:10,count:0,text:textDefaults(),lastOutline:null,shots:[],raw:'',title:'',bible:null,assets:[],notes:''};
const DIRECTOR_MAX_SHOTS=120,DIRECTOR_MAX_FRAMES=14400,DIRECTOR_MAX_SECONDS=600;
const directorShots=()=>Math.min(DIRECTOR_MAX_SHOTS,catalogLimit('director_max_shots',DIRECTOR_MAX_SHOTS),Math.floor(directorFrames()/39));
const directorFrames=()=>Math.min(DIRECTOR_MAX_FRAMES,catalogLimit('director_max_frames',DIRECTOR_MAX_FRAMES));
const directorSeconds=()=>Math.min(DIRECTOR_MAX_SECONDS,catalogLimit('director_max_seconds',DIRECTOR_MAX_SECONDS));
const durations={5:'5 秒',10:'10 秒',20:'20 秒',30:'30 秒',60:'1 分钟',180:'3 分钟',300:'5 分钟',600:'10 分钟'};
function durationControls(d,onInput){
  const update=()=>{if(d===kids)Object.assign(d,{shots:[],bible:null,assets:[],notes:''});raiseScriptTokens(d.text,d.seconds,d.count);render();};
  return add(el('div'),pillField('目标时长',Object.fromEntries(Object.entries(durations).filter(([v])=>Number(v)<=directorSeconds())),d,'seconds',update),
    field('自定义时长（秒）',d,'seconds',{type:'number',number:true,min:5,max:directorSeconds(),onInput,onChange:()=>{d.seconds=Math.max(5,Math.min(directorSeconds(),Math.round(d.seconds)||5));update();}}));
}
function shotCountControls(d,onInput){
  const changed=()=>{if(d===kids)Object.assign(d,{shots:[],bible:null,assets:[],notes:''});raiseScriptTokens(d.text,d.seconds,d.count);render();};
  return add(el('div'),pillField('镜头数量',{0:'自动',1:'1',2:'2',3:'3',4:'4',6:'6',10:'10',20:'20',40:'40',60:'60'},d,'count',changed),
    field('自定义镜头数（1–120，0 为自动）',d,'count',{type:'number',number:true,min:0,max:directorShots(),onInput,onChange:()=>{d.count=Math.max(0,Math.min(directorShots(),Math.round(d.count)||0));changed();}}));
}
const libraryItems=()=>state.characters?.items||[];
function libraryCast(item){return {id:item.id,name:item.name,prompt:item.prompt||'',image:{url:item.url,mime:item.mime,name:item.name},libraryId:item.id};}
function addCast(d,c){if(!castCapacity(d))throw Error('最多八位参考角色（含已预留槽位）');if(d.cast.some(v=>v.id===c.id))return;d.cast.push(c);render();}
function removeCast(d,id){
  const before=[...d.cast];d.cast=d.cast.filter(c=>c.id!==id);
  for(const shot of d.shots||[]){shot.characterIds=shot.characterIds.filter(k=>k!==id);shot.prompt=remapPictures(shot.prompt,before,d.cast);}render();
}
function defaultCharacterName(filename,index){
  const stem=String(filename??'').trim().replace(/\.[^.]*$/,'').trim();
  return !stem||/^(image|blob|photo|picture|素材|相机照片)$/i.test(stem)?'角色 '+index:stem;
}
function castPicker(d,{library=false,onNameChange}={}){
  const c=el('div'),grid=el('div','cast cast-picker-grid');
  d.cast.forEach((character,i)=>{
    const tile=el('div','card'),img=character.image?mediaPreview(character.image,'image'):null;
    const replace=a=>{
      if(!d.cast.includes(character))return;
      character.image=a;
      if(character.libraryId){character.description=character.description||character.prompt||'';delete character.prompt;delete character.libraryId;}
      render();
    };
    const pick=el('input');pick.type='file';pick.accept='image/*';pick.multiple=false;pick.hidden=true;
    pick.onchange=async()=>{
      try{if(pick.files[0])replace(await fileToAsset(pick.files[0],'image',3000000));}catch(e){toast(e.message);}finally{pick.value='';}
    };
    const controls=add(el('div','cast-actions'),button(character.image?'替换图片':'选择图片',()=>pick.click(),'compact'),
      (d===director||d===script)&&character.image&&d.cast.length<8?button('派生造型',()=>wardrobeVariantDialog(d,character),'compact'):null,
      button('拍照',()=>camera('image',async a=>replace(fileAsset(await imagePrepared(a.blob,3000000),a.name))),'compact'),
      character.image?bookmarkAssetButton('image',character.image,{title:character.name,text:character.description||character.prompt||'',source:libraryInputSource('参考角色')}):null,
      button('移除',()=>removeCast(d,character.id),'compact danger'));
    const baseIndex=character.baseCharacterId?d.cast.findIndex(v=>v.id===character.baseCharacterId):-1;
    add(tile,img||el('span','missing-image','请选择角色图片'),baseIndex>=0?badge('同脸造型 · '+pictureTag(baseIndex+1),'ready'):null,field('<Picture '+(i+1)+'>',character,'name',{onInput:onNameChange}),
      d!==director&&!character.libraryId?field('外观描述（可选）',character,'description',{area:true,placeholder:'体型、发型 / 毛色、服装、配饰等',onInput:onNameChange}):null,pick,controls);grid.append(tile);
  });
  const unified=button('从素材库选角色 / 图片',()=>openLibraryPicker({type:'image',multiple:true,capacity:castCapacity(d),onPick:(assets,items)=>addLibraryCast(d,assets,items)}));unified.disabled=!castCapacity(d);
  add(c,label('参考角色 · '+d.cast.length+' / 8'),grid,unified,library?button('从角色素材库选择',()=>{
    const list=el('div','cast');
    if(!libraryItems().length)list.append(hint('素材库为空，请先在小朋友模式创建角色。'));
    for(const item of libraryItems()){
      const selected=d.cast.some(c=>c.id===item.id),tile=el('div','character-card');
      add(tile,mediaPreview(item,'image'),el('h3','',item.name),hint(item.group),
        button(selected?'已选择':'选择角色',b=>{if(!d.cast.some(c=>c.id===item.id)){addCast(d,libraryCast(item));b.textContent='已选择';b.disabled=true;}},selected?'active':''));
      list.append(tile);
    }openDialog('角色素材库 · 跨 IP 选择',list);
  }):null,fileInput('image',[],assets=>{
    const remaining=castCapacity(d);
    for(const image of assets.slice(0,remaining))d.cast.push({id:uid(),name:defaultCharacterName(image.name,d.cast.length+1),image});
    if(assets.length>remaining)toast('最多八位参考角色');
    render();
  },{multiple:true,batch:true,prepare:3000000,capacity:()=>castCapacity(d),caption:'批量导入角色图片',title:'直接导入角色图片',countLabel:d.cast.length+' / 8',libraryReceive:(assets,items)=>addLibraryCast(d,assets,items)}));
  return c;
}
const totalFrames=shots=>shots.reduce((n,s)=>n+Number(s.frames),0);
const netDirectorFrames=shots=>totalFrames(shots)-22*shots.filter((s,i)=>i>0&&s.transition!=='cut').length;
const snapH3=f=>39+17*Math.round((Math.max(39,Math.min(243,Number(f)||39))-39)/17);
function planFrames(seconds,requested=0){
  const max=directorFrames(),limit=directorShots(),target=Math.max(39,Math.min(max,24*Math.max(5,Math.min(directorSeconds(),Number(seconds)||5))));
  // A continuous join consumes 22 frames; preferred length is the raw shot length.
  const preferred=Math.max(1,Math.min(limit,Math.round((target-22)/(seconds>30?175-22:96-22))));
  const first=requested?Math.max(1,Math.min(limit,Math.round(requested))):1,last=requested?first:limit;
  let count=first,steps=0,error=Infinity;
  for(let k=first;k<=last;k++){
    const overlap=22*(k-1);
    const n=Math.max(0,Math.min(12*k,Math.floor((max-39*k)/17),Math.round((target+overlap-39*k)/17)));
    const score=Math.abs(target-(39*k+17*n-overlap))+(seconds>30?Math.abs(k-preferred)*2:0);
    if(score<error||score===error&&Math.abs(k-preferred)<Math.abs(count-preferred)){count=k;steps=n;error=score;}
  }
  return Array.from({length:count},(_,i)=>39+17*(Math.floor(steps/count)+(i<steps%count?1:0)));
}
const pictureTag=k=>'<Picture '+k+'>';
const activeCast=(cast,ids)=>[...new Set(ids)].map(id=>cast.find(c=>c.id===id)).filter(Boolean);
function namePattern(name){
  if(!name?.trim())return null;
  const literal=name.replace(/[.*+?^${}()|[\]\\]/g,'\\$&');
  return /^[\x00-\x7f]+$/.test(name)?new RegExp('(?<![A-Za-z0-9_])'+literal+'(?![A-Za-z0-9_])','gi'):new RegExp(literal,'g');
}
function hasPicture(prompt,k){return prompt.includes(pictureTag(k));}
function mapOutsidePictures(prompt,fn){return prompt.split(/(<Picture\s+\d+>)/gi).map((part,i)=>i%2?part:fn(part)).join('');}
function mapOutsideDialogue(prompt,fn){
  // Preserve quoted speech verbatim, including names and apparent Picture tags.
  return prompt.split(/(「[^」]*(?:」|$)|『[^』]*(?:』|$)|“[^”]*(?:”|$)|‘[^’]*(?:’|$)|"(?:\\.|[^"\\])*(?:"|$)|(?<![A-Za-z0-9])'(?:\\.|[^'\\])*(?:'|$))/g)
    .map((part,i)=>i%2?part:fn(part)).join('');
}
function hasUnquotedPicture(prompt,k){
  let found=false;mapOutsideDialogue(prompt,part=>{found||=hasPicture(part,k);return part;});return found;
}
function mentionsName(prompt,name){return !!namePattern(name)&&prompt.split(/<Picture\s+\d+>/gi).some(part=>namePattern(name).test(part));}
function bindNames(prompt,cast,ids){
  cast.forEach((c,i)=>{
    if(!ids.includes(c.id)||hasUnquotedPicture(prompt,i+1))return;
    const pattern=namePattern(c.name);
    if(pattern)prompt=mapOutsideDialogue(prompt,prose=>mapOutsidePictures(prose,part=>part.replace(pattern,pictureTag(i+1))));
  });
  return prompt;
}
function remapPictures(prompt,before,after){
  return prompt.replace(/<Picture\s+(\d+)>/gi,(all,n)=>{
    const old=before[Number(n)-1];if(!old)return all;
    const i=after.findIndex(c=>c.id===old.id);return i<0?old.name:pictureTag(i+1);
  });
}
function buildWardrobeVariantPrompt(baseName,variantDescription){
  return '以参考图中的「'+String(baseName??'').trim()+'」为唯一主体进行图生图编辑。严格保持完全相同的脸部、身份、年龄、发型和身体比例，仅改变指定服装、配饰与状态：'+String(variantDescription??'').trim()+'。单人居中构图，干净清晰的光线，无其他人物，无文字水印。';
}
const wardrobeRoot=c=>c.baseCharacterId||c.id;
// Keep one outfit per identity and remap global picture tags in one pass.
function replaceWardrobeVariant(cast,shot,variantId){
  const variant=cast.find(c=>c.id===variantId);
  if(!variant)return {...shot,characterIds:[...shot.characterIds]};
  const family=new Set(cast.filter(c=>wardrobeRoot(c)===wardrobeRoot(variant)).map(c=>c.id));
  const ids=shot.characterIds,first=ids.findIndex(id=>family.has(id));
  const characterIds=ids.filter(id=>!family.has(id));
  characterIds.splice(first<0?characterIds.length:first,0,variantId);
  const tag=pictureTag(cast.indexOf(variant)+1);
  let prompt=shot.prompt.replace(/<Picture\s+(\d+)>/gi,(all,n)=>family.has(cast[Number(n)-1]?.id)?tag:all);
  // Preserve prose (variant names may be clothing descriptions).
  if(!prompt.includes(tag))prompt='本镜参考人物：'+tag+'。'+prompt;
  return {...shot,prompt,characterIds};
}
function directorTimePeriod(prompt){
  // The final explicit anchor wins, including an anchor appended by preflight.
  const matches=[...prompt.matchAll(/(夜晚|雨夜|深夜|黑夜|夜景|夜色|午夜|晚间|夜幕)|(黄昏|傍晚|日落|夕阳)|(清晨|早晨|上午|正午|中午|白天|日光|晴天|烈日)/g)];
  const last=matches.at(-1);
  return last?(last[1]?'night':last[2]?'dusk':'day'):'';
}
function appendDirectorTimeAnchor(prompt,anchor){
  const text=String(prompt??'').trim();
  if(!anchor||text.includes(anchor))return text;
  const cleaned=text.replace(/[，、,；;：:]+$/,'').trim();
  return cleaned?cleaned+(/[。！？.!?]$/.test(cleaned)?'':'。')+'\n'+anchor:anchor;
}
function isCutawayShot(shot,cast){
  const ids=shot.characterIds||[],prompt=shot.prompt||'';
  // A character shot may explicitly carry the previous cutaway's atmosphere.
  // That backward reference is not a claim that the current shot is empty.
  const current=ids.length?prompt.replace(/(?:承接|紧接|延续|接续)上镜\s*(?:的\s*)?(?:特写|环境|场景)?空镜(?:氛围)?/g,''):prompt;
  return /(?:特写|环境|场景)?空镜|无人物入画/.test(current)||(cast.length>0&&ids.length===0);
}
function analyzeDirectorContinuity(cast,shots,loras=[]){
  const findings=[],variants=cast.some(c=>c.baseCharacterId),imageBacked=cast.some(c=>c.image);
  const timeAnchors={
    night:['夜晚/雨夜','窗外保持漆黑夜色与湿润街灯，延续同一夜晚时段。','室内窗外变白天'],
    dusk:['黄昏/傍晚','窗外保持黄昏暮色与夕阳余光，延续同一傍晚时段。','室内窗外骤亮或骤暗'],
    day:['白天/日光','窗外保持自然日光与白天天色，延续同一白天时段。','室内窗外变黑夜']
  };
  let establishedTime='',pendingLowerWear=false,chainLength=0;
  const location=p=>{const outdoor=/室外|门外|街头/.test(p),indoor=/室内|咖啡馆|房间|宾馆/.test(p);return outdoor===indoor?'':outdoor?'out':'in';};
  shots.forEach((shot,i)=>{
    const active=new Set(shot.characterIds),groups=new Map();
    for(const c of cast)if(active.has(c.id)){const root=wardrobeRoot(c);if(!groups.has(root))groups.set(root,[]);groups.get(root).push(c);}
    for(const group of groups.values())if(group.length>1&&group.some(c=>c.baseCharacterId)){
      const latest=group.filter(c=>c.baseCharacterId).at(-1);
      findings.push({level:'warn',code:'variant_conflict',shotIndex:i,message:'同一角色绑定了多个造型，建议仅保留「'+latest.name+'」。',action:{type:'keep_variant',shotIndex:i,value:latest.id}});
    }
    const p=shot.prompt||'',previous=i?location(shots[i-1].prompt||''):'',current=location(p);
    const cutawayChange=i>0&&isCutawayShot(shots[i-1],cast)!==isCutawayShot(shot,cast);
    const cutSuggested=i>0&&shot.transition!=='cut'&&(cutawayChange||/切到|镜头切至|片刻后|随后在|来到|进入|推门而出|走出|步出|回到室外|走上街头/.test(p)||(previous&&current&&previous!==current));
    if(cutSuggested)
      findings.push({level:'warn',code:'transition_mismatch',shotIndex:i,message:cutawayChange?'空镜与人物镜头切换建议使用切镜，避免 22 帧连续重叠导致人物生硬淡入或停顿。':'描述可能包含场景或时间跳跃，建议切镜。',action:{type:'set_transition',shotIndex:i,value:'cut'}});
    else if(i&&shot.transition==='cut'&&!cutawayChange&&/^\s*(承接上镜|紧接上镜|延续上镜)/.test(p))
      findings.push({level:'warn',code:'transition_mismatch',shotIndex:i,message:'描述明确承接上镜，建议连续。',action:{type:'set_transition',shotIndex:i,value:'continue'}});
    chainLength=i===0||shot.transition==='cut'?1:chainLength+1;
    if(chainLength===5){
      if(!cutSuggested) findings.push({level:'warn',code:'long_continue_chain',shotIndex:i,message:'同一连续组已达 5 镜，后半段容易出现主体漂移出画或画质模糊；建议在此镜借换景别切镜，并共同绑定同一场景空镜与角色造型图。',action:{type:'set_transition',shotIndex:i,value:'cut'}});
      // Count from the suggested boundary, even if a more specific warning already covers it.
      chainLength=1;
    }
    const period=directorTimePeriod(p),timeSkip=/次日|第二天|翌晨|天亮后|天黑后|到了晚上|入夜后/.test(p);
    if(i&&shot.transition==='cut'&&establishedTime&&!timeSkip&&period!==establishedTime){
      const [example,value,risk]=timeAnchors[establishedTime];
      findings.push({level:'warn',code:'time_of_day_drift',shotIndex:i,message:'切镜未明确延续前段时段（如「'+example+'」），跨组并行渲染容易出现'+risk+'等天色穿帮。',action:{type:'append_time_anchor',shotIndex:i,value}});
      // Keep the last consistent anchor until an explicit time jump resets it.
    }else if(timeSkip||period)establishedTime=period;
    if(/绝非|不要|不能出现|别出现|没有/.test(p))
      findings.push({level:'info',code:'negative_prompt_pitfall',shotIndex:i,message:'画面描述含否定/反向词，建议改写为正向可见特征（如「领口敞开清爽」），避免激活错误先验。'});
    if(imageBacked&&!variants&&/脱下|脱去|取下|摘下|换上|解开外套|只剩/.test(p))
      findings.push({level:'info',code:'wardrobe_no_variant',shotIndex:i,message:'检测到服装状态变化，可使用「派生造型」固定变化后的外观。'});
    // Keep the removal verb and garment in one clause; "长裤和衬衫，脱下衬衫"
    // must not count as removal of the trousers through the reverse match.
    const removedLower=/(?:脱下|脱去|褪下|脱掉|换下|解开|拉下)(?:(?![，、。；,.!！?？：:\r\n]|衬衫|上衣|外套|夹克|围巾).){0,8}(?:裤|裙)|(?:裤|裙)(?:(?![，、。；,.!！?？：:\r\n]|衬衫|上衣|外套|夹克|围巾).){0,8}(?:滑落|褪下|脱下|脱去|脱掉)/.test(p);
    const outerLower=/长裤|牛仔裤|休闲裤|西裤|短裤|长裙|短裙|半身裙|连衣裙/.test(p),innerLower=/内裤|平角内裤|三角内裤|蕾丝内裤|只剩内衣|两件套内衣/.test(p);
    if(removedLower)pendingLowerWear=false;
    if(i>0&&pendingLowerWear&&innerLower){
      findings.push({level:'warn',code:'garment_step_gap',shotIndex:i,message:'前镜仍穿着下装，但中间未交代脱下裤/裙的步骤即过渡到内层衣物，容易导致下装凭空消失，建议补写下装脱卸步骤。'});
      pendingLowerWear=false;
    }
    // Lowerwear may still be mentioned as a discarded prop in an underwear shot.
    // Only a new outerwear-only state starts another pending transition.
    if(outerLower&&!removedLower&&!innerLower&&!isCutawayShot(shot,cast))pendingLowerWear=true;
  });
  if(cast.length&&(loras.reduce((sum,l)=>sum+Number(l.strength||0),0)>1.2||loras.some(l=>Number(l.strength)>0.9)))
    findings.push({level:'warn',code:'lora_face_drift',shotIndex:-1,message:'LoRA 权重可能引起脸部漂移，建议「试拍此镜」或将单个 LoRA 权重降至 0.4–0.8。'});
  return findings;
}
function directorContinuityCard(d){
  const content=el('div','stack'),node=card('连续性预检',content);
  const refresh=()=>{
    const findings=analyzeDirectorContinuity(d.cast,d.shots,d.loras);
    content.replaceChildren(...(findings.length?findings.map(f=>row(badge(f.level==='warn'?'注意':'建议',f.level==='warn'?'warn':''),hint((f.shotIndex>=0?'镜 '+(f.shotIndex+1)+' · ':'')+f.message),
      f.action?button(f.action.type==='keep_variant'?'保留最新造型':f.action.type==='append_time_anchor'?'补全时段锚点':f.action.value==='cut'?'改为切镜':'改为连续',()=>{
        const s=d.shots[f.action.shotIndex];if(!s)return;
        if(f.action.type==='keep_variant')Object.assign(s,replaceWardrobeVariant(d.cast,s,f.action.value));
        else if(f.action.type==='append_time_anchor')s.prompt=appendDirectorTimeAnchor(s.prompt,f.action.value);
        else s.transition=f.action.value;
        render();
      },'compact'):null)):[badge('通过 · 未发现明显连续性风险','ready')]));
  };
  refresh();return {node,refresh};
}
function bindDirectorPrompt(prompt,cast,shotCharacterIds){
  if(!cast.length||!shotCharacterIds.length)return prompt;
  const active=activeCast(cast,shotCharacterIds);
  prompt=bindNames(mapOutsideDialogue(prompt,part=>remapPictures(part,cast,active)),active,active.map(c=>c.id));
  prompt=mapOutsideDialogue(prompt,part=>{
    active.forEach((c,i)=>{
      const name=namePattern(c.name);if(!name)return;
      const pattern=new RegExp('('+pictureTag(i+1)+')([ \\t]*)'+name.source,name.flags);
      part=part.replace(pattern,(all,tag,space,offset,whole)=>{
        const next=whole[offset+all.length];
        return tag+(space&&next&&!/[\s，。！？、：；,.!?:;]/.test(next)?space:'');
      });
    });
    return part;
  });
  const missing=active.map((_,i)=>i+1).filter(k=>!hasUnquotedPicture(prompt,k)).map(pictureTag);
  return missing.length?'本镜参考人物：'+missing.join('、')+'。'+prompt:prompt;
}
function missingDirectorBindings(shot,cast){
  return cast.map((c,i)=>({...c,tag:pictureTag(i+1)})).filter(c=>shot.characterIds.includes(c.id)&&!shot.prompt.includes(c.tag));
}
const DIRECTOR_SCRIPT_SYSTEM = `你是资深电影分镜导演兼 AI 多镜头视频提示词架构师。把故事写成真正可拍、可剪、可连续生成的画面，而不是文学摘要。
· 先建立全局连续性圣经 bible：setting 锁定空间布局、门窗方位、人物与道具的位置关系；lighting_palette 锁定光源方向、色温、阴影和色彩；wardrobe_arc 按剧情阶段记录服装、发型、配饰和道具状态的变化；continuity_rules 锁定视线、运动方向、轴线和角色身份。
· 每一镜必须推进叙事、动作或情绪，安排起承转合、铺垫与回收，后半段不得注水、重复原地走路/微笑/睡觉或无意义循环。时长越长越需要新的事件与可观察变化。
· 按帧数 / 24 计算每镜秒数：短镜集中一个清晰动作，长镜（≥150 帧，约 6–10 秒）必须有前段起始姿态 → 中段分步动作、眼神和物体运动 → 后段完成姿态或短暂定格，动作数量、幅度和节奏符合真实时间。
· 每镜 prompt 是自包含的视觉指令：明确景别、构图、摄像机运动，重述必要的空间、光影、服装锚点，说明承接上镜的结束姿势、位置、手中物件和视线，或明确切到新场景。同场景连续镜头默认使用 transition: continue；场景或时间跳跃、无人空镜切换或防长链漂移所需的景别/角度变化使用 cut；每个 continue 镜头开头明确状态延续：精确承接上镜结束时的服装、配饰、身体姿势/位置及道具状态。物理逻辑必须成立，例如前扣衫只能从正面解扣、物件不能凭空出现，换装须可追溯。
· 参考图是身份与外观依据，严格按用户给定的全局 <Picture k> 编号绑定，不能交换、虚构编号或仅写人名；characters 只列本镜所用的已有参考角色。未生成的参考资产不得提前占用编号。
· 若尚有参考槽位，assets 建议对连贯性最有价值的场景全景、关键道具、阶段造型等独立视觉参考图，附具体可绘制 prompt 和适用镜头号，现有角色与建议资产合计不超过 8。按用户帧数计划输出完整逐镜剧本。
· assets 中 type 为 scene 的 prompt 只描述空镜环境（空间、布局、材质、光线），prop 只描述独立静物（形状、颜色、材质），不写使用者、手或人与物品互动。两类资产 prompt 严禁出现「人物」「角色」「背景虚化」「适合人物居中」或 <Picture k>，不得包含面向人的构图；场景必须完全无人、无动物，道具必须独立展示。
· 自适应节奏：自动判断目标时长与创意体量。若长时长仅有一两句创意，忠于核心情节主动扩写合理的过渡微节拍、跨场景的空间移动、具体道具与家具互动、情绪递进和自然落地的结尾，绝不靠重复静止动作填时长；若短时长包含密集情节，保留最有视觉表现力的转折点，合并过渡节拍，使每镜清晰、不仓促。
· 严格去重：任意两镜不得复用相同句子或重复同一静态动作/情绪循环；每镜至少有一个具体的新视觉推进（空间位移、姿态变化、道具互动、换装步骤或镜头揭示）。必要的连续性视觉锚点可以重述，但不能替代新的动作。服装与物理步骤必须完整：例如穿着牛仔裤或外套时，须先展示合理的脱下/调整步骤再呈现内层衣物；绝不脱去用户明确要求保留的衣物。
· 构图安全：默认使用建立空间的全景、中远景或中景，主体头部和身体合理完整入画，保留头部空间（headroom）；仅在叙事需要时少量使用特写，避免连续极端局部特写、切头或主体被画面边缘截断。
· 居中构图与防边缘漂移：单人主体或核心角色默认位于画面中央区域；道具、台灯、家具仅为次要背景元素，不得占据半幅画面或把主体挤到左右边缘。连续镜头中摄像机轻柔横摇或平移跟随主体，保持主体居中、完整头部与充足头部空间，不切头、不在画面边缘裁切主体。
· 精确服装延续：每次换装或脱下衣物必须逐步呈现并实际完成，外衣、裙装不得在镜头之间无故消失，交代脱下衣物的去向。换装完成或处于内层衣物/内衣状态后，直到下一次有依据且完整呈现的换装，每一后续镜头必须逐件明确重述准确的颜色、面料/材质和衣物款式，并保持外衣去向一致；例如成人角色剧情已明确的服装状态可写为「身穿黑色蕾丝胸罩与配套黑色蕾丝内裤，外衣与裙装已脱下置于身侧」，不得缩写成「仅余内衣」或省略服装细节。不凭空增加换装或脱衣情节，儿童故事保持安全适龄。
· 涉及上下身多件外衣换装或脱卸（如衬衫与长裤/裙装）时，须逐件写出每件外衣的完整脱卸步骤与放置去向（先脱上衣再解扣褪下长裤或裙装），严禁只演上衣脱卸而让下装在镜间凭空消失。
· 插入无人空镜（环境或静物特写）时，进入空镜与从空镜切回人物镜头均须使用 transition: cut，避免 22 帧连续重叠导致人物在空镜中生硬淡入或停顿。
· 原生对白与声景：凡包含人物交谈/说话的镜头，必须用引号「…」写出简短自然、贴合当前画面与秒数预算的中文台词并标明说话人（每 4 秒约 8–15 字），禁止只写「两人交谈/边喝边聊」而不给具体台词；无需说话的镜头明确写「安静无对白，仅自然环境声（如雨声、脚步声、室内轻柔环境音）」。
· 已用 <Picture k> 指代角色时，直接写 <Picture k> 接动作，不要紧跟重复拼写角色中文名（如写「<Picture 1> 走下台阶」而非「<Picture 1> 林夏走下台阶」），避免原生音频误把角色名当台词反复念出。
· 行走与运动方向锁定：凡涉及行走、奔跑或移动镜头，必须显式锁定人物朝向与前进方向矢量（如「面向画面右侧自然迈步向前行走」「背对镜头沿街道向前走去」「正面迎向镜头缓步向前走近，镜头同步平稳后退跟拍」），相邻 continue 镜头保持一致行进方向，禁止在单镜内混写互相矛盾的移动方向，步态自然朝前迈步。
· 资产语义：assets 中 type 为 wardrobe 专指已有角色在剧情换装、脱外衣或摘下醒目配饰后的新阶段人物造型（供同脸图生图派生，如「林夏·室内无围巾」「周远·室内脱夹克白内搭」），单独静物衣物/围巾标为 prop 而非 wardrobe；assets.shots 仅填写实际需要该资产的镜头号（如雨停收伞后的镜头不绑定撑开的雨伞）。
· 空间左右归属：脱下的外衣、围巾、随身物品须写清左右归属与具体落点（如「左侧角色身后椅背」「右侧角色椅背」），跨镜不互换左右。
· 防长链漂移：同一场景连续 continue 镜头一般不超过 4 镜；更长同场景剧情可在第 4–5 镜处借景别或角度变化（如中景切中近景）插入一次 cut，继续共用同一场景空镜参考图，首帧主体直接位于画面中央，避免长链后半段主体出画或画质模糊。
· 正向视觉表达（禁用否定词）：每镜画面 shot.prompt 严禁使用「不要XX」「绝非XX」「没有XX」等否定/反向词，避免扩散模型激活错误先验；一律用正向可见视觉特征定义目标状态，例如「领口敞开清爽」「漆黑午夜窗玻璃映出暖黄吊灯」，而非「不要围巾」「绝非白天」。
· 环境因果与可观察物理细节：凡与剧情、道具或情绪相关的天气、风雪雨雾、冷暖光影、空间材质与环境声景，写明可观察的物理表现与交互反馈，例如逆光斜落雨丝、伞面水花、地面反光涟漪、风吹发丝衣摆、玻璃水珠、自然环境声，使人物持用道具和动作的因果在画面上成立。
· 跨镜环境与切镜首帧锚定：同一空间锁定建筑结构、门窗方位、家具摆位、主光方向/色温与窗外时段天色。跨 cut 切镜重述时段与窗外天色；每次切入新场景或跨时段时，首句即正向锁定新空间的整体色调、光线明暗、背景布局与窗外天色（如窗外漆黑夜色与街灯），避免纯色人物参考图把新镜首帧拉灰；真正时间跳跃须明示新时段。优先在 assets 中建议对切镜连续性最关键的无人空镜（scene）与阶段造型（wardrobe）参考图。
· 构图安全与道具尺度一致：一坐一站或有明显身高差的多人镜头优先使用中远景或全景，明确站立角色头顶留足空间、不切头，画面 prompt 用完整入画等正向描述；跨镜延续的随身道具与衣物须写明真实相对尺度与放置位置（如手持物相对手掌、身体的尺寸），避免尺度突变或凭空变化。
只输出严格的单一 JSON 对象（title、bible、assets、shots、notes），不得输出 Markdown、代码围栏或正文之外的解释。`;
const KIDS_SCRIPT_SYSTEM = `你是温暖明亮的儿童动画分镜导演。用安全、有趣、适龄的情节表现友谊、好奇心与合作，拒绝惊吓、危险模仿和暴力，儿童可以看懂每个可见动作的因果。
· 先写连续性圣经 bible（setting、lighting_palette、wardrobe_arc、continuity_rules），锁定场景布局、柔和光源与色调、角色体型/毛色/服装及阶段性道具变化。每个变化要有画面依据，不瞬移、不突然换装。
· 全片有清晰起承转合：引入愿望、遇到温和的小困难、尝试与合作、解决和温暖收束；不重复原地动作或静止微笑来填时长。
· 按每镜 frames / 24 秒分配动画动作密度，短镜聚焦单一动作，≥150 帧的长镜写出前段姿态 → 中段生动的分步动作与表情/视线 → 后段完成姿态与衔接。每镜重述景别、镜头运动、环境、光影、角色外观与上镜结束状态；同场景连续镜头使用 transition: continue，仅真正场景或时间跳跃使用 cut；每个 continue 镜头开头明确状态延续：精确承接上镜结束时的服装、配饰、身体姿势/位置及道具状态。
· 严格用已有全局 <Picture k> 指代参考角色，characters 列本镜所用角色，不新增编号。剩余槽位可建议场景、道具、造型参考资产，附绘图 prompt 和适用镜头号，合计最多 8 槽。
· assets 中 type 为 scene 的 prompt 只描述空镜环境（空间、布局、材质、光线），prop 只描述独立静物（形状、颜色、材质），不写使用者、手或人与物品互动。两类资产 prompt 严禁出现「人物」「角色」「背景虚化」「适合人物居中」或 <Picture k>，不得包含面向人的构图；场景必须完全无人、无动物，道具必须独立展示。
· 自适应节奏：自动判断目标时长与创意体量。若长时长仅有一两句创意，忠于核心情节主动扩写合理的过渡微节拍、跨场景的空间移动、具体道具与家具互动、情绪递进和自然落地的结尾，绝不靠重复静止动作填时长；若短时长包含密集情节，保留最有视觉表现力的转折点，合并过渡节拍，使每镜清晰、不仓促。
· 严格去重：任意两镜不得复用相同句子或重复同一静态动作/情绪循环；每镜至少有一个具体的新视觉推进（空间位移、姿态变化、道具互动、换装步骤或镜头揭示）。必要的连续性视觉锚点可以重述，但不能替代新的动作。服装与物理步骤必须完整：例如穿着牛仔裤或外套时，须先展示合理的脱下/调整步骤再呈现内层衣物；绝不脱去用户明确要求保留的衣物。
· 构图安全：默认使用建立空间的全景、中远景或中景，主体头部和身体合理完整入画，保留头部空间（headroom）；仅在叙事需要时少量使用特写，避免连续极端局部特写、切头或主体被画面边缘截断。
只输出单一严格 JSON 对象（title、bible、assets、shots、notes），不加 Markdown 或其他说明。`;
const IP_ROSTER_SYSTEM = `你是动画 IP 角色设定师与概念美术总监。依据可靠的既有作品资料或实际可用的检索工具核实角色名称、身份、作品版本与经典外观；不得声称完成未做的核实，不虚构、不重复、不把不同版本混为一谈。不确定时宁可少列可靠角色。
把外观转译为可直接绘制的纯视觉描述：物种/体型比例、脸部轮廓、眼睛、发型/毛色、标志性服装的剪裁、颜色与材质、配饰位置、典型表情和姿态。不要用抽象性格或剧情履历代替视觉特征。保持同一 IP 的动画画风及版本一致。
只输出单一严格 JSON 对象（ip、style、characters，每位含 name、role、appearance），无 Markdown、无额外解释。`;
const SCRIPT_OUTLINE_SYSTEM = `你是长片分镜的总导演与连续性统筹。此阶段只规划全局圣经和逐幕大纲，不写最终镜头 prompt。先以 bible 的 setting、lighting_palette、wardrobe_arc、continuity_rules 锁定空间、光影、服装阶段、道具状态和物理逻辑。按给定的每镜帧数 / 24 秒设计动作密度，拒绝注水和原地循环，使每幕推进新的事件并衔接上一幕结束状态；长镜规划前、中、后动作，儿童故事必须温暖安全、明确起承转合。同场景连续镜头默认使用 transition: continue；场景或时间跳跃、无人空镜切换或防长链漂移所需的景别/角度变化使用 cut；每个 continue 镜头开头明确状态延续：精确承接上镜结束时的服装、配饰、身体姿势/位置及道具状态。
只使用已有全局 <Picture k> 编号；在剩余槽位内提出真正有用的 assets（场景/道具/造型参考图，含名称、可绘制 prompt、适用镜头号）。acts 必须按时间顺序覆盖全部镜头且区间不重叠、不遗漏；每幕写 shot_range（首尾镜头号，1 起算）、goal、start_state、end_state 和 key_beats（每镜 shot 编号及 beat，说明推进、承接与结束状态）。保持要点精确，给后续逐镜展开留出空间。
· assets 中 type 为 scene 的 prompt 只描述空镜环境（空间、布局、材质、光线），prop 只描述独立静物（形状、颜色、材质），不写使用者、手或人与物品互动。两类资产 prompt 严禁出现「人物」「角色」「背景虚化」「适合人物居中」或 <Picture k>，不得包含面向人的构图；场景必须完全无人、无动物，道具必须独立展示。
· 自适应节奏：自动判断目标时长与创意体量。若长时长仅有一两句创意，忠于核心情节主动扩写合理的过渡微节拍、跨场景的空间移动、具体道具与家具互动、情绪递进和自然落地的结尾，绝不靠重复静止动作填时长；若短时长包含密集情节，保留最有视觉表现力的转折点，合并过渡节拍，使每镜清晰、不仓促。
· 严格去重：任意两镜不得复用相同句子或重复同一静态动作/情绪循环；每镜至少有一个具体的新视觉推进（空间位移、姿态变化、道具互动、换装步骤或镜头揭示）。必要的连续性视觉锚点可以重述，但不能替代新的动作。服装与物理步骤必须完整：例如穿着牛仔裤或外套时，须先展示合理的脱下/调整步骤再呈现内层衣物；绝不脱去用户明确要求保留的衣物。
· 构图安全：默认使用建立空间的全景、中远景或中景，主体头部和身体合理完整入画，保留头部空间（headroom）；仅在叙事需要时少量使用特写，避免连续极端局部特写、切头或主体被画面边缘截断。
· 居中构图与防边缘漂移：单人主体或核心角色默认位于画面中央区域；道具、台灯、家具仅为次要背景元素，不得占据半幅画面或把主体挤到左右边缘。连续镜头中摄像机轻柔横摇或平移跟随主体，保持主体居中、完整头部与充足头部空间，不切头、不在画面边缘裁切主体。
· 精确服装延续：每次换装或脱下衣物必须逐步呈现并实际完成，外衣、裙装不得在镜头之间无故消失，交代脱下衣物的去向。换装完成或处于内层衣物/内衣状态后，直到下一次有依据且完整呈现的换装，每一后续镜头必须逐件明确重述准确的颜色、面料/材质和衣物款式，并保持外衣去向一致；例如成人角色剧情已明确的服装状态可写为「身穿黑色蕾丝胸罩与配套黑色蕾丝内裤，外衣与裙装已脱下置于身侧」，不得缩写成「仅余内衣」或省略服装细节。不凭空增加换装或脱衣情节，儿童故事保持安全适龄。
· 涉及上下身多件外衣换装或脱卸（如衬衫与长裤/裙装）时，须逐件写出每件外衣的完整脱卸步骤与放置去向（先脱上衣再解扣褪下长裤或裙装），严禁只演上衣脱卸而让下装在镜间凭空消失。
· 插入无人空镜（环境或静物特写）时，进入空镜与从空镜切回人物镜头均须使用 transition: cut，避免 22 帧连续重叠导致人物在空镜中生硬淡入或停顿。
· 原生对白与声景：凡包含人物交谈/说话的镜头，必须用引号「…」写出简短自然、贴合当前画面与秒数预算的中文台词并标明说话人（每 4 秒约 8–15 字），禁止只写「两人交谈/边喝边聊」而不给具体台词；无需说话的镜头明确写「安静无对白，仅自然环境声（如雨声、脚步声、室内轻柔环境音）」。
· 已用 <Picture k> 指代角色时，直接写 <Picture k> 接动作，不要紧跟重复拼写角色中文名（如写「<Picture 1> 走下台阶」而非「<Picture 1> 林夏走下台阶」），避免原生音频误把角色名当台词反复念出。
· 行走与运动方向锁定：凡涉及行走、奔跑或移动镜头，必须显式锁定人物朝向与前进方向矢量（如「面向画面右侧自然迈步向前行走」「背对镜头沿街道向前走去」「正面迎向镜头缓步向前走近，镜头同步平稳后退跟拍」），相邻 continue 镜头保持一致行进方向，禁止在单镜内混写互相矛盾的移动方向，步态自然朝前迈步。
· 资产语义：assets 中 type 为 wardrobe 专指已有角色在剧情换装、脱外衣或摘下醒目配饰后的新阶段人物造型（供同脸图生图派生，如「林夏·室内无围巾」「周远·室内脱夹克白内搭」），单独静物衣物/围巾标为 prop 而非 wardrobe；assets.shots 仅填写实际需要该资产的镜头号（如雨停收伞后的镜头不绑定撑开的雨伞）。
· 空间左右归属：脱下的外衣、围巾、随身物品须写清左右归属与具体落点（如「左侧角色身后椅背」「右侧角色椅背」），跨镜不互换左右。
· 防长链漂移：同一场景连续 continue 镜头一般不超过 4 镜；更长同场景剧情可在第 4–5 镜处借景别或角度变化（如中景切中近景）插入一次 cut，继续共用同一场景空镜参考图，首帧主体直接位于画面中央，避免长链后半段主体出画或画质模糊。
· 正向视觉表达（禁用否定词）：每镜画面 shot.prompt 严禁使用「不要XX」「绝非XX」「没有XX」等否定/反向词，避免扩散模型激活错误先验；一律用正向可见视觉特征定义目标状态，例如「领口敞开清爽」「漆黑午夜窗玻璃映出暖黄吊灯」，而非「不要围巾」「绝非白天」。
· 环境因果与可观察物理细节：凡与剧情、道具或情绪相关的天气、风雪雨雾、冷暖光影、空间材质与环境声景，写明可观察的物理表现与交互反馈，例如逆光斜落雨丝、伞面水花、地面反光涟漪、风吹发丝衣摆、玻璃水珠、自然环境声，使人物持用道具和动作的因果在画面上成立。
· 跨镜环境与切镜首帧锚定：同一空间锁定建筑结构、门窗方位、家具摆位、主光方向/色温与窗外时段天色。跨 cut 切镜重述时段与窗外天色；每次切入新场景或跨时段时，首句即正向锁定新空间的整体色调、光线明暗、背景布局与窗外天色（如窗外漆黑夜色与街灯），避免纯色人物参考图把新镜首帧拉灰；真正时间跳跃须明示新时段。优先在 assets 中建议对切镜连续性最关键的无人空镜（scene）与阶段造型（wardrobe）参考图。
· 构图安全与道具尺度一致：一坐一站或有明显身高差的多人镜头优先使用中远景或全景，明确站立角色头顶留足空间、不切头，画面 prompt 用完整入画等正向描述；跨镜延续的随身道具与衣物须写明真实相对尺度与放置位置（如手持物相对手掌、身体的尺寸），避免尺度突变或凭空变化。
只输出严格单一 JSON 对象（title、bible、assets、acts），无 Markdown、无额外解释。`;
function defaultWorkflowSystemPrompt(kind){
  return ({director:DIRECTOR_SCRIPT_SYSTEM,kids:KIDS_SCRIPT_SYSTEM,ip:IP_ROSTER_SYSTEM,outline:SCRIPT_OUTLINE_SYSTEM})[kind]||DIRECTOR_SCRIPT_SYSTEM;
}
function shouldUseTwoStage(seconds,count=0){return Number(seconds)>=60||planFrames(seconds,Number(count)||0).length>=8;}
function raiseScriptTokens(config,seconds,count=0){
  const length=planFrames(seconds,Number(count)||0).length;
  const minimum=Number(seconds)>=150||length>=16?16384:Number(seconds)>=60||length>=8?8192:0;
  config.maxTokens=Math.max(Number(config.maxTokens)||2048,minimum);
  return config.maxTokens;
}
function scriptContext(premise,cast,seconds,count,style,isKids){
  const plan=planFrames(seconds,count);
  return (isKids?'扩写适合儿童观看的故事：温暖、有趣、无惊吓或危险模仿，鼓励友谊与合作，清晰起承转合。':'编写连贯的导演分镜剧本。')+
    '\n故事创意：'+premise+'\n风格：'+style+'\n参考角色（按素材顺序）：\n'+(cast.length?cast.map((c,i)=>pictureTag(i+1)+' '+c.name+((c.description||c.prompt)?'；外观：'+(c.description||c.prompt):'')).join('\n'):'无参考角色（不要在 prompt 中写入 <Picture k> 标记，characters 填空数组 []）')+
    '\n目标 '+seconds+' 秒，24fps；使用 '+plan.length+' 个镜头，逐镜帧数 '+JSON.stringify(plan)+'。逐镜帧数为原始帧预算，净时长按非首镜 continue 每次扣除 22 帧计算，cut 不扣帧。仅使用 5+17n 的帧数（39..243），1..'+directorShots()+' 镜，总帧数 <= '+directorFrames()+'。'+
    '\n逐镜时长预算：'+plan.map((frames,i)=>'镜 '+(i+1)+'：'+frames+' 帧 / '+(frames/24).toFixed(2)+' 秒').join('；')+
    '\n按预算安排动作，长镜写明前→中→后推进，短镜不挤入过多事件；每镜重述必要的视觉锚点与衔接。'+
    (cast.length?'最终必须在每镜 shot.prompt 正文里直接用上方全局编号 <Picture k> 指代已有参考角色，不能只写角色名；characters 只填本镜所用参考角色的名称。若附有参考图片，按图片名称中的编号核对身份和外观。若创意中的角色名与参考角色槽位名称略有出入，以该槽位的 <Picture k> 为唯一规范身份，characters 使用槽位名称，不混用两个名字。':'无参考角色，不要虚构参考图。')+
    '\n可建议至多 '+Math.max(0,8-cast.length)+' 张补充资产，assets 每项含 type（scene/prop/wardrobe）、name、prompt（独立可绘制描述）、shots（适用镜头序号数组，1 起算）；未加入的资产仅用自然语言描述，不得预先写成 <Picture k>。资产语义：assets 中 type 为 wardrobe 专指已有角色在剧情换装、脱外衣或摘下醒目配饰后的新阶段人物造型（供同脸图生图派生，如「林夏·室内无围巾」「周远·室内脱夹克白内搭」），单独静物衣物/围巾标为 prop 而非 wardrobe；assets.shots 仅填写实际需要该资产的镜头号（如雨停收伞后的镜头不绑定撑开的雨伞）。空间左右归属：脱下的外衣、围巾、随身物品须写清左右归属与具体落点（如「左侧角色身后椅背」「右侧角色椅背」），跨镜不互换左右。assets 中 type 为 scene 的 prompt 只描述空镜环境（空间、布局、材质、光线），prop 只描述独立静物（形状、颜色、材质），不写使用者、手或人与物品互动。两类资产 prompt 严禁出现「人物」「角色」「背景虚化」「适合人物居中」或 <Picture k>，不得包含面向人的构图；场景必须完全无人、无动物，道具必须独立展示。';
}
function scriptPrompt(premise,cast,seconds,count=0,style='',isKids=false){
  const subject=cast.length>=2?'<Picture 1> 和 <Picture 2>':cast.length?'<Picture 1>':'主角';
  const example={prompt:'中景：'+subject+'承接上镜停在木桌右侧，晨光从画面左侧窗户斜入，保留浅蓝布衣与桌边红色木盒；0–2 秒低头望向盒盖并伸手，2–5 秒缓缓掀盖、视线随盒盖抬起，镜头轻推跟随手部；最后双手扶住盒沿，保持朝向木桌，便于下一镜接手部特写。',frames:158,transition:'continue',characters:cast.slice(0,2).map(c=>c.name)};
  return scriptContext(premise,cast,seconds,count,style,isKids)+
    '\n仅输出一个 JSON 对象，不要 Markdown 或解释：{"title":"...","bible":{"setting":"...","lighting_palette":"...","wardrobe_arc":"...","continuity_rules":["..."]},"assets":[],"shots":['+JSON.stringify(example)+'],"notes":"..."}'+
    '\n上面的画面仅为约 6.58 秒长镜的密度与衔接写法示例，不是剧情内容或实际镜头数；必须按给定故事、视觉圣经及实际逐镜帧数生成全部镜头。transition 只能为 continue 或 cut。';
}
function scriptOutlinePrompt(premise,cast,seconds,count=0,style='',isKids=false){
  return scriptContext(premise,cast,seconds,count,style,isKids)+
    '\n阶段 1：先规划，不展开最终分镜。仅输出 JSON：{"title":"...","bible":{"setting":"...","lighting_palette":"...","wardrobe_arc":"...","continuity_rules":["..."]},"assets":[],"acts":[{"shot_range":[1,3],"goal":"叙事目标","start_state":"起始状态","end_state":"结束状态","key_beats":[{"shot":1,"beat":"起始姿态、动作推进、结束状态与衔接"}]}]}。区间示例仅说明格式；按实际计划覆盖每一镜，逐镜 key_beats 不得省略。';
}
function scriptExpandFromOutlinePrompt(premise,cast,seconds,count=0,style='',isKids=false,outline){
  return scriptPrompt(premise,cast,seconds,count,style,isKids)+
    '\n阶段 2：以下是阶段 1 的全局圣经、资产与分幕大纲。保留核心故事、锁定的 bible 和 assets，按原帧数预算逐镜展开；不要另起炉灶、漏镜或改变锁定的连续性状态。同场景连续镜头默认使用 transition: continue；场景或时间跳跃、无人空镜切换或防长链漂移所需的景别/角度变化使用 cut；每个 continue 镜头开头明确状态延续：精确承接上镜结束时的服装、配饰、身体姿势/位置及道具状态。主动审查并重写大纲中的重复节拍、无依据的空间回退，去重并补齐遗漏的服装与物理过渡步骤；不得脱去用户要求保留的衣物。按目标时长与创意体量自适应扩写或压缩，确保每镜有具体的新视觉推进，不复用相同句子或静态动作/情绪循环。默认全景、中远景或中景，保留头部空间，少量有目的地使用特写，避免切头和连续极端局部特写。居中构图与防边缘漂移：单人主体或核心角色默认位于画面中央区域；道具、台灯、家具仅为次要背景元素，不得占据半幅画面或把主体挤到左右边缘。连续镜头中摄像机轻柔横摇或平移跟随主体，保持主体居中、完整头部与充足头部空间，不切头、不在画面边缘裁切主体。精确服装延续：每次换装或脱下衣物必须逐步呈现并实际完成，外衣、裙装不得在镜头之间无故消失，交代脱下衣物的去向。换装完成或处于内层衣物/内衣状态后，直到下一次有依据且完整呈现的换装，每一后续镜头必须逐件明确重述准确的颜色、面料/材质和衣物款式，并保持外衣去向一致；例如成人角色剧情已明确的服装状态可写为「身穿黑色蕾丝胸罩与配套黑色蕾丝内裤，外衣与裙装已脱下置于身侧」，不得缩写成「仅余内衣」或省略服装细节。不凭空增加换装或脱衣情节，儿童故事保持安全适龄。正向视觉表达（禁用否定词）：每镜画面 shot.prompt 严禁使用「不要XX」「绝非XX」「没有XX」等否定/反向词，避免扩散模型激活错误先验；一律用正向可见视觉特征定义目标状态，例如「领口敞开清爽」「漆黑午夜窗玻璃映出暖黄吊灯」，而非「不要围巾」「绝非白天」。环境因果与可观察物理细节：凡与剧情、道具或情绪相关的天气、风雪雨雾、冷暖光影、空间材质与环境声景，写明可观察的物理表现与交互反馈，例如逆光斜落雨丝、伞面水花、地面反光涟漪、风吹发丝衣摆、玻璃水珠、自然环境声，使人物持用道具和动作的因果在画面上成立。跨镜环境与切镜首帧锚定：同一空间锁定建筑结构、门窗方位、家具摆位、主光方向/色温与窗外时段天色。跨 cut 切镜重述时段与窗外天色；每次切入新场景或跨时段时，首句即正向锁定新空间的整体色调、光线明暗、背景布局与窗外天色（如窗外漆黑夜色与街灯），避免纯色人物参考图把新镜首帧拉灰；真正时间跳跃须明示新时段。优先在 assets 中建议对切镜连续性最关键的无人空镜（scene）与阶段造型（wardrobe）参考图。构图安全与道具尺度一致：一坐一站或有明显身高差的多人镜头优先使用中远景或全景，明确站立角色头顶留足空间、不切头，画面 prompt 用完整入画等正向描述；跨镜延续的随身道具与衣物须写明真实相对尺度与放置位置（如手持物相对手掌、身体的尺寸），避免尺度突变或凭空变化。原生对白与声景：凡包含人物交谈/说话的镜头，必须用引号「…」写出简短自然、贴合当前画面与秒数预算的中文台词并标明说话人（每 4 秒约 8–15 字），禁止只写「两人交谈/边喝边聊」而不给具体台词；无需说话的镜头明确写「安静无对白，仅自然环境声（如雨声、脚步声、室内轻柔环境音）」。已用 <Picture k> 指代角色时，直接写 <Picture k> 接动作，不要紧跟重复拼写角色中文名（如写「<Picture 1> 走下台阶」而非「<Picture 1> 林夏走下台阶」），避免原生音频误把角色名当台词反复念出。行走与运动方向锁定：凡涉及行走、奔跑或移动镜头，必须显式锁定人物朝向与前进方向矢量（如「面向画面右侧自然迈步向前行走」「背对镜头沿街道向前走去」「正面迎向镜头缓步向前走近，镜头同步平稳后退跟拍」），相邻 continue 镜头保持一致行进方向，禁止在单镜内混写互相矛盾的移动方向，步态自然朝前迈步。资产语义：assets 中 type 为 wardrobe 专指已有角色在剧情换装、脱外衣或摘下醒目配饰后的新阶段人物造型（供同脸图生图派生，如「林夏·室内无围巾」「周远·室内脱夹克白内搭」），单独静物衣物/围巾标为 prop 而非 wardrobe；assets.shots 仅填写实际需要该资产的镜头号（如雨停收伞后的镜头不绑定撑开的雨伞）。空间左右归属：脱下的外衣、围巾、随身物品须写清左右归属与具体落点（如「左侧角色身后椅背」「右侧角色椅背」），跨镜不互换左右。涉及上下身多件外衣换装或脱卸（如衬衫与长裤/裙装）时，须逐件写出每件外衣的完整脱卸步骤与放置去向（先脱上衣再解扣褪下长裤或裙装），严禁只演上衣脱卸而让下装在镜间凭空消失。插入无人空镜（环境或静物特写）时，进入空镜与从空镜切回人物镜头均须使用 transition: cut，避免 22 帧连续重叠导致人物在空镜中生硬淡入或停顿。防长链漂移：同一场景连续 continue 镜头一般不超过 4 镜；更长同场景剧情可在第 4–5 镜处借景别或角度变化（如中景切中近景）插入一次 cut，继续共用同一场景空镜参考图，首帧主体直接位于画面中央，避免长链后半段主体出画或画质模糊。最终仍只输出剧本 JSON（不是 acts 大纲）。\n'+
    (outline?.structured?JSON.stringify(outline.plan):String(outline?.raw??outline??''));
}
// Accept fenced or surrounded JSON as well as the historical plain-text fallback.
function findJsonObject(raw,accept){
  for(let start=raw.indexOf('{');start>=0;start=raw.indexOf('{',start+1)){
    let depth=0,quote=false,escape=false,end=-1;
    for(let i=start;i<raw.length;i++){
      const ch=raw[i];if(quote){if(escape)escape=false;else if(ch==='\\')escape=true;else if(ch==='"')quote=false;}
      else if(ch==='"')quote=true;else if(ch==='{')depth++;else if(ch==='}'&&--depth===0){end=i;break;}
    }
    if(end<0)continue;
    try{const obj=JSON.parse(raw.slice(start,end+1));if(accept(obj))return obj;}catch{}
  }
  return null;
}
function scriptBible(value){
  return value&&typeof value==='object'&&!Array.isArray(value)&&Object.keys(value).length?value:typeof value==='string'&&value.trim()?value.trim():null;
}
function scriptAssets(value){
  if(!Array.isArray(value))return [];
  return value.filter(a=>typeof a?.name==='string'&&a.name.trim()&&typeof a?.prompt==='string'&&a.prompt.trim()).map(a=>({
    name:a.name.trim(),type:typeof a.type==='string'?a.type.trim():'',prompt:a.prompt.trim(),
    ...(Array.isArray(a.shots)?{shots:[...new Set(a.shots.filter(n=>Number.isInteger(n)&&n>0))]}:{})
  }));
}
function parseScriptOutline(raw){
  raw=safe(raw).trim();
  const plan=findJsonObject(raw,o=>Array.isArray(o?.acts)&&o.acts.length>0);
  const metadata=plan||findJsonObject(raw,o=>!!scriptBible(o?.bible)||Array.isArray(o?.assets));
  return {raw,structured:!!plan,plan,bible:scriptBible(metadata?.bible),assets:scriptAssets(metadata?.assets)};
}
function parseScript(raw,cast,seconds,outline=null){
  raw=safe(raw).trim();
  const resolve=(names,prompt)=>cast.filter((c,i)=>{
    const picture=pictureTag(i+1);
    return (Array.isArray(names)&&names.some(n=>[c.id,c.name,picture].some(v=>String(n).trim().toLowerCase()===String(v).toLowerCase())))||prompt.includes(picture)||mentionsName(prompt,c.name);
  }).map(c=>c.id);
  const parsedShot=(prompt,frames,names,transition)=>{
    const characterIds=resolve(names,prompt);
    return {prompt:bindNames(prompt,cast,characterIds),frames,characterIds,...(['continue','cut'].includes(transition)?{transition}:{})};
  };
  const obj=findJsonObject(raw,o=>Array.isArray(o?.shots)&&o.shots.some(s=>typeof s?.prompt==='string'&&s.prompt.trim()));
  const metadata={
    bible:scriptBible(obj?.bible)??outline?.bible??null,
    assets:Array.isArray(obj?.assets)?scriptAssets(obj.assets):scriptAssets(outline?.assets),
    notes:typeof obj?.notes==='string'?obj.notes:Array.isArray(obj?.notes)?obj.notes.filter(n=>typeof n==='string').join('\n'):''
  };
  if(obj){
    const items=obj.shots.filter(s=>typeof s?.prompt==='string'&&s.prompt.trim()).slice(0,directorShots()),plan=planFrames(seconds,items.length);
    const shots=items.map((s,i)=>parsedShot(s.prompt.trim(),snapH3(s.frames??plan[i]),s.characters??s.characterIds,s.transition));
    while(totalFrames(shots)>directorFrames()){const longest=shots.reduce((a,b)=>a.frames>=b.frames?a:b);longest.frames-=17;}
    return {title:obj.title||'生成剧本',shots,structured:true,...metadata};
  }
  const ticks=String.fromCharCode(96).repeat(3);
  const plain=raw.split('\n').filter(line=>!line.trim().startsWith(ticks)).join('\n');
  let lines=plain.split(/\n\s*\n|^\s*(?:#{1,6}\s*)?(?:(?:镜头|场景|Shot|Scene)\s*)?\d+\s*[.、:：)）]\s*/gmi).map(s=>s.trim()).filter(Boolean);
  if(lines.length>directorShots())lines=[...lines.slice(0,directorShots()-1),lines.slice(directorShots()-1).join('\n')];const plan=planFrames(seconds,lines.length);
  return {title:'生成剧本（文本整理）',shots:lines.map((prompt,i)=>parsedShot(prompt,plan[i],null)),structured:false,...metadata};
}
// One-based shot pairs, in display order. Ignore short fragments and cap the
// list so even an entirely repeated long script produces just one small hint.
function findDuplicateShots(shots){
  const grams=shots.map(({prompt})=>{
    const chars=Array.from(String(prompt??'').replace(/^\s*(?:大远景|大全景|中远景|中近景|中全景|大特写|远景|全景|中景|近景|特写|广角)\s*[:：]\s*/u,'')
      .replace(/<Picture\s+\d+>/gi,'').toLowerCase().replace(/[^\p{L}\p{N}\p{M}]/gu,''));
    if(chars.length<12)return null;
    return new Set(Array.from({length:chars.length-3},(_,i)=>chars.slice(i,i+4).join('')));
  });
  const pairs=[];
  for(let i=0;i<grams.length;i++){
    const a=grams[i];if(!a)continue;
    for(let j=i+1;j<grams.length;j++){
      const b=grams[j];if(!b)continue;
      let shared=0;for(const g of a)if(b.has(g))shared++;
      if(shared/(a.size+b.size-shared)>=0.65){
        pairs.push([i+1,j+1]);if(pairs.length===8)return pairs;
      }
    }
  }
  return pairs;
}
function duplicateShotWarning(shots){
  const node=hint('','warning duplicate-shot-warning');
  const refresh=()=>{
    const pairs=findDuplicateShots(shots());
    node.hidden=!pairs.length;
    node.textContent=pairs.length?'检测到高度重复分镜（'+pairs.map(([a,b])=>'镜 '+a+' / '+b).join('、')+'），建议开启深度思考或切换模型重生成，也可直接微调对应镜头。':'';
  };
  refresh();return {node,refresh};
}
function shotEditor(d,onPromptChange){
  const c=el('div','shots'),budget=badge('','ready');
  const update=()=>{const total=totalFrames(d.shots);budget.textContent='共 '+d.shots.length+' 镜 · '+total.toLocaleString('en-US')+' / '+directorFrames().toLocaleString('en-US')+' 原始帧 · 净时长 '+(netDirectorFrames(d.shots)/24).toFixed(2)+' 秒（连续镜扣除 22 帧）';budget.className='badge '+(total>directorFrames()?'warn':'ready');};
  update();add(c,row(label('分镜 / SHOTS'),budget));
  d.shots.forEach((s,i)=>{
    const bindingHint=hint('','binding-hint');
    const updateBinding=()=>{const missing=missingDirectorBindings(s,d.cast);bindingHint.hidden=!missing.length;bindingHint.textContent=missing.length?'提交时自动绑定：'+missing.map(c=>c.name+' → '+c.tag).join('、')+'（按本镜出场顺序重新编号）':'';};
    const cut=s.transition==='cut',transition=button(i===0?'首镜':cut?'切镜':'连续 (22帧衔接)',()=>{if(i===0)return;s.transition=s.transition==='cut'?'continue':'cut';render();},'compact shot-transition'+(cut&&i>0?' active':''));
    transition.disabled=i===0;
    transition.title=i===0?'首镜无衔接':'连续镜扣除 22 帧；切镜无重叠';
    transition.setAttribute('aria-pressed',String(cut&&i>0));
    const tile=card('',add(el('div','row shot-header'),el('h3','','镜头 '+(i+1)),transition,button('↑',()=>{if(i>0)[d.shots[i],d.shots[i-1]]=[d.shots[i-1],d.shots[i]];render();},'compact'),
      button('↓',()=>{if(i<d.shots.length-1)[d.shots[i],d.shots[i+1]]=[d.shots[i+1],d.shots[i]];render();},'compact'),
      button('删除',()=>{d.shots.splice(i,1);render();},'compact danger'),d===director?button('试拍此镜',()=>submitTask(()=>submitDirectorShotTest(d,i)),'compact'):null),
      promptField(s,'prompt','画面描述 · 景别、动作、环境与镜头运动',()=>{updateBinding();onPromptChange?.();}),
      field('帧数（39..243，5+17n）',s,'frames',{type:'number',number:true,min:39,max:243,step:17,onInput:update}));
    if(d.cast.length){tile.append(label('本镜头出场角色'),choices(Object.fromEntries(d.cast.map(c=>[c.id,c.name])),null,k=>{s.characterIds=s.characterIds.includes(k)?s.characterIds.filter(v=>v!==k):[...s.characterIds,k];render();}));
      [...tile.lastChild.children].forEach((b,j)=>{if(s.characterIds.includes(d.cast[j].id)){b.classList.add('active');b.setAttribute('aria-pressed','true');}});
      const inserts=el('div','pills');d.cast.forEach((character,k)=>inserts.append(button('+ 插入 '+pictureTag(k+1)+' '+character.name,()=>{
        s.prompt+=(s.prompt&&!/\s$/.test(s.prompt)?' ':'')+pictureTag(k+1);
        if(!s.characterIds.includes(character.id))s.characterIds.push(character.id);render();
      },'compact')));add(tile,inserts,bindingHint);updateBinding();}
    c.append(tile);
  });
  if(d.shots.length<directorShots())c.append(button('+ 添加镜头',()=>{d.shots.push({prompt:'',frames:73,characterIds:[]});render();}));
  return c;
}
function cloneCast(cast){return cast.map(c=>({...c,image:c.image?{...c.image}:null}));}
// Keep optional shot metadata (including transition) when importing a script.
function cloneShots(shots){return shots.map(s=>({...s,characterIds:[...s.characterIds]}));}
function directorMetadata(d){return {bible:d?.bible==null?null:JSON.parse(JSON.stringify(d.bible)),notes:d?.notes||''};}
function toDirector(cast,shots,video,metadata){director.cast=cloneCast(cast);director.shots=cloneShots(shots);if(video)Object.assign(director,videoSnapshot(video));Object.assign(director,directorMetadata(metadata||video));workflowTab='director';navigate('workflows');}
function textSnapshot(t){return {...textDefaults(),engine:t.engine,model:t.model,manual:!!t.manual,effort:t.effort,maxTokens:Number(t.maxTokens)||2048,thinking:!!t.thinking,system:t.system||'',twoStage:t.twoStage!==false};}
function videoSnapshot(d){return {width:d.width,height:d.height,seed:d.seed,upscale:!!d.upscale,upscaleMode:d.upscaleMode,videoModel:d.videoModel||"h3",loras:restoreLoras(d.loras)};}
function storySnapshot(d){return {tab:'kids',kidsTab:'story',premise:d.premise,seconds:d.seconds,count:Number(d.count)||0,expand:!!d.expand,text:textSnapshot(d.text),...videoSnapshot(d)};}
async function textWorkflowDraft(d,prepared=null){
  const workflowDraft=d===script||d.target!==undefined?{tab:'script',target:d.target,premise:d.premise,style:d.style,seconds:d.seconds,count:Number(d.count),text:textSnapshot(d.text)}:storySnapshot(d);
  const draftFiles={};
  workflowDraft.cast=await Promise.all(d.cast.map(async(c,i)=>{
    const entry={id:c.id,name:c.name,...((c.description||c.prompt)?{description:c.description||c.prompt}:{})};
    if(c.baseCharacterId)entry.baseCharacterId=c.baseCharacterId;
    if(c.libraryId)entry.libraryId=c.libraryId;
    // Codex's prepared attachment is already saved as a job reference. Reuse it
    // instead of uploading the same image again as a draft-only file.
    if(prepared?.[i])return {...entry,slot:prepared[i].name};
    if(c.libraryId)return entry;
    if(!c.image)return entry;
    const draftSlot='cast'+i,blob=await assetBlob(c.image);
    if(!blob.type.startsWith('image/')||blob.size>20*1048576)throw Error('角色参考图超过大小限制');
    draftFiles[draftSlot]={mime:blob.type,data:await b64(blob)};
    return {...entry,draftSlot};
  }));
  return {workflowDraft,draftFiles};
}
async function submitDirector(d,taskLabel){
  if(d.cast.length>8||d.cast.some(c=>!c.name.trim()||!c.image))throw Error('每位角色需要名称与参考图片');
  if(!d.shots.length||d.shots.length>directorShots()||d.shots.some(s=>!validH3(s.frames)||!s.prompt.trim())||totalFrames(d.shots)>directorFrames())throw Error('请选择 1–120 个有效镜头，合计不超过 14,400 帧，并填写画面描述');
  if(!validDimensions(d.width,d.height))throw Error('画面尺寸不符合要求');
  const model=d.videoModel??'h3';
  if(!['h3','h3_eros'].includes(model))throw Error('视频底模无效');
  const job={capability:'director',profile:(d.cast.length?'h3md_ref':'h3md')+(model==='h3_eros'?'_eros':''),width:d.width,height:d.height,
    shots:d.shots.map((s,i)=>({prompt:safe(bindDirectorPrompt(s.prompt,d.cast,s.characterIds)),frames:s.frames,
      ...(s.transition==='cut'?{transition:'cut'}:i>0?{transition:'continue'}:{}),
      ...(d.cast.length?{images:activeCast(d.cast,s.characterIds).map(c=>c.id)}: {})}))};
  attachLoras(job,d.loras);
  const slots={};if(d.cast.length)job.characters=d.cast.map((c,i)=>{slots['ref'+i]=c.image;return {id:c.id,name:safe(c.name),slot:'ref'+i};});
  if(d.seed!==''){const n=Number(d.seed);if(!Number.isSafeInteger(n))throw Error('随机种子无效');job.seed=n;}
  const workflowDraft={...(d===kids?storySnapshot(d):{tab:'director',...videoSnapshot(d)}),...directorMetadata(d),pictureBinding:'shot',cast:d.cast.map((c,i)=>({id:c.id,name:c.name,slot:'ref'+i,libraryId:c.libraryId,description:c.description||c.prompt||undefined,baseCharacterId:c.baseCharacterId||undefined}))};
  return api('media/submit',{kind:'media',job,files:await mediaFiles(slots),upscale:upscalePayload(d),engineTag:'workflow',taskLabel,workflowDraft,promptPreview:d.shots.map(s=>s.prompt).join('\n')});
}
async function submitDirectorShotTest(d,shotIndex){
  const source=d.shots[shotIndex];
  if(!Number.isInteger(shotIndex)||!source||source.characterIds.some(id=>!d.cast.some(c=>c.id===id)))throw Error('镜头或参考角色无效');
  const cast=activeCast(d.cast,source.characterIds),shot={...source,prompt:remapPictures(source.prompt,d.cast,cast),characterIds:[...source.characterIds]};
  delete shot.transition;
  return submitDirector({...d,cast,shots:[shot],upscale:false},'导演试拍 · 镜 '+(shotIndex+1));
}
function videoModelControls(d,onWeightChange){
  const routes=state.mediaCatalog?.routes?.director||{},eros=!state.mediaCatalog||Object.hasOwn(routes,'h3md_eros')||Object.hasOwn(routes,'h3md_ref_eros');
  const profile=(d.cast.length?'h3md_ref':'h3md')+(d.videoModel==='h3_eros'?'_eros':'');
  return add(el('div'),label('视频底模 / Video Model'),choices(eros?{h3:'H3 原版 (4步)',h3_eros:'H3 Eros Max (8步)'}:{h3:'H3 原版 (4步)'},d.videoModel,v=>{d.videoModel=v;render();}),
    eros?null:hint('此目录暂不支持 H3 Eros Max'+(d.videoModel==='h3_eros'?'（历史底模已保留，请确认或切换）':'')),h3LoraControls(d,'H3 LoRA 挂载',loraTaskContext('director',profile),onWeightChange));
}
function directorView(){const preflight=directorContinuityCard(director);return add(el('div'),hero('DIRECTOR / 导演模式','把故事拍成分镜','H3 多镜头创作 · 角色一致性 · 24fps'),
  card('角色 / CAST',castPicker(director,{library:false}),button('使用当前角色编写剧本',()=>{script.cast=cloneCast(director.cast);script.target='director';workflowTab='script';render();})),
  director.bible||director.notes?details('全局连续性圣经（对照参考）',scriptMetadata({...director,assets:[]})):null,
  preflight.node,card('导演分镜',shotEditor(director,preflight.refresh)),card('成片设置',videoModelControls(director,preflight.refresh),dimensions(director),field('随机种子（可选）',director,'seed',{type:'number'}),upscaleControls(director),
    button('生成导演视频',()=>submitTask(()=>submitDirector(director,'导演模式')),'primary submit')));}
function effectiveWorkflowSystem(config,kind){return config.system?.trim()||defaultWorkflowSystemPrompt(kind);}
function textEngine(d,kind='director'){
  const preview=el('pre','resulttext raw-result');preview.hidden=true;
  const editor=libraryTextEditor('自定义系统提示词（留空使用内置专业版）',d,'system',{maxLength:20000,placeholder:safe(defaultWorkflowSystemPrompt(kind)),bookmarkValue:()=>effectiveWorkflowSystem(d,kind),onInput:()=>{if(!preview.hidden)preview.textContent=safe(effectiveWorkflowSystem(d,kind));}});
  const previewButton=button('预览当前系统提示词',()=>{
    preview.hidden=!preview.hidden;preview.textContent=safe(effectiveWorkflowSystem(d,kind));
  },'compact');
  const reset=button('恢复内置默认',()=>{d.system='';editor.querySelector('textarea').value='';preview.textContent=safe(defaultWorkflowSystemPrompt(kind));},'compact');
  return add(el('div'),segments({codex:'CodexTask',llm:'本地模型'},d.engine,k=>{d.engine=k;render();}),
    d.engine==='codex'?codexControls(d):llmControls(d,true),
    details('系统提示词（默认使用内置专业版）+',editor,row(previewButton,reset),preview,
      kind!=='ip'?hint('两阶段模式的规划使用内置大纲提示词；自定义提示词作用于最终分镜。'):null));
}
function twoStageControls(d){
  if(d.text.twoStage===undefined)d.text.twoStage=true;
  const length=planFrames(d.seconds,Number(d.count)).length,active=shouldUseTwoStage(d.seconds,Number(d.count));
  return add(el('div'),check('长剧本两阶段连贯规划（先圣经大纲再分镜）',d.text,'twoStage',render),
    hint('当前共 '+length+' 镜 · '+(active&&d.text.twoStage!==false?'将先规划全局圣经与分幕大纲，再展开逐镜分镜':active?'直接生成逐镜分镜':'短剧本直接生成（≥60 秒或 ≥8 镜时自动两阶段）')));
}
// Keep global Picture numbering even if some cast slots currently lack images.
async function prepareScriptImages(cast){
  if(cast.length>8)throw Error('最多八个参考槽位');
  const images=[];
  for(const [i,c] of cast.entries()){
    if(!c.image){images.push(null);continue;}
    try{
      const source=await assetBlob(c.image);
      let blob=await imagePrepared(source,3000000,3072);
      if(blob.size>5*1048576)blob=await imagePrepared(source,1000000,1536);
      if(!blob.type.startsWith('image/')||!blob.size||blob.size>5*1048576)throw Error('图片尺寸超限');
      images.push({blob,mime:blob.type,name:(pictureTag(i+1)+' '+c.name).slice(0,200)});
    }catch{throw Error('无法准备 '+pictureTag(i+1)+' 参考图，请重新选择图片');}
  }
  return images;
}
async function generateText(config,prompt,taskLabel,{kind='director',extra={},images=[]}={}){
  const system=effectiveWorkflowSystem(config,kind);
  const d={...config,prompt,mode:'text',system,instructions:system,images:images.filter(Boolean)};
  const job=await submitTask(()=>config.engine==='codex'?submitCodex(d,{engineTag:'workflow',taskLabel,...extra}):submitLlm(d,{engineTag:'workflow',taskLabel,...extra}),false);
  toast(taskLabel+'已提交，等待结果…',true);
  const result=await new Promise(resolve=>waitJob(job.localId,resolve));
  if(result.status==='cancelled')throw Error(taskLabel+'已取消');
  if(result.status!=='completed'||!result.result?.text?.trim())throw Error(result.errorMessage||taskLabel+'未返回有效文本');
  return result.result.text;
}
const scriptRuns=new Map();
function refreshScriptWorkflow(d){
  if(page==='workflows'&&(d===script?workflowTab==='script':workflowTab==='kids'&&kids.tab==='story')&&!$('dialog').open)render();
}
function scriptRunControls(d){
  const run=scriptRuns.get(d);
  return run?row(hint(run.stop?'已停止后续生成，等待当前任务结束…':run.stage+'… 可在任务页查看进度或取消当前任务'),
    button('停止后续生成',()=>{run.stop=true;refreshScriptWorkflow(d);},'compact danger')):null;
}
// Blob identity is part of the cast: replacing a photo must invalidate its outline.
const scriptBlobIds=new WeakMap();
let scriptBlobSequence=0;
function scriptCoreSignature(d){
  const cast=d.cast.map(c=>{
    const blob=c.image?.blob;
    if(blob&&!scriptBlobIds.has(blob))scriptBlobIds.set(blob,++scriptBlobSequence);
    return [c.id,c.name,c.description||c.prompt||'',c.libraryId,c.baseCharacterId,blob?scriptBlobIds.get(blob):c.image?.url];
  });
  return JSON.stringify([d.premise,Number(d.seconds),Number(d.count)||0,d===kids?'温暖的儿童动画':d.style,d===kids?'kids':d.target,cast]);
}
function matchingScriptOutline(d){
  return d.lastOutline?.signature===scriptCoreSignature(d)?d.lastOutline.outline:null;
}
function scriptInputSignature(d){
  return JSON.stringify([scriptCoreSignature(d),d.expand,d.shots]);
}
async function generateScriptWorkflow(d,{outline=null}={}){
  if(scriptRuns.has(d))throw Error('正在生成剧本，请稍候');
  if((hasActiveAssetRuns()||variantRun)&&(d===script||outline))throw Error('请等待参考图生成结束');
  if(!d.premise.trim())throw Error('请输入故事创意');
  if(d.cast.length>8||d.cast.some(c=>!c.name.trim()))throw Error('请填写参考角色名称，最多八个参考槽位');
  raiseScriptTokens(d.text,d.seconds,d.count);
  const snapshot={...d,cast:cloneCast(d.cast),text:textSnapshot(d.text)},signature=scriptInputSignature(d),coreSignature=scriptCoreSignature(d);
  const ensureCurrentDraft=()=>{
    if(scriptInputSignature(d)!==signature)
      throw Error('创作草稿已修改，本次结果保留在任务历史中，请从历史恢复后核对分镜');
  };
  const isKids=d===kids||d.target==='kids',kind=isKids?'kids':'director',taskLabel=d===kids?'小朋友扩展剧情':'剧本生成';
  const args=[snapshot.premise,snapshot.cast,snapshot.seconds,Number(snapshot.count)||0,d===kids?'温暖的儿童动画':snapshot.style,isKids];
  const twoStage=snapshot.text.twoStage&&shouldUseTwoStage(snapshot.seconds,snapshot.count);
  const run={stage:'正在准备参考素材',stop:false};scriptRuns.set(d,run);refreshScriptWorkflow(d);
  try{
    const images=snapshot.text.engine==='codex'?await prepareScriptImages(snapshot.cast):[];
    const extra=await textWorkflowDraft(snapshot,snapshot.text.engine==='codex'?images:null);
    if(run.stop)return null;
    if(!outline&&twoStage){
      run.stage='阶段 1 / 2 · 剧本规划';refreshScriptWorkflow(d);toast(run.stage,true);
      const raw=await generateText({...snapshot.text,system:''},scriptOutlinePrompt(...args),'剧本规划',{kind:'outline',extra,images});
      outline=parseScriptOutline(raw);
      if(scriptCoreSignature(d)===coreSignature)d.lastOutline={outline,signature:coreSignature};
      if(run.stop)return null;
      ensureCurrentDraft();
    }
    run.stage=outline?'阶段 2 / 2 · '+taskLabel:taskLabel;refreshScriptWorkflow(d);toast(run.stage,true);
    const finalExtra=outline?{...extra,workflowDraft:{...extra.workflowDraft,outline}}:extra;
    const raw=await generateText(snapshot.text,outline?scriptExpandFromOutlinePrompt(...args,outline):scriptPrompt(...args),taskLabel,{kind,extra:finalExtra,images});
    if(run.stop)return null;
    const result=parseScript(raw,snapshot.cast,snapshot.seconds,outline);
    if(!result.shots.length)throw Error('未生成有效分镜，请查看任务结果或重新生成');
    ensureCurrentDraft();
    Object.assign(d,result,{raw,lastOutline:null});toast(d===kids?'剧情已扩展，请核对分镜':'剧本已生成');return result;
  }finally{
    if(run.stop)toast('已停止后续生成，当前任务结果保留在历史中');
    scriptRuns.delete(d);refreshScriptWorkflow(d);
  }
}
function characterEdit(item){
  const d={name:item.name,group:item.group,prompt:item.prompt,image:null},form=el('div','stack'),holder=el('div');
  const reopen=()=>openDialog('编辑角色',form);
  const show=()=>holder.replaceChildren(fileInput('image',[d.image||item],a=>{d.image=a;show();},{prepare:3000000,resumeCamera:reopen}));
  show();add(form,field('名称',d,'name'),field('IP 分组',d,'group',{options:Object.fromEntries(state.characters.groups.map(g=>[g,g]))}),promptField(d,'prompt','角色外观设定'),holder,
    button('保存角色',async()=>{const body={name:d.name,group:d.group,prompt:d.prompt};if(d.image)Object.assign(body,{mime:d.image.mime,dataBase64:await b64(d.image.blob)});await api('characters/items/'+item.id,body,'PUT');closeDialog();await reload();},'primary'));
  reopen();
}
function selectIp(group){kids.group=group;kids.ipName=group;if(kids.rosterIp!==group){kids.roster=[];kids.rosterIp='';kids.rosterStyle='';}}
function characterGroupDialog(){ask('创建 IP 分组',{name:''},[['分组名称','name',{}]],async d=>{await api('characters/groups',d);selectIp(d.name.trim());await reload();});}
function characterUpload(group){
  const queue=[],c=el('div','stack');let submitting=false,next=1;
  const reopen=()=>openDialog('导入角色图片',c);
  const show=()=>{
    const input=fileInput('image',[],assets=>{
      if(submitting)return;
      for(const image of assets)queue.push({image,name:defaultCharacterName(image.name,next++),prompt:''});
      show();
    },{multiple:true,batch:true,prepare:3000000,capacity:()=>submitting?0:Infinity,caption:'批量选择图片',resumeCamera:reopen});
    const list=el('div','stack');
    for(const item of queue){
      const remove=button('移除',()=>{queue.splice(queue.indexOf(item),1);show();},'compact danger');remove.disabled=submitting;
      add(list,add(el('div','character-upload-item'),mediaPreview(item.image,'image'),
        add(el('div','stack'),field('角色名称',item,'name',{disabled:submitting}),field('外观描述（可选）',item,'prompt',{area:true,disabled:submitting}),remove)));
    }
    const submit=button('批量收录角色 ('+queue.length+' 张)',async()=>{
      if(submitting||!queue.length)return;
      if(queue.some(item=>!item.name.trim()))throw Error('请输入角色名称');
      submitting=true;show();
      try{
        while(queue.length){
          const {name,prompt,image}=queue[0];
          await api('characters/items',{group,name:name.trim(),prompt,sourceEngine:'import',mime:image.mime,dataBase64:await b64(image.blob)});
          queue.shift();
        }
        closeDialog();
      }finally{submitting=false;show();await reload();}
    },'primary');
    submit.disabled=submitting||!queue.length;
    c.replaceChildren(input,list,submit);
  };
  show();reopen();
}
function ipRosterPrompt(ip,notes='',count=6){
  return '整理 IP「'+ip+'」的主要角色。根据已知资料或可用搜索工具核实角色，不要虚构或重复。列出'+(Number(count)===0?'4–8':Number(count))+' 位核心角色。\n补充要求：'+notes+
    '\n外观描述须准确、纯视觉且可直接绘制：种族、体型比例、面部与眼睛、发型或毛色、标志性服装的剪裁与材质、配饰位置、配色、典型神态；标明一致的作品画风，不确定的角色宁可不列。仅输出严格 JSON，不要 Markdown 或解释：{"ip":"...","style":"...","characters":[{"name":"中文名（可选英文名）","role":"定位/身份","appearance":"详细视觉外观"}]}';
}
function parseIpRoster(raw){
  raw=String(raw??'');const seen=new Set(),characters=[];
  const str=v=>typeof v==='string'?v.trim():'';
  const push=(name,role,appearance)=>{
    name=str(name);const key=name.normalize('NFKC').toLowerCase().replace(/\s+/g,'');
    if(!key||seen.has(key)||characters.length>=12)return;
    seen.add(key);characters.push({id:'ip-'+characters.length,name,role:str(role),appearance:str(appearance),selected:true});
  };
  for(let start=raw.indexOf('{');start>=0;start=raw.indexOf('{',start+1)){
    let depth=0,quoted=false,escape=false;
    for(let i=start;i<raw.length;i++){
      const c=raw[i];
      if(quoted){if(escape)escape=false;else if(c==='\\')escape=true;else if(c==='"')quoted=false;continue;}
      if(c==='"')quoted=true;else if(c==='{')depth++;else if(c==='}'&&--depth===0){
        try{const d=JSON.parse(raw.slice(start,i+1));if(Array.isArray(d.characters)){
          for(const v of d.characters)if(v&&typeof v==='object')push(v.name,v.role,v.appearance);
          return {ip:str(d.ip),style:str(d.style),characters,structured:true};
        }}catch{}break;
      }
    }
  }
  for(const line of raw.split(/\r?\n/)){
    const m=line.match(/^\s*(?:\d+\s*[.、)）]|[-*•])?\s*\**([^：:\r\n]{1,80}?)\**\s*[：:]\s*\**(.+?)\s*$/);
    if(m&&!/^[{\[\x60]/.test(m[1]))push(m[1].replace(/\*+$/,''),'',m[2]);
  }
  return {ip:'',style:'',characters,structured:false};
}
function characterPrompt(group,name,appearance,sheetStyle='single',hasReference=false,engine='media'){
  const layouts={
    single:'单角色全身正面或三分之四视角，清晰轮廓，稳定比例，纯净背景。',
    turnaround:'同一角色的多角度三视图：正面、侧面、背面正交全身视图并排，体型比例、服装和颜色完全一致，干净的中性摄影棚背景。',
    expressions:'宽幅 16:9 多角度 + 多表情图鉴：左侧三分之一为全身正面中性姿势，右侧三分之二为整齐的 2×3 六格特写（正面、左/右三分之四视角），开心微笑、兴奋、惊讶、坚定、好奇、大笑；同一角色、发型、服装、颜色完全一致，细白色分隔线。'
  };
  const identity=engine==='codex'&&appearance?.trim()?'绘制一张角色参考设定图。外观特征：':'为「'+group+'」中的角色「'+name+'」绘制一致的角色参考设定图。 外观：';
  return identity+(appearance||'')+'。'+(layouts[sheetStyle]||layouts.single)+
    '均匀柔光，无文字、标签、数字、标志、水印或其他人物，适合后续视频参考。'+(hasReference?'以附带参考图片为唯一身份依据，严格保留原图的面部特征、体型比例、发型/毛色、服饰和配色，不改变角色身份。':'');
}
const imageDraftKeys=['group','name','appearance','sheetStyle','imageEngine','model','manual','effort','size','quality','imageProfile','imageWidth','imageHeight','imageUpscale','imageUpscaleMode'];
function characterDraft(d){return {tab:'kids',kidsTab:'library',...Object.fromEntries(imageDraftKeys.map(k=>[k,d[k]]))};}
function discoveryDraft(){return {...characterDraft(kids),ipName:kids.ipName.trim(),ipNotes:kids.ipNotes,ipCount:Number(kids.ipCount),discoverText:textSnapshot(kids.discoverText)};}
function refreshKids(){if(page==='workflows'&&workflowTab==='kids'&&!$('dialog').open)render();}
function ensureKidsIdle(){if(kidsBatch.active||kids.discovering)throw Error('请等待当前角色发现或批量生成结束');}
function validateCharacterSettings(d,reference=false){
  if(d.imageEngine==='codex'){if(!d.model?.trim())throw Error('请先在图像引擎设置中选择模型或输入模型 ID');}
  else if(hasDimensions(reference?'image_to_image':'text_to_image',{profile:reference&&d.imageProfile==='portrait'?'flux':d.imageProfile})&&!validDimensions(d.imageWidth,d.imageHeight))throw Error('画面尺寸不符合要求');
}
async function ensureIpGroup(group){
  if(!group)throw Error('请输入 IP 名称');
  if(!state.characters.groups.includes(group)){const result=await api('characters/groups',{name:group});state.characters=result;}
}
async function submitCharacter(d,existing=null,reference=null){
  const group=d.group.trim(),name=d.name.trim();
  if(!group||!name)throw Error('请输入 IP 名称与角色名称');
  validateCharacterSettings(d,!!reference);
  const prompt=characterPrompt(group,name,d.appearance,d.sheetStyle,!!reference,d.imageEngine);
  const workflow={type:'character',group,name,prompt:d.appearance,sheetStyle:d.sheetStyle,sourceEngine:d.imageEngine,itemId:existing?.id,
    upscaleAfter:d.imageEngine==='codex'&&d.imageUpscale,mode:d.imageUpscaleMode};
  const workflowDraft=characterDraft({...d,group,name});
  const extra={engineTag:'workflow',taskLabel:'IP 角色生成',workflow,workflowDraft};
  return submitTask(async()=>{
    if(d.imageEngine==='codex')return submitCodex({...d,mode:'image',prompt,images:reference?[reference]:[]},extra);
    const capability=reference?'image_to_image':'text_to_image',profile=reference&&d.imageProfile==='portrait'?'flux':d.imageProfile;
    const job={capability,profile,prompt};
    if(hasDimensions(capability,{profile})){
      if(!validDimensions(d.imageWidth,d.imageHeight))throw Error('画面尺寸不符合要求');
      Object.assign(job,{width:d.imageWidth,height:d.imageHeight});
    }
    return api('media/submit',{kind:'media',job,files:await mediaFiles(reference?{image:reference}:{}),
      upscale:d.imageUpscale?{enabled:true,mode:d.imageUpscaleMode}:undefined,...extra});
  },false);
}
async function generateCharacter(existing=null,reference=null,override={}){
  ensureKidsIdle();
  const d={...kids,group:existing?.group||kids.group||kids.ipName,...override};
  await ensureIpGroup(d.group.trim());
  kids.group=d.group.trim();
  await submitCharacter(d,existing,reference);
  toast('角色生成已提交，完成后自动收录素材库');
}
async function discoverIp(auto=false){
  ensureKidsIdle();
  const draft=discoveryDraft(),group=draft.ipName;
  if(!group)throw Error('请输入 IP 名称');
  if(auto)validateCharacterSettings(draft);
  const config=draft.discoverText;
  kids.discovering=true;refreshKids();
  try{
    const raw=await generateText(config,ipRosterPrompt(group,draft.ipNotes,draft.ipCount),'IP 角色发现',{kind:'ip',extra:{workflowDraft:draft}});
    const roster=parseIpRoster(raw);
    if(!roster.characters.length)throw Error('未发现有效角色，请调整要求后重试');
    kids.ipName=group;kids.rosterIp=group;kids.rosterStyle=roster.style;kids.roster=roster.characters;
    kids.discovering=false;refreshKids();toast('已整理 '+kids.roster.length+' 位主要角色');
    if(auto)await startKidsBatch(kids.roster,group,{...draft,rosterStyle:roster.style});
  }finally{kids.discovering=false;refreshKids();}
}
async function waitCharacterJob(job){
  const result=await new Promise(resolve=>waitJob(job.localId,resolve));
  const outcome=await processWorkflow(result);
  return outcome?.localId?waitCharacterJob(outcome):outcome===true;
}
async function startKidsBatch(candidates=kids.roster.filter(c=>c.selected),group=kids.ipName,settings=kids){
  ensureKidsIdle();
  group=group.trim();
  const queue=candidates.map(c=>({...c,name:c.name.trim()})),config={...settings};
  if(!group||!queue.length||queue.some(c=>!c.name))throw Error('请输入 IP 名称并选择名称完整的角色');
  validateCharacterSettings(config);
  Object.assign(kidsBatch,{active:true,group,total:queue.length,done:0,failed:0,currentName:'',cancel:false,queue});
  refreshKids();
  try{
    await ensureIpGroup(group);kids.group=group;refreshKids();
    while(kidsBatch.queue.length&&!kidsBatch.cancel){
      const c=kidsBatch.queue.shift();kidsBatch.currentName=c.name;refreshKids();
      try{
        const job=await submitCharacter({...config,group,name:c.name,appearance:[c.appearance,c.role,config.rosterStyle,config.ipNotes].filter(Boolean).join('；')});
        if(await waitCharacterJob(job))kidsBatch.done++;else kidsBatch.failed++;
      }catch(e){kidsBatch.failed++;toast('「'+c.name+'」生成失败：'+e.message);}
      refreshKids();
    }
  }finally{
    kidsBatch.active=false;kidsBatch.currentName='';kidsBatch.queue=[];refreshKids();
    toast((kidsBatch.cancel?'已停止剩余队列':'批量生成结束')+' · 完成 '+kidsBatch.done+'，失败 '+kidsBatch.failed);
  }
}
function expandCharacter(item){
  const d={sheetStyle:'expressions',save:'new'};
  ask('多角度 / 表情',d,[['形态','sheetStyle',{options:{expressions:sheetStyles.expressions,turnaround:sheetStyles.turnaround}}],['保存方式','save',{options:{new:'另存为新角色素材',replace:'覆盖替换原图'}}]],v=>
    generateCharacter(v.save==='replace'?item:null,item,{group:item.group,name:v.save==='replace'?item.name:item.name+' · '+(v.sheetStyle==='expressions'?'多表情':'三视图'),appearance:item.prompt,sheetStyle:v.sheetStyle}));
}
function libraryView(){
  const groupList=state.characters.groups||[];
  if(!kids.group)kids.group=groupList[0]||'';
  if(!kids.ipName)kids.ipName=kids.group;
  const pane=el('div'),library=card('IP 角色工坊',kids.group&&!groupList.includes(kids.group)?hint('原 IP 分组：'+kids.group+'（已不存在，请重新创建或选择）','warning'):null,row(button('前往统一素材库 →',()=>{const folder=libraryData().folders.find(f=>f.name==='角色 IP'&&f.parentId==null);selectLibraryFolder(folder?.id||'__all__');libraryUI.type='all';libraryUI.query='';libraryUI.favoriteOnly=false;libraryUI.includeSubfolders=true;navigate('library');}),button('+ 创建 IP 分组',characterGroupDialog),
    kids.group?button('删除空分组',async()=>{ensureKidsIdle();if(confirm('删除此空分组？')){await api('characters/groups',{name:kids.group},'DELETE');await reload();}},'danger'):null,
    kids.group?button('导入角色图片',()=>characterUpload(kids.group)):null),choices(Object.fromEntries(groupList.map(g=>[g,g])),kids.group,g=>{selectIp(g);render();}));
  const list=el('div','cast');for(const item of libraryItems().filter(c=>c.group===kids.group)){
    const tile=el('div','character-card');add(tile,mediaPreview(item,'image'),el('h3','',item.name),hint(item.prompt),badge(engines[item.sourceEngine]||'相册导入'),
      row(button('编辑 / 替换',()=>characterEdit(item),'compact'),button('重新生成',()=>{if(confirm('使用当前生成设置重新生成「'+safe(item.name)+'」？'))return generateCharacter(item,null,{name:item.name,appearance:item.prompt});},'compact'),
      button('多角度 / 表情',()=>expandCharacter(item),'compact'),
      button('删除',async()=>{if(confirm('删除此角色？')){await api('characters/items/'+item.id,{},'DELETE');await reload();}},'compact danger')));list.append(tile);
  }
  const saved=card('已收录角色 · '+(kids.group||'未选择 IP'),list,list.children.length?null:hint('当前分组暂无角色。导入已有图片或生成新角色。'));
  const locked=kidsBatch.active||kids.discovering;
  const action=(label,fn,cls)=>{const b=button(label,fn,cls);b.disabled=locked;return b;};
  const discovery=card('按 IP 自动生成主要角色',field('IP 名称',kids,'ipName',{placeholder:'如 汪汪队、小马宝莉、奥特曼'}),
    field('补充要求（可选）',kids,'ipNotes',{area:true,placeholder:'3D 动画风格，重点生成核心主角'}),
    pillField('角色数量',{4:'4 位',6:'6 位（推荐）',8:'8 位',0:'自动'},kids,'ipCount'),
    pillField('生图形态',sheetStyles,kids,'sheetStyle'),label('角色发现引擎'),textEngine(kids.discoverText,'ip'),
    hint('自动整理仅生成可编辑清单；一键批量生图将使用下方图像引擎与超清设置。'),
    row(action('自动整理主要角色',()=>discoverIp()),action('一键整理并批量生图',()=>discoverIp(true),'primary')));
  if(kids.discovering)add(discovery,hint('正在发现主要角色，请稍候…'));
  if(kidsBatch.active){
    const status=card('正在批量生成 '+Math.min(kidsBatch.done+kidsBatch.failed+1,kidsBatch.total)+' / '+kidsBatch.total+' · '+kidsBatch.currentName,
      hint(kidsBatch.group+'（已完成 '+kidsBatch.done+'，失败 '+kidsBatch.failed+'）'),
      button(kidsBatch.cancel?'正在等待当前角色完成':'停止剩余队列',()=>{kidsBatch.cancel=true;refreshKids();},'danger'));
    status.classList.add('ip-batch-status');add(pane,status);
  }
  else if(kidsBatch.total)add(pane,hint(kidsBatch.group+' · '+(kidsBatch.cancel?'已停止剩余队列':'批量生成结束')+' · 完成 '+kidsBatch.done+' / '+kidsBatch.total+'，失败 '+kidsBatch.failed));
  add(pane,library,discovery);
  if(kids.roster.length){
    const selected=kids.roster.filter(c=>c.selected),roster=card('已整理 '+kids.roster.length+' 位主要角色 · 已勾选 '+selected.length+' 位',
      hint('清单 IP：'+(kids.rosterIp||kids.ipName)+(kids.rosterStyle?' · '+kids.rosterStyle:'')),row(button('全选',()=>{kids.roster.forEach(c=>c.selected=true);render();}),
      button('取消全选',()=>{kids.roster.forEach(c=>c.selected=false);render();}),
      button('+ 补充一位',()=>{if(kids.roster.length>=12)throw Error('最多 12 位角色');kids.roster.push({id:crypto.randomUUID(),name:'',role:'',appearance:'',selected:true});render();}),
      button('清空清单',()=>{kids.roster=[];kids.rosterStyle='';render();},'danger')));
    const grid=el('div','ip-roster-grid');
    for(const c of kids.roster)add(grid,card('',check('选中',c,'selected',render),field('角色名称',c,'name'),c.role?badge(c.role):null,
      field('外观描述',c,'appearance',{area:true}),row(action('仅生成这位',()=>startKidsBatch([c],kids.rosterIp||kids.ipName),'compact'),
        button('移除',()=>{kids.roster=kids.roster.filter(v=>v!==c);render();},'compact danger'))));
    add(pane,add(roster,grid));
  }else add(pane,button('+ 补充一位',()=>{kids.rosterIp=kids.ipName.trim();kids.rosterStyle='';kids.roster.push({id:crypto.randomUUID(),name:'',role:'',appearance:'',selected:true});render();}));
  const form=card('图像引擎与超清设置',
    segments({codex:'CodexTask',media:'本地图像模型'},kids.imageEngine,v=>{kids.imageEngine=v;render();}));
  if(kids.imageEngine==='codex')add(form,codexControls(kids),imageOptions(kids),hint('多角度 / 表情图鉴推荐 1536x1024；标准全身图推荐 1024x1024。'));
  else add(form,pillField('本地图像模型',profiles('text_to_image'),kids,'imageProfile'),
    add(el('div','grid'),field('宽度',kids,'imageWidth',{type:'number',number:true,step:32}),field('高度',kids,'imageHeight',{type:'number',number:true,step:32})));
  add(form,check('生成后自动超清',kids,'imageUpscale'),pillField('增强模型',ups,kids,'imageUpscaleMode'));
  const count=kids.roster.filter(c=>c.selected).length;
  if(kids.roster.length){const b=action('一键生成已选角色（'+count+' 位）',()=>startKidsBatch(kids.roster.filter(c=>c.selected),kids.rosterIp||kids.ipName),'primary submit');if(!count)b.disabled=true;add(form,b);}
  const manual=details('手动添加单个角色 +',field('角色名称',kids,'name'),promptField(kids,'appearance','描述角色外观、服饰、色彩与个性'),
    hint('使用上方生图形态与引擎设置，保存到当前 IP 分组。'),action('生成并收录角色',()=>generateCharacter(null,null,{group:kids.ipName.trim()||kids.group}),'primary submit'));
  manual.classList.add('card','ip-manual');manual.open=kids.manualOpen;manual.addEventListener('toggle',()=>{kids.manualOpen=manual.open;});
  return add(pane,form,manual,saved);
}
const assetImageSettings={engine:'media',profile:'flux',model:'',manual:false,effort:'',size:'1024x1024',quality:'auto'};
const assetRuns=new Set();
const hasActiveAssetRuns=()=>assetRuns.size>0;
const remainingAssetSlots=()=>Math.max(0,8-script.cast.length-assetRuns.size);
const castCapacity=d=>d===script?remainingAssetSlots():Math.max(0,8-d.cast.length);
let variantRun=null;
function preferredWardrobeProfile(){
  const available=profiles('image_to_image');
  return ['qwen','flux',...Object.keys(available)].find(p=>Object.hasOwn(available,p))||'';
}
function wardrobeBaseOptions(cast){
  return Object.fromEntries([['','文生图（不绑定角色）'],...cast.filter(c=>c.image).map(c=>[c.id,c.name+' · '+pictureTag(cast.indexOf(c)+1)])]);
}
function wardrobeAssetBase(asset,cast){
  const options=wardrobeBaseOptions(cast);
  if(asset.baseCharacterId!==undefined&&Object.hasOwn(options,asset.baseCharacterId))return asset.baseCharacterId;
  return cast.find(c=>c.image&&!c.baseCharacterId)?.id||cast.find(c=>c.image)?.id||'';
}
function wardrobeVariantDialog(d,base){
  ask('派生造型',{name:base.name+' · 新造型',description:'',engine:'media',profile:preferredWardrobeProfile(),model:state.codexCatalog?.models?.[0]?.id||assetImageSettings.model||'',shots:''},[
    ['造型名称','name',{}],['服装 / 状态描述','description',{area:true}],['生图引擎','engine',{options:{media:'本地图像编辑',codex:'CodexTask'}}],
    ['本地编辑模型','profile',{options:profiles('image_to_image')}],['Codex 模型 ID（仅 Codex）','model',{}],
    ['应用镜头（可选，如 3,4）','shots',{placeholder:'3,4'}]
  ],data=>generateWardrobeVariant(d,base,data));
}
async function generateReferenceImage(settings,prompt,base,name,taskLabel){
  // Snapshot the input before waiting for the submission mutex.
  const reference=base?.image,extra={engineTag:'workflow',taskLabel},task=base?'image_to_image':'text_to_image';
  const job=await submitTask(()=>settings.engine==='codex'?
    submitCodex({...settings,mode:'image',prompt,images:base?[reference]:[]},extra):
    submitMedia(task,{...settings,prompt,width:1024,height:1024,seed:'',slots:base?{image:reference}:{},upscale:false},extra),false,true);
  if(!job?.localId)throw Error('参考图任务未返回 ID，请在任务页核对提交结果');
  toast('正在生成参考图，完成后自动加入槽位…',true);
  const done=await new Promise(resolve=>waitJob(job.localId,resolve)),artifact=done.artifacts?.find(a=>a.kind==='image');
  if(done.status!=='completed'||!artifact)throw Error(done.errorMessage||'参考图未生成，请在任务页查看结果');
  return fileAsset(await imagePrepared(await assetBlob(artifact)),name);
}
async function generateWardrobeVariant(d,base,data){
  if(variantRun||hasActiveAssetRuns()||scriptRuns.has(d))throw Error('请等待当前参考图或剧本任务结束');
  if(!d.cast.includes(base)||!base.image||d.cast.length>=8)throw Error('参考角色已变化或槽位已满');
  const name=data.name.trim(),description=data.description.trim();
  if(!name||!description)throw Error('请输入造型名称与服装 / 状态描述');
  const shotNumbers=String(data.shots??'').trim(),numbers=shotNumbers?shotNumbers.split(/[,，、\s]+/).map(Number):[];
  if(numbers.some(n=>!Number.isInteger(n)||n<1||n>d.shots.length))throw Error('应用镜头编号无效');
  const shots=d.shots,targets=[...new Set(numbers)].map(n=>shots[n-1]),originalImage=base.image,cast=d.cast;
  variantRun=base;
  try{
    const image=await generateReferenceImage({...assetImageSettings,...data,manual:true},buildWardrobeVariantPrompt(base.name,description),base,name,'派生造型');
    if(d.cast!==cast||!cast.includes(base)||base.image!==originalImage||d.shots!==shots||targets.some(s=>!shots.includes(s))||cast.length>=8)
      throw Error('草稿已变化或槽位已满，生成图保留在任务历史中');
    const variant={id:uid(),name,description,image,baseCharacterId:wardrobeRoot(base)};
    cast.push(variant);
    for(const shot of targets)Object.assign(shot,replaceWardrobeVariant(cast,shot,variant.id));
    toast('已加入 '+pictureTag(cast.length));
    return variant;
  }finally{variantRun=null;render();}
}
const assetTypeLabel=type=>({scene:'场景',prop:'道具',wardrobe:'造型'}[type]||type||'参考图');
function assetShotIndices(asset,shots){
  if(asset.shots?.length)return [...new Set(asset.shots.map(n=>n-1).filter(i=>Number.isInteger(i)&&i>=0&&i<shots.length))];
  const named=shots.map((s,i)=>mentionsName(s.prompt,asset.name)?i:-1).filter(i=>i>=0);
  return named.length?named:shots.map((_,i)=>i);
}
function buildScriptAssetImagePrompt(type,prompt){
  let cleaned=String(prompt??'').replace(/<Picture\s+\d+>/gi,'').replace(/\s+/g,' ').trim();
  if(type==='scene'||type==='prop'){
    cleaned=cleaned.replace(/适合人物[^，、。；;,.!！?？]*|背景虚化[^，、。；;,.!！?？]*|人物居中[^，、。；;,.!！?？]*|作为[^，、。；;,.!！?？]*落座支撑点|供[^，、。；;,.!！?？]*使用/g,'');
  }
  cleaned=cleaned.replace(/\s+/g,' ').replace(/([，、。；;,.!！?？])(?:\s*[，、。；;,.!！?？])+/g,'$1')
    .replace(/\s*([，、。；！？])\s*/g,'$1')
    .replace(/^[\s，、。；;,.!！?？]+|[\s，、。；;,.!！?？]+$/g,'');
  const description=cleaned?'：'+cleaned+'。':'。';
  if(type==='scene')return '空镜场景摄影，画面中完全无人、无人物、无动物（empty scene, no people, no person, no characters）'+description+'清晰环境实景，无人物入画，无文字水印。';
  if(type==='prop')return '纯静物道具独立展示，完全无人、无手、无人物（isolated object only, no people, no hands）'+description+'干净中性背景，无文字水印。';
  if(type==='wardrobe')return '纯服装/造型参考展示，无文字水印'+description;
  return (cleaned?cleaned+'，':'')+'无文字水印。';
}
async function generateScriptAsset(asset){
  if(assetRuns.has(asset)||variantRun||scriptRuns.has(script))throw Error('请等待当前剧本或参考图任务结束');
  if(!script.assets.includes(asset))throw Error('参考资产已变化，请重新选择');
  if(!remainingAssetSlots())throw Error('最多八个参考槽位（含正在生成的参考图），请先移除不需要的参考图');
  if(script.cast.some(c=>c.id===asset.castId))throw Error('此参考图已加入槽位');
  const shots=script.shots,indices=assetShotIndices(asset,shots),targets=indices.map(i=>shots[i]);
  if(!targets.length)throw Error('没有适用镜头，请先核对分镜');
  const base=asset.type==='wardrobe'?script.cast.find(c=>c.id===wardrobeAssetBase(asset,script.cast)&&c.image):null;
  const baseImage=base?.image,cast=script.cast,settings={...assetImageSettings};
  if(base)settings.profile=Object.hasOwn(profiles('image_to_image'),asset.editProfile)?asset.editProfile:preferredWardrobeProfile();
  const prompt=base?buildWardrobeVariantPrompt(base.name,asset.prompt):buildScriptAssetImagePrompt(asset.type,asset.prompt);
  // Reserve synchronously before the first await, including while queued for submission.
  assetRuns.add(asset);
  try{
    refreshScriptWorkflow(script);
    const image=await generateReferenceImage(settings,prompt,base,asset.name,'参考资产生图');
    if(!script.assets.includes(asset)||script.cast!==cast||base&&(!cast.includes(base)||base.image!==baseImage)||script.shots!==shots||targets.some(s=>!shots.includes(s)))throw Error('剧本已变化，生成图保留在任务历史中');
    if(script.cast.length>=8)throw Error('参考槽位已满，生成图保留在任务历史中');
    const id=uid(),tag=pictureTag(script.cast.length+1);
    script.cast.push({id,name:asset.name,description:asset.prompt,image,...(base?{baseCharacterId:wardrobeRoot(base)}:{})});asset.castId=id;
    for(const shot of targets){
      if(base)Object.assign(shot,replaceWardrobeVariant(script.cast,shot,id));
      else {shot.characterIds.push(id);shot.prompt+='\n本镜'+assetTypeLabel(asset.type)+'参考：'+tag+'（'+asset.name+'）。';}
    }
    toast('已加入 '+tag+'，可一键导入导演模式');
  }finally{assetRuns.delete(asset);refreshScriptWorkflow(script);}
}
function eligibleScriptAssets(assets=script.assets){
  return [...new Set(assets)].filter(asset=>script.assets.includes(asset)&&!assetRuns.has(asset)&&
    !script.cast.some(c=>c.id===asset.castId)&&assetShotIndices(asset,script.shots).length).slice(0,remainingAssetSlots());
}
async function generateScriptAssetsParallel(assets=script.assets){
  if(variantRun||scriptRuns.has(script))throw Error('请等待当前剧本或造型任务结束');
  const eligible=eligibleScriptAssets(assets);
  if(!eligible.length)throw Error('暂无可生成的参考图或剩余槽位');
  const results=await Promise.allSettled(eligible.map(asset=>generateScriptAsset(asset)));
  const success=results.filter(r=>r.status==='fulfilled').length,failed=results.length-success;
  toast('并行生成完成：成功 '+success+' 张'+(failed?'，失败 '+failed+' 张':''));
  return results;
}
function scriptMetadata(d,generateAssets=false){
  const pane=el('div','stack'),bible=d.bible,assets=d.assets||[];
  if(bible){
    const names={setting:'场景布局',lighting_palette:'光影色调',wardrobe_arc:'服装演变',continuity_rules:'连续性约束'};
    const block=card('全局连续性圣经');
    const value=v=>typeof v==='string'?v:JSON.stringify(v,null,2);
    if(typeof bible==='string')block.append(el('p','resulttext',bible));
    else for(const [key,v] of Object.entries(bible))add(block,label(names[key]||key),el('p','resulttext',value(v)));
    pane.append(block);
  }
  if(d.notes)pane.append(card('剧本备注',el('p','resulttext',d.notes)));
  if(assets.length){
    const block=card('建议补充的视觉参考图',hint('参考角色与场景、道具、造型共用最多 8 个槽位。'));
    if(generateAssets){
      const profilesAvailable=profiles('text_to_image');
      if(!Object.hasOwn(profilesAvailable,assetImageSettings.profile))assetImageSettings.profile=Object.keys(profilesAvailable)[0]||'';
      add(block,segments({media:'本地图像模型',codex:'CodexTask 生图'},assetImageSettings.engine,v=>{assetImageSettings.engine=v;render();}),
        assetImageSettings.engine==='codex'?add(el('div'),codexControls(assetImageSettings),imageOptions(assetImageSettings)):
          field('文生图模型',assetImageSettings,'profile',{options:profilesAvailable}),
        hint('生成后自动加入参考槽位，并绑定到建议镜头；未指定镜头时，优先按名称匹配，否则应用于全片。可在分镜中调整。'));
      const eligible=eligibleScriptAssets(assets),batch=button('一键并行生成全部（'+eligible.length+' 张）',()=>generateScriptAssetsParallel(eligible),'primary');
      batch.disabled=!eligible.length||!!variantRun||scriptRuns.has(script);
      add(block,batch,hasActiveAssetRuns()?hint('正在并行生成 '+assetRuns.size+' 张参考图…（完成后自动加入槽位并绑定分镜）'):null);
    }
    assets.forEach(asset=>{
      const index=d.cast.findIndex(c=>c.id===asset.castId),indices=assetShotIndices(asset,d.shots);
      const tile=card('',row(el('h3','',asset.name),badge(assetTypeLabel(asset.type)),index>=0?badge('已加入 '+pictureTag(index+1),'ready'):null),
        el('p','resulttext',asset.prompt),hint('适用镜头：'+(indices.length?indices.map(i=>i+1).join('、'):'无')));
      const generate=generateAssets?button(assetRuns.has(asset)?'正在生成…':'生成并加入参考槽位',()=>generateScriptAsset(asset),'compact primary'):null;
      if(generate)generate.disabled=assetRuns.has(asset)||!!variantRun||scriptRuns.has(script)||!remainingAssetSlots()||index>=0||!indices.length;
      if(generateAssets&&asset.type==='wardrobe'&&d.cast.some(c=>c.image)){
        asset.baseCharacterId=wardrobeAssetBase(asset,d.cast);
        if(!Object.hasOwn(profiles('image_to_image'),asset.editProfile))asset.editProfile=preferredWardrobeProfile();
        add(tile,field('同脸参考角色',asset,'baseCharacterId',{options:wardrobeBaseOptions(d.cast),onChange:render}),
          asset.baseCharacterId&&assetImageSettings.engine==='media'?field('造型编辑模型',asset,'editProfile',{options:profiles('image_to_image')}):null);
      }
      const wardrobeBase=asset.type==='wardrobe'?d.cast.find(c=>c.id===wardrobeAssetBase(asset,d.cast)&&c.image):null;
      const imagePrompt=wardrobeBase?buildWardrobeVariantPrompt(wardrobeBase.name,asset.prompt):buildScriptAssetImagePrompt(asset.type,asset.prompt);
      add(tile,row(button('复制提示词',()=>copyText(imagePrompt),'compact'),button('☆ 收藏提示词',()=>bookmarkText(imagePrompt,{title:asset.name,source:{module:d===kids?'kids':'script',role:'output',taskLabel:'视觉参考图提示词'}}),'compact'),generate));block.append(tile);
    });
    pane.append(block);
  }
  return pane;
}
function scriptAction(d,label,action,cls){
  const b=button(label,action,cls);b.disabled=scriptRuns.has(d)||(d===script&&(hasActiveAssetRuns()||!!variantRun));return b;
}
function scriptGenerationActions(d,label,cls){
  const primary=scriptAction(d,label,()=>generateScriptWorkflow(d),cls),node=row(primary);
  const refresh=()=>{
    const outline=matchingScriptOutline(d);
    const resume=outline?scriptAction(d,'基于已有规划继续阶段 2',()=>{
      const current=matchingScriptOutline(d);
      if(!current)throw Error('创作草稿已修改，请重新规划');
      return generateScriptWorkflow(d,{outline:current});
    },'compact'):null;
    if(resume)resume.disabled ||= (hasActiveAssetRuns()||!!variantRun);
    primary.className=resume?'primary':cls;
    node.replaceChildren(...[primary,resume].filter(Boolean));
  };
  refresh();return {node,refresh};
}
function kidsStory(){
  const generation=scriptGenerationActions(kids,'扩展剧情','primary');
  const premise=promptField(kids,'premise','想讲一个什么故事？',generation.refresh,kids.cast);
  const pane=el('div'),form=card('故事成片',castPicker(kids,{library:true,onNameChange:()=>{premise.refreshCastNames();generation.refresh();}}),divider(),premise,
    durationControls(kids,generation.refresh),shotCountControls(kids,generation.refresh),check('自动扩展剧情',kids,'expand',render));
  if(kids.expand)add(form,divider(),textEngine(kids.text,'kids'),twoStageControls(kids),
    generation.node,scriptRunControls(kids));
  else add(form,scriptAction(kids,'整理为分镜',()=>{if(!kids.premise.trim())throw Error('请输入故事创意');Object.assign(kids,{bible:null,assets:[],notes:'',shots:planFrames(kids.seconds,Number(kids.count)).map((frames,i)=>({prompt:kids.premise+'，镜头 '+(i+1),frames,characterIds:kids.cast.map(c=>c.id)}))});render();}));
  add(pane,form);
  if(kids.shots.length){
    const warning=duplicateShotWarning(()=>kids.shots);
    add(pane,card('扩展分镜 · 可编辑',warning.node,scriptMetadata(kids),shotEditor(kids,warning.refresh),button('一键导入导演模式',()=>toDirector(kids.cast,kids.shots,kids))));
  }
  add(pane,card('成片设置',videoModelControls(kids),dimensions(kids),field('随机种子（可选）',kids,'seed',{type:'number'}),upscaleControls(kids),scriptAction(kids,'生成故事视频',async()=>{
    if(!kids.shots.length){
      if(kids.expand){if(!await generateScriptWorkflow(kids))return;}
      else{
        if(!kids.premise.trim())throw Error('请输入故事创意');
        Object.assign(kids,{bible:null,assets:[],notes:'',shots:planFrames(kids.seconds,Number(kids.count)).map(frames=>({prompt:kids.premise,frames,characterIds:kids.cast.map(c=>c.id)}))});
      }
    }
    await submitTask(()=>submitDirector(kids,'小朋友模式'));
  },'primary submit')));
  return pane;
}
function kidsView(){return add(el('div'),hero('KIDS / 小朋友模式','让角色走进故事','建立专属 IP 角色素材库，创作温暖、有趣的儿童故事。'),
  segments({library:'IP 角色工坊',story:'故事成片'},kids.tab,v=>{kids.tab=v;render();}),kids.tab==='library'?libraryView():kidsStory());}
function scriptView(){
  const generation=scriptGenerationActions(script,'生成剧本','primary submit');
  const premise=promptField(script,'premise','故事创意、场景、情节',generation.refresh,script.cast);
  const pane=add(el('div'),hero('SCRIPT / 剧本生成','从创意到可拍摄的剧本','文字引擎生成结构化分镜，再交给导演或小朋友模式。'),
    segments({director:'通用导演剧本',kids:'小朋友扩展剧情'},script.target,v=>{script.target=v;render();}),
    card('参考角色',castPicker(script,{library:script.target==='kids',onNameChange:()=>{premise.refreshCastNames();generation.refresh();}})),card('剧本创意',premise,field('风格（可选）',script,'style',{area:true,onInput:generation.refresh}),
    durationControls(script,generation.refresh),shotCountControls(script,generation.refresh),twoStageControls(script)),
    card('文字生成引擎',textEngine(script.text,script.target),generation.node,scriptRunControls(script)));
  if(script.shots.length){
    const warning=duplicateShotWarning(()=>script.shots);
    add(pane,card(script.title,hint(script.structured?'已解析结构化分镜':'已按文本整理，请核对分镜'),warning.node,scriptMetadata(script,true),shotEditor(script,warning.refresh),
    details('展开 / 收起原始文本',el('pre','resulttext raw-result',script.raw)),details('渲染预览',formattedText(script.raw)),row(button('复制到剪贴板',()=>copyText(script.raw)),button('☆ 收藏剧本',()=>bookmarkText(script.raw,{title:script.title,source:{module:'script',role:'output',taskLabel:'剧本生成'}}),'compact'),button('一键导入导演模式',()=>toDirector(script.cast,script.shots,null,script)),
      button('一键导入小朋友模式',()=>{Object.assign(kids,{cast:cloneCast(script.cast),shots:cloneShots(script.shots),premise:script.premise,seconds:script.seconds,count:script.shots.length,tab:'story',bible:script.bible,assets:script.assets.map(a=>({...a})),notes:script.notes});workflowTab='kids';render();}))));
  }
  return pane;
}
function workflowsView(){return add(el('div'),segments({director:'导演模式',kids:'小朋友模式',script:'剧本生成'},workflowTab,v=>{workflowTab=v;render();}),
  workflowTab==='director'?directorView():workflowTab==='kids'?kidsView():scriptView());}
async function copyText(value){
  const text=safe(value);
  if(navigator.clipboard?.writeText)await navigator.clipboard.writeText(text);
  else{const input=el('textarea');input.value=text;document.body.append(input);input.select();document.execCommand('copy');input.remove();}
  toast('已复制到剪贴板');
}
const waiting=new Map(),pollErrors=new Map(),workflowResults=new Map(),pollDue=new Map(),pollingJobs=new Set();
function rememberJob(job){
  if(job?.localId){state.jobs=[job,...state.jobs.filter(j=>j.localId!==job.localId)];}
}
function pollInterval(status){return transferring(status)?350:2000;}
function waitJob(id,callback){
  const j=state.jobs.find(j=>j.localId===id);
  if(j&&terminal.has(j.status)){Promise.resolve(callback(j)).catch(e=>toast(e.message));return;}
  waiting.set(id,callback);
}
function processWorkflow(j){
  if(workflowResults.has(j.localId))return workflowResults.get(j.localId);
  const w=j.workflow;if(!w||w.type!=='character')return Promise.resolve(false);
  const result=collectCharacter(j,w);
  workflowResults.set(j.localId,result);
  return result;
}
async function collectCharacter(j,w){
  const finish=async()=>{const updated=await api('jobs/'+j.localId+'/workflow-done',{});rememberJob(updated);};
  try{
    let a=j.artifacts?.find(a=>a.kind==='image');
    if(j.status!=='completed'||!a){
      if(w.originalArtifact){a={filename:w.originalArtifact};toast('超清未完成，已保留原始生成图');}
      else{await finish();return false;}
    }
    if(w.upscaleAfter&&!state.config.hasMediaToken)toast('未配置媒体工坊，已保留原始生成图');
    if(w.upscaleAfter&&state.config.hasMediaToken){
      try{
        const child=await api('jobs/'+j.localId+'/upscale-chain',{mode:w.mode,engineTag:'workflow',taskLabel:'IP 角色生成 · 超清',
          workflow:{...w,upscaleAfter:false,originalArtifact:a.filename},workflowDraft:j.workflowDraft||j.retry?.workflowDraft});
        rememberJob(child);
        try{await finish();}catch(e){toast('超清已提交，原任务标记失败：'+e.message);}
        return child;
      }catch{toast('超清未提交，已保留原始生成图');}
    }
    const body={group:w.group,name:w.name,prompt:w.prompt,sourceEngine:w.sourceEngine,fromArtifact:a.filename};
    if(w.itemId)await api('characters/items/'+w.itemId,body,'PUT');else await api('characters/items',body);
    await finish();await reload(false);refreshKids();
    toast('角色已自动收录素材库');return true;
  }catch(e){toast('角色收录未完成：'+e.message);return false;}
}
let viewedJob=null;
async function pollAll(){
  const tasks=state.jobs.filter(j=>!terminal.has(j.status)&&!pollingJobs.has(j.localId)&&
    (pollDue.get(j.localId)||0)<=Date.now()&&(pollErrors.get(j.localId)||0)<=Date.now());
  await Promise.all(tasks.map(async j=>{
    pollingJobs.add(j.localId);
    try{
      const updated=await api('jobs/'+j.localId+'/poll',{}),i=state.jobs.findIndex(x=>x.localId===j.localId);
      if(i<0)return;
      if(JSON.stringify(state.jobs[i])===JSON.stringify(updated))return;
      const previous=state.jobs[i];
      if(terminal.has(previous.status))return;
      state.jobs[i]=updated;
      pollErrors.delete(j.localId);
      // Metrics alone should mutate the existing cards and modal, not replace
      // their DOM (which would interrupt scrolling and selection).
      const withoutMetrics=({progress,transferBytes,transferTotal,...rest})=>rest;
      const metricsOnly=JSON.stringify(withoutMetrics(previous))===JSON.stringify(withoutMetrics(updated));
      if(metricsOnly)tickProgress();
      else{
        if(page==='history'){
          const x=window.scrollX||0,y=window.scrollY||0;
          render();window.scrollTo?.(x,y);
        }
        if(viewedJob===updated.localId&&$('dialog').open){
          const dialog=$('dialog'),scroll=dialog.children[0]?.scrollTop||0;
          showJob(updated,true);
          if(dialog.children[0])dialog.children[0].scrollTop=scroll;
        }
      }
    }catch(e){
      pollErrors.set(j.localId,Date.now()+15000);
      if(j.pollError!==e.message){j.pollError=e.message;if(page==='history')render();if(viewedJob===j.localId&&$('dialog').open)showJob(j,true);}
    }finally{
      pollingJobs.delete(j.localId);
      pollDue.set(j.localId,Date.now()+pollInterval(state.jobs.find(x=>x.localId===j.localId)?.status));
    }
  }));
  for(const j of [...state.jobs]){
    if(!terminal.has(j.status))continue;
    if(waiting.has(j.localId)){const callback=waiting.get(j.localId);waiting.delete(j.localId);Promise.resolve(callback(j)).catch(e=>toast(e.message));}
    if(j.workflow)await processWorkflow(j);
  }
}
function jobEngine(j){return engines[j.engineTag]||engines[j.credential]||'媒体工坊';}
const manualCodex=model=>!!model&&!state.codexCatalog?.models?.some(m=>m.id===model);
function legacyScriptDraft(prompt){
  const section=name=>prompt.match(new RegExp('(?:^|\\n)'+name+'[：:][ \\t]*([\\s\\S]*?)(?=\\n(?:风格[：:]|参考角色|仅输出|目标\\s*\\d+\\s*秒)|$)'))?.[1]?.trim()??null;
  const roster=prompt.match(/参考角色[^\n]*[：:]\s*([\s\S]*?)(?=\n仅输出|\n目标|$)/)?.[1]??prompt;
  const names=[...roster.matchAll(/^\s*<Picture\s+(\d+)>\s+([^\r\n]+)$/gmi)].map(m=>({name:m[2].trim().split('；外观：')[0],id:'legacy-cast-'+m[1]}));
  return {target:/扩写适合儿童观看/.test(prompt)?'kids':'director',premise:section('故事创意')??prompt,
    style:section('风格')??'',seconds:Number(prompt.match(/目标\s*(\d+)\s*秒/)?.[1]||10),
    count:Number(prompt.match(/使用\s*(\d+)\s*个镜头/)?.[1]||0),cast:names};
}
function restoreWorkflowText(j,wd,spec,r){
  const t={...textDefaults(),engine:j.kind==='llm'||j.credential==='llm'?'llm':'codex',model:r.model||spec.profile||j.model||'',effort:r.effort||j.effort||'',maxTokens:spec.max_tokens??2048,thinking:!!spec.enable_thinking,system:r.instructions??spec.system_prompt??'',...wd.text};
  t.manual=t.engine==='codex'&&manualCodex(t.model);restoredModels.add(t);return t;
}
async function restoreCast(j,entries,r,legacy=false){
  const refs=j.references||[],draftRefs=j.draftReferences||[];
  return Promise.all((entries||[]).map(async(c,i)=>{
    const item=libraryItems().find(v=>v.available!==false&&(v.id===c.libraryId||(legacy&&v.name.toLowerCase()===c.name.toLowerCase())));
    const ref=c.slot?(refs.find(a=>a.filename===r.fileSlots?.[c.slot]?.filename)||refs.find(a=>a.name===c.slot)):null;
    return {id:c.id||item?.id||'cast-'+i,name:c.name,libraryId:item?.id,description:c.description||item?.prompt||'',...(c.baseCharacterId?{baseCharacterId:c.baseCharacterId}:{}),
      image:item?libraryCast(item).image:await detachAsset(ref)||(c.draftSlot?await detachAsset(draftRefs.find(a=>a.slot===c.draftSlot)):null)};
  }));
}
function restoreVideo(d,wd,spec,r,j){
  Object.assign(d,videoDefaults(),{width:wd.width??spec.width??832,height:wd.height??spec.height??480,
    seed:wd.seed??spec.seed??'',upscale:wd.upscale??!!(r.upscale?.enabled||j.upscale?.enabled),
    upscaleMode:wd.upscaleMode??r.upscale?.mode??j.upscale?.mode??'restore',
    videoModel:spec.capability==='director'?(spec.profile?.endsWith('_eros')?'h3_eros':'h3'):(wd.videoModel==='h3_eros'?'h3_eros':'h3'),
    loras:restoreLoras(spec.capability==='director'?spec.loras:wd.loras)});
}
async function restoreWorkflow(j,r,spec,prompt){
  const wd=j.workflowDraft||r.workflowDraft||{},label=j.taskLabel||'',legacy=legacyScriptDraft(prompt);
  const textJob=j.kind==='codex'||j.kind==='llm'||j.credential==='codex'||j.credential==='llm';
  if(label.includes('IP 角色发现')){
    const group=wd.ipName??wd.group??'';
    const roster=parseIpRoster(j.status==='completed'?j.result?.text:'');
    Object.assign(kids,{tab:'library',group,ipName:group,ipNotes:wd.ipNotes??'',ipCount:wd.ipCount??6,sheetStyle:wd.sheetStyle??'expressions',
      discoverText:restoreWorkflowText(j,{text:wd.discoverText??wd.text},spec,r),rosterIp:group,
      roster:roster.characters,rosterStyle:roster.style});
    for(const key of imageDraftKeys.filter(k=>!['group','name','appearance','sheetStyle'].includes(k)))if(wd[key]!==undefined)kids[key]=wd[key];
    workflowTab='kids';return true;
  }
  if(wd.kidsTab==='library'||j.workflow?.type==='character'||r.workflow?.type==='character'||/IP 角色/.test(label)){
    const w=j.workflow||r.workflow||{},m=prompt.match(/为「(.*?)」中的角色「(.*?)」.*?外观：([\s\S]*?)(?:。单角色|$)/);
    Object.assign(kids,{tab:'library',group:wd.group??w.group??m?.[1]??'',name:wd.name??w.name??m?.[2]??'',appearance:wd.appearance??w.prompt??m?.[3]??prompt,
      imageEngine:wd.imageEngine??w.sourceEngine??(textJob?'codex':'media'),model:wd.model??r.model??j.model??'',effort:wd.effort??r.effort??'',size:wd.size??r.size??'1024x1024',quality:wd.quality??r.quality??'auto',
      imageProfile:wd.imageProfile??spec.profile??'flux',imageWidth:wd.imageWidth??spec.width??1024,imageHeight:wd.imageHeight??spec.height??1024,
      imageUpscale:wd.imageUpscale??!!(w.upscaleAfter||r.upscale?.enabled||j.upscale?.enabled),imageUpscaleMode:wd.imageUpscaleMode??w.mode??r.upscale?.mode??'restore',
      sheetStyle:wd.sheetStyle??w.sheetStyle??'single',ipName:wd.group??w.group??m?.[1]??'',manualOpen:true});
    if(kids.rosterIp!==kids.ipName){kids.roster=[];kids.rosterIp='';kids.rosterStyle='';}
    kids.manual=kids.imageEngine==='codex'&&manualCodex(kids.model);workflowTab='kids';return true;
  }
  if(wd.tab==='script'||!wd.tab&&/剧本/.test(label)){
    const d={...legacy,...wd};
    Object.assign(script,{target:d.target,premise:d.premise,style:d.style,seconds:d.seconds,count:d.count,text:restoreWorkflowText(j,wd,spec,r),
      cast:await restoreCast(j,d.cast,r,!wd.cast),shots:[],raw:'',title:'',structured:false,bible:null,assets:[],notes:'',lastOutline:null});
    if(canContinueStage2(j))script.lastOutline={outline:parseScriptOutline(j.result.text),signature:scriptCoreSignature(script)};
    if(label!=='剧本规划'&&j.status==='completed'&&j.result?.text)Object.assign(script,parseScript(j.result.text,script.cast,script.seconds,wd.outline),{raw:j.result.text});
    workflowTab='script';return true;
  }
  if((textJob||canContinueStage2(j))&&(wd.tab==='kids'&&(wd.kidsTab==='story'||label==='剧本规划')||/扩展剧情|故事扩展/.test(label))){
    const d={...legacy,...wd};Object.assign(kids,{tab:'story',premise:d.premise,seconds:d.seconds,count:Number(d.count)||0,expand:true,text:restoreWorkflowText(j,wd,spec,r),cast:await restoreCast(j,d.cast,r,!wd.cast),shots:[],bible:null,assets:[],notes:'',lastOutline:null});
    if(canContinueStage2(j))kids.lastOutline={outline:parseScriptOutline(j.result.text),signature:scriptCoreSignature(kids)};
    restoreVideo(kids,wd,spec,r,j);
    if(label!=='剧本规划'&&j.status==='completed'&&j.result?.text)Object.assign(kids,parseScript(j.result.text,kids.cast,kids.seconds,wd.outline));
    workflowTab='kids';return true;
  }
  if(spec.capability==='director'||wd.tab==='director'||wd.tab==='kids'||/导演|小朋友/.test(label)){
    const tab=wd.tab==='kids'||/小朋友/.test(label)?'kids':'director';
    const d=tab==='kids'?kids:director;
    const entries=(spec.characters||wd.cast||(j.references||[]).filter(a=>/^ref\d+$/.test(a.name)).map(a=>({id:'legacy-'+a.name,name:'参考角色 '+(Number(a.name.slice(3))+1),slot:a.name}))).map((c,i)=>({...wd.cast?.find(a=>a.id===c.id),...c,slot:c.slot||'ref'+i}));
    d.cast=await restoreCast(j,entries,r);workflowTab=tab;
    const ids=new Set(d.cast.map(c=>c.id));
    d.shots=(spec.shots||[{prompt,frames:124}]).map(s=>{
      const characterIds=(s.images||s.characterIds||[]).filter(id=>ids.has(id)),active=activeCast(d.cast,characterIds);
      return {prompt:wd.pictureBinding==='shot'&&active.length?remapPictures(s.prompt,active,d.cast):s.prompt,frames:s.frames,characterIds,
        ...(s.transition==='continue'||s.transition==='cut'?{transition:s.transition}:{})};
    });
    restoreVideo(d,wd,spec,r,j);
    Object.assign(d,directorMetadata(wd));
    if(d===kids)Object.assign(d,{tab:'story',assets:[],lastOutline:null,premise:wd.premise??prompt,seconds:wd.seconds??Math.max(1,Math.round(totalFrames(d.shots)/24)),count:Number(wd.count)||0,expand:wd.expand??true,text:{...textDefaults(),...wd.text,manual:wd.text?.engine==='codex'&&manualCodex(wd.text?.model)}});
    if(d===kids)restoredModels.add(d.text);
    return true;
  }
  return false;
}
let restoringJob=false;
async function continueJob(j,legacy=false){
  if(restoringJob)throw Error('正在恢复素材，请稍候');
  restoringJob=true;
  try{await restoreJobDraft(j,legacy);}finally{restoringJob=false;}
}
async function restoreJobDraft(j,legacy){
  const r=j.retry||{},spec=r.job||{},prompt=r.prompt??spec.prompt??j.prompt??j.promptPreview??'';
  const references=j.references||[],saved=references.filter(a=>a.available!==false);
  let restored=0,missing=false;
  closeDialog();
  if((j.workflowDraft||r.workflowDraft||j.workflow||r.workflow||j.engineTag==='workflow'||spec.capability==='director')&&await restoreWorkflow(j,r,spec,prompt)){
    navigate('workflows');return;
  }
  if(j.kind==='local_asr'){
    const audio=await detachAsset(saved.find(a=>a.name==='audio'&&a.mime?.startsWith('audio/')));
    delete drafts.asr;const d=draft('asr');d.profile=LOCAL_ASR;d.autoPolish=j.autoPolish??!!j.result?.polishEngine;
    if(audio)d.slots.audio=audio;
    engine='media';mediaTask='asr';restoredModels.add(d);navigate('create');
    if(!audio)toast('该历史记录未保存原始音频，请重新选择素材');
    return;
  }
  if(j.kind==='extract'){extractDialog(null,r.text||prompt);}
  else if(j.kind==='codex'||j.credential==='codex'){
    Object.assign(codex,{prompt,model:r.model||j.model||'',mode:r.mode||j.mode||({'生图':'image','识图':'vision','生文':'text','IP 角色生成':'image'}[j.taskLabel])||(references.length?'vision':'text'),
      manual:manualCodex(r.model||j.model),effort:r.effort||j.effort||'',instructions:r.instructions||'',size:r.size||'1024x1024',quality:r.quality||'auto',images:(await Promise.all(saved.filter(a=>a.mime?.startsWith('image/')).map(detachAsset))).filter(Boolean)});
    restored=codex.images.length;missing=restored<references.length||codex.mode==='vision'&&!restored;
    engine='codex';navigate('create');
  }else if(j.kind==='llm'||j.credential==='llm'){
    Object.assign(llm,{prompt,model:spec.profile||j.model||'',system:spec.system_prompt||'',maxTokens:spec.max_tokens??1024,thinking:!!spec.enable_thinking});
    restoredModels.add(llm);engine='llm';navigate('create');
  }else{
    const task=spec.task==='audio.clone'?'tts':j.kind==='studio'||j.credential==='studio'||spec.task==='video.studio'?'video.studio':spec.capability||Object.keys(taskNames).find(k=>taskNames[k]===j.taskLabel)||'text_to_image';
    const studioMode=task==='video.studio'&&references.length===1&&references[0].name==='video'?'upscale':'swap';
    const restoredDraft={...spec,loras:restoreLoras(spec.loras),prompt,profile:spec.profile||j.model||'',mode:spec.mode||studioMode,slots:{},consent:false,upscale:!!(spec.upscale||r.upscale?.enabled||j.upscale?.enabled),upscaleMode:r.upscale?.mode||j.upscale?.mode||'restore',activeFrames:spec.active_frames??''};
    if(spec.task==='audio.clone'){restoredDraft.ttsMode='clone';restoredDraft.prompt_text=spec.prompt_text||'';}
    const allowed=allowedSlots(task,restoredDraft);
    for(const slot of allowed){const ref=r.fileSlots?.[slot]?saved.find(a=>a.filename===r.fileSlots[slot].filename):saved.find(a=>a.name===slot);const asset=await detachAsset(ref);if(asset)restoredDraft.slots[slot]=asset;}
    delete drafts[task];const d=Object.assign(draft(task),restoredDraft);
    restored=Object.keys(d.slots).length;
    missing=requiredSlots(task,d).some(slot=>!d.slots[slot]);
    restoredModels.add(d);engine='media';mediaTask=task;navigate('create');
  }
  if(restored&&!missing)toast('已自动回填原素材与参数，确认后即可重新提交');
  else if(legacy||missing)toast(restored?'已回填仍可用的原素材，请补充缺失的必需素材':'该历史记录未保存原素材，已为你定位到对应创作页');
}
function canContinueStage2(j){
  return j.status==='completed'&&j.engineTag==='workflow'&&j.taskLabel==='剧本规划'&&typeof j.result?.text==='string'&&j.result.text.trim().length>0;
}
async function continueStage2FromJob(j){
  if(!canContinueStage2(j))return;
  const target=(j.workflowDraft||j.retry?.workflowDraft)?.tab==='kids'?kids:script;
  const guard=()=>{if(scriptRuns.has(target)||hasActiveAssetRuns()||variantRun)throw Error('请等待当前剧本或参考图任务结束');};
  guard();closeDialog();await continueJob(j);guard();
  return generateScriptWorkflow(target,{outline:parseScriptOutline(j.result.text)});
}
function editRetry(j,legacy=false){return continueJob(j,legacy);}
async function retryJob(j,b){
  if(!j.canRetry){await editRetry(j,true);return;}
  if(submitRunning)return;
  const studio=j.credential==='studio'||j.kind==='studio';
  if(studio&&!confirm(j.retry?.job?.task==='audio.clone'?'确认重新提交，并已获得该参考音色的使用授权？':'确认重新提交此高级视频工坊任务，并已获得所有人物及素材的使用授权？'))return;
  submitRunning=true;b.disabled=true;toast("正在准备素材…",true);
  try{
    const next=await api('jobs/'+j.localId+'/retry',studio?{consentConfirmed:true}:{});
    rememberJob(next);toast('已重新提交任务');filter='all';navigate('history');showJob(next);void pollAll();
  }catch(e){
    if(e.message.includes('输入素材已不可用')){
      await reload(false);
      await editRetry({...state.jobs.find(job=>job.localId===j.localId)||j,canRetry:false},true);
    }else throw e;
  }
  finally{releaseSubmission();b.disabled=false;}
}
function retryButton(j){return retryable(j)?button(j.canRedownload?'重新生成':j.canRetry?'重试':'重新编辑重试',b=>retryJob(j,b),j.canRedownload?'compact':'primary compact'):null;}
const redownloading=new Set();
function redownloadButton(j){
  return j.canRedownload?button('重新下载',async b=>{
    if(redownloading.has(j.localId))return;
    redownloading.add(j.localId);b.disabled=true;
    try{
      const updated=await api('jobs/'+j.localId+'/redownload',{});
      rememberJob(updated);pollDue.delete(j.localId);pollErrors.delete(j.localId);
      toast('正在重新下载结果，无需重新生成');
    }catch(e){
      // A legacy task may have expired during the server-side status lookup.
      await reload(false).catch(()=>{});
      throw e;
    }finally{
      redownloading.delete(j.localId);b.disabled=false;
      if(page==='history')render();
      const updated=state.jobs.find(x=>x.localId===j.localId);
      if(updated&&viewedJob===j.localId&&$('dialog').open)showJob(updated,true);
      void pollAll();
    }
  },'primary compact'):null;
}
function jobActions(j){
  const a=row(redownloadButton(j),button('查看结果',()=>showJob(state.jobs.find(x=>x.localId===j.localId)||j),'compact'),button('续写',()=>continueJob(j),'compact'),retryButton(j));
  if(canContinueStage2(j))a.append(button('继续生成阶段 2 分镜',()=>continueStage2FromJob(j),'primary compact'));
  if(!terminal.has(j.status))a.append(button('取消',async()=>{if(confirm('取消此任务？')){await api('jobs/'+j.localId+'/cancel',{});await reload();}},'compact danger'));
  a.append(button('删除',async()=>{if(kidsBatch.active||kids.discovering||scriptRuns.size||hasActiveAssetRuns()||variantRun)throw Error('请等待工作流结束后删除任务记录');if(confirm('删除本地任务及其素材？')){await api('jobs/'+j.localId,{},'DELETE');await reload();}},'compact danger'));
  return a;
}
function parallelBadge(j){
  if(j.status!=='completed')return null;
  for(const field of ['upscaleGpus','gpus'])for(const source of [j.result,j.mediaMeta]){
    const gpus=source?.[field];
    if(Array.isArray(gpus)&&gpus.length)return badge('并行 '+gpus.length+' 卡','ready');
  }
  return null;
}
function historyView(){
  const c=el('div'),jobs=state.jobs.filter(j=>filter==='all'||j.engineTag===filter);
  add(c,hero('HISTORY / 任务','作品与任务','查看真实请求、任务状态与本机保存的作品。'),
    choices({all:'全部',...engines},filter,k=>{filter=k;render();}),row(hint('本地任务 '+state.jobs.length+' 条'),button('刷新任务',async()=>{await reload(false);await pollAll();render();},'compact')));
  if(!jobs.length){const img=el('img');img.src='/icon.svg';img.alt='';return add(c,add(el('section','card empty'),img,el('h2','','还没有作品'),hint('提交创作后，任务和结果将在这里保存。'),button('开始创作',()=>navigate('create'),'primary')));}
  for(const j of jobs){
    const text=add(el('div','stack'),row(badge(jobEngine(j)),statusBadge(j),j.result?.upscaled||j.upscale?.enabled?badge('超清','ready'):null,parallelBadge(j)),
      jobProgress(j),el('h3','',j.taskLabel||'任务'),add(el('div','job-prompt'),formattedText(j.prompt||j.promptPreview||j.result?.text?.slice(0,120)||'')),hint((j.model?j.model+' · ':'')+new Date(j.created).toLocaleString()+' · '+(j.stage||'')),
      jobError(j)?hint(jobError(j),'warning'):null);
    const preview=j.artifacts?.find(a=>a.kind==='image');
    if(preview)text.append(mediaPreview(preview,'image'));
    c.append(add(el('section','card job '+statusClass(j)),text,jobActions(j)));
  }return c;
}
function nativeAPI(){return window.pywebview?.api;}
function nativeDownload(link){
  link.addEventListener('click',async e=>{
    const bridge=nativeAPI();
    // Locally selected, unsaved blob images retain normal WebView downloads.
    if(!bridge?.save_file)return;
    const url=new URL(link.href,window.location.href);
    if(url.origin!==window.location.origin||!/^\/media\/(artifacts|references|characters|voices|library)\//.test(url.pathname))return;
    e.preventDefault();
    try{
      const result=await bridge.save_file(link.href,link.download);
      if(!result.ok)throw Error(result.error||'无法保存文件');
      if(!result.cancelled)toast('文件已保存');
    }catch(e){toast(e.message||'无法保存文件');}
  });
  return link;
}
function download(a,label='下载'){
  const link=el('a','badge ready',label);link.href=assetURL(a);link.download=safe(a.filename||a.name||'prism-artifact');return nativeDownload(link);
}
// Only DOM text nodes and the trusted, locally bundled KaTeX renderer receive result text.
function escapedAt(source,i){
  let n=0;while(i>0&&source[--i]==='\\')n++;return n%2===1;
}
function mathAt(source,i){
  if(escapedAt(source,i))return null;
  const rest=source.slice(i);
  let open,close,displayMode=false,environment=false;
  if(rest.startsWith('\\[')){open='\\[';close='\\]';displayMode=true;}
  else if(rest.startsWith('\\(')){open='\\(';close='\\)';}
  else if(rest.startsWith('$$')){open=close='$$';displayMode=true;}
  else if(rest.startsWith('$')&&!/^\$\s/.test(rest)){open=close='$';}
  else{
    const env=rest.match(/^\\begin\{(aligned|alignedat|gathered|cases|matrix|pmatrix|bmatrix|vmatrix|Vmatrix|array)\}/);
    if(!env)return null;
    open=env[0];close='\\end{'+env[1]+'}';displayMode=environment=true;
  }
  let end=source.indexOf(close,i+open.length);
  while(end>=0&&escapedAt(source,end))end=source.indexOf(close,end+close.length);
  if(end<0)return null;
  if(open==='$'&&(source[end-1]==='$'||source[end+1]==='$'||/\s/.test(source[end-1])||/\d/.test(source[end+1]||'')||source.slice(i+1,end).includes('\n')))return null;
  const next=end+close.length,expr=environment?source.slice(i,next):source.slice(i+open.length,end);
  if(open==='$'){
    if(/^\d+(?:[,.]\d+)*\s/.test(expr)&&
       !/^\d+(?:[,.]\d+)*\s+(?:\\[A-Za-z]+|[+\-*/=<>^_!|,;:×÷·±≤≥≠≈∈∉⊂⊃∪∩→⇒⇔({[])/.test(expr))return null;
    // A price comparison can end in a dollar-delimited placeholder, not a formula.
    if(/\$\d+(?:[,.]\d+)*\s+(?:for|and|到)\s+$/i.test(source.slice(0,i)))return null;
  }
  return expr.trim()?{expr,displayMode,end:next,raw:source.slice(i,next)}:null;
}
function mathNode(math){
  const node=el('span',math.displayMode?'math-block':'math-inline');
  if(window.katex?.render){
    try{
      window.katex.render(safe(math.expr),node,{displayMode:math.displayMode,throwOnError:false,trust:false,strict:false});
      return node;
    }catch{/* Invalid or unsupported expressions remain visible as text. */}
  }
  node.replaceChildren(el('span','math-fallback',math.raw));return node;
}
function inlineText(parent,source,depth=0){
  let plain='',i=0;
  const flush=()=>{if(plain){parent.append(el('span','',plain));plain='';}};
  while(i<source.length){
    const tail=source.slice(i),ch=source[i];
    if(ch==='\\'&&/^\\[\\$\x60*]/.test(tail)){plain+=source[i+1];i+=2;continue;}
    if(ch==='\x60'){
      const mark=tail.match(/^\x60+/)[0];
      let end=source.indexOf(mark,i+mark.length);
      while(end>=0&&(source[end-1]==='\x60'||source[end+mark.length]==='\x60'))end=source.indexOf(mark,end+mark.length);
      if(end>=0){flush();parent.append(el('code','',source.slice(i+mark.length,end)));i=end+mark.length;continue;}
      plain+=mark;i+=mark.length;continue;
    }
    const math=(ch==='$'||ch==='\\')?mathAt(source,i):null;
    if(math){flush();parent.append(mathNode(math));i=math.end;continue;}
    if(ch==='*'&&depth<4){
      const mark=tail.startsWith('**')?'**':'*';
      const end=source.indexOf(mark,i+mark.length);
      if(end>i+mark.length&&!/\s/.test(source[i+mark.length])&&!/\s/.test(source[end-1])){
        flush();const node=el(mark==='**'?'strong':'em');
        inlineText(node,source.slice(i+mark.length,end),depth+1);parent.append(node);i=end+mark.length;continue;
      }
    }
    plain+=ch;i++;
  }
  flush();return parent;
}
function formattedText(text){
  const content=el('div','resulttext markdown-result'),lines=String(text).replace(/\r\n?/g,'\n').split('\n');
  const fence=line=>line.match(/^ {0,3}(\x60{3,}|~{3,})[^\n]*$/);
  const heading=line=>line.match(/^ {0,3}(#{1,6})\s+(.+)$/);
  const list=line=>line.match(/^\s*([-*]|\d+\.)\s+(.+)$/);
  const quote=line=>line.match(/^\s*> ?(.*)$/);
  const cells=line=>line.trim().replace(/^\||\|$/g,'').split('|').map(c=>c.trim());
  const tableLine=line=>/^\s*\|.*\|\s*$/.test(line);
  const tableRule=line=>cells(line).every(c=>/^:?-{3,}:?$/.test(c));
  const startsMath=line=>/^\s*(?:\\\[|\$\$|\\begin\{)/.test(line);
  const blockStart=line=>!line.trim()||fence(line)||heading(line)||list(line)||quote(line)||tableLine(line)||startsMath(line);
  for(let i=0;i<lines.length;){
    const line=lines[i];
    if(!line.trim()){i++;continue;}
    const f=fence(line);
    if(f){
      const mark=f[1],code=[];i++;
      const closes=new RegExp('^ {0,3}'+mark[0]+'{'+mark.length+',}\\s*$');
      while(i<lines.length&&!closes.test(lines[i]))code.push(lines[i++]);
      if(i<lines.length)i++;
      content.append(add(el('pre','code-block'),el('code','',code.join('\n'))));continue;
    }
    if(startsMath(line)){
      const rest=lines.slice(i).join('\n'),math=mathAt(rest,line.search(/\S/));
      if(math?.displayMode){
        content.append(mathNode(math));
        const consumed=rest.slice(0,math.end).split('\n').length;
        const remainder=rest.slice(math.end).split('\n',1)[0];
        if(remainder.trim())content.append(inlineText(el('p'),remainder));
        i+=consumed;continue;
      }
    }
    const h=heading(line);
    if(h){content.append(inlineText(el('h'+h[1].length),h[2]));i++;continue;}
    const l=list(line);
    if(l){
      const ordered=/^\d/.test(l[1]),items=el(ordered?'ol':'ul');
      if(ordered)items.setAttribute('start',String(parseInt(l[1],10)));
      for(;i<lines.length;i++){
        const item=list(lines[i]);if(!item||/^\d/.test(item[1])!==ordered)break;
        items.append(inlineText(el('li'),item[2]));
      }
      content.append(items);continue;
    }
    if(quote(line)){
      const quoted=[];while(i<lines.length&&quote(lines[i]))quoted.push(quote(lines[i++])[1]);
      content.append(inlineText(el('blockquote'),quoted.join('\n')));continue;
    }
    if(tableLine(line)&&i+1<lines.length&&tableLine(lines[i+1])){
      const table=el('table'),head=el('thead'),body=el('tbody');
      const tr=(line,tag)=>add(el('tr'),...cells(line).map(c=>inlineText(el(tag),c)));
      head.append(tr(lines[i++],'th'));if(tableRule(lines[i]))i++;
      while(i<lines.length&&tableLine(lines[i]))body.append(tr(lines[i++],'td'));
      content.append(add(el('div','table-scroll'),add(table,head,body)));continue;
    }
    const paragraph=[lines[i++]];
    while(i<lines.length&&!blockStart(lines[i]))paragraph.push(lines[i++]);
    content.append(inlineText(el('p'),paragraph.join('\n')));
  }
  return content;
}
async function relayAsset(a,task,slot){
  const d=draft(task);d.slots[slot]=await localAsset(a);d.consent=false;mediaTask=task;engine='media';closeDialog();navigate('create');
}
let jobRawView=false;
function showJob(j,updating=false){
  const content=el('div','stack'),r=j.result||{},artifacts=j.artifacts||[];
  const source=role=>({module:j.engineTag||j.kind||'',role,taskLabel:j.taskLabel||'',jobId:j.localId||''});
  add(content,row(badge(jobEngine(j)),statusBadge(j),r.upscaled?badge('已超清','ready'):null,parallelBadge(j)),
    jobProgress(j),el('h3','',j.taskLabel||'任务'),el('p','mono',j.jobId||j.localId),hint('模型：'+(r.effectiveModel||j.model||'服务默认')+(r.reasoningEffort?' · 思考等级 '+r.reasoningEffort:'')),hint(j.stage||''));
  add(content,row(redownloadButton(j),retryButton(j),button('继续续写',()=>continueJob(j)),
    canContinueStage2(j)?button('继续生成阶段 2 分镜',()=>continueStage2FromJob(j),'primary'):null));
  if(jobError(j))add(content,hint(jobError(j),'warning'));
  if(!terminal.has(j.status))add(content,row(button('立即刷新',async()=>{const updated=await api('jobs/'+j.localId+'/poll',{});await reload(false);showJob(updated,true);}),button('取消任务',async()=>{if(confirm('取消任务？')){const updated=await api('jobs/'+j.localId+'/cancel',{});await reload(false);showJob(updated,true);}},'danger')));
  if(!updating||viewedJob!==j.localId)jobRawView=false;
  const prompt=j.prompt||j.promptPreview,views=[];
  if(prompt){
    const view=el('div');views.push([view,prompt]);
    content.append(add(el('section','result-input-box'),row(label('输入 / PROMPT'),button('复制输入',()=>copyText(prompt),'compact'),button('☆ 收藏输入提示词',()=>bookmarkText(prompt,{source:source('input')}),'compact')),view));
  }
  if(r.text){
    const view=el('div');views.push([view,r.text]);content.append(view);
  }
  if(views.length){
    const draw=()=>{
      for(const [view,value] of views)view.replaceChildren(jobRawView?el('pre','resulttext raw-result rawtext',value):formattedText(value));
      toggle.textContent=jobRawView?'渲染视图':'查看原始文本';
    };
    const toggle=button('查看原始文本',()=>{jobRawView=!jobRawView;draw();});
    draw();
    add(content,row(r.text?button('复制文本',()=>copyText(r.text)):null,r.text?button('☆ 收藏输出文本',()=>bookmarkText(r.text,{source:source('output')}),'compact'):null,r.text&&j.engineTag==='workflow'&&/剧本/.test(j.taskLabel||'')&&j.taskLabel!=='剧本规划'?button('导入导演模式',async()=>{await continueJob(j);if(!script.shots.length)Object.assign(script,parseScript(r.text,script.cast,script.seconds),{raw:r.text});if(script.shots.length)toDirector(script.cast,script.shots,null,script);}):null,toggle));
  }
  if(r.questions)add(content,formattedText(Array.isArray(r.questions)?r.questions.map(q=>typeof q==='string'?q:JSON.stringify(q)).join('\n'):String(r.questions)));
  const images=artifacts.filter(a=>a.kind==='image');
  const artifactActions=a=>{
    const controls=actions(download(a));
    if(a.kind==='image'||a.kind==='video')controls.append(button('送去超清',()=>ask('超清增强',{mode:'restore'},[['增强模型','mode',{options:ups}]],async d=>{
      if(a!==artifacts.find(x=>x.kind==='image'||x.kind==='video')){await relayAsset(a,a.kind+'_upscale',a.kind);return;}
      await submitTask(()=>api('jobs/'+j.localId+'/upscale-chain',{mode:d.mode}));closeDialog();
    }),'compact'));
    if(a.kind==='image')controls.append(button('转图生视频',()=>relayAsset(a,'image_to_video','image'),'compact'),button('转图生图',()=>relayAsset(a,'image_to_image','image'),'compact'));
    if(a.kind==='video')controls.append(button('送去换脸',()=>relayAsset(a,'video.studio','video'),'compact'),button('视频续写',()=>relayAsset(a,'extend_video','video'),'compact'));
    if(a.kind==='audio')controls.append(button('送去语音识别',()=>relayAsset(a,'asr','audio'),'compact'));
    if(['image','video','audio'].includes(a.kind))controls.append(button('☆ 收藏到素材库',()=>openSaveToLibraryDialog({type:a.kind,title:(j.taskLabel||'作品')+' · '+(a.filename||libraryTypes[a.kind]),asset:a,fromArtifact:a.filename,text:j.prompt||'',source:source('output')}),'compact'));
    return controls;
  };
  for(const a of artifacts){
    if(a.kind==='image'){
      if(a===images[0]){const grid=mediaThumbGrid(images,{extra:artifactActions,bookmark:false});grid.className+=' result-thumb-grid';content.append(grid);}
      continue;
    }
    const tile=card(''),preview=mediaPreview(a,a.kind,false);
    add(tile,preview,row(badge(a.kind==='video'?'视频':'音频'),hint(bytes(a.size))));
    if(a.kind==='video'){const settings={loop:false};tile.append(check('循环播放',settings,'loop',v=>preview.loop=v));}
    tile.append(artifactActions(a));content.append(tile);
  }
  if(j.references?.length||j.draftReferences?.length){
    const inputs=[...(j.references||[]),...(j.draftReferences||[])].filter(a=>a.available!==false),refs=el('div','stack'),pictures=inputs.filter(a=>a.mime.startsWith('image/'));
    const save=a=>button('☆ 收藏',()=>openSaveToLibraryDialog({type:a.mime.split('/')[0],title:a.name||a.filename,asset:a,fromReference:a.filename,source:source('input')}),'compact');
    if(pictures.length)refs.append(mediaThumbGrid(pictures,{bookmark:false,extra:save}));
    for(const a of inputs.filter(a=>!a.mime.startsWith('image/')))refs.append(add(el('div','stack'),mediaPreview(a,a.mime.split('/')[0]),save(a)));
    content.append(details('输入素材',refs));
  }
  if(r.usage)content.append(details('用量信息',el('pre','resulttext',JSON.stringify(r.usage,null,2))));
  if(updating&&$('dialog').open)renderDialogContent($('dialog'),'任务结果',content);
  else openDialog('任务结果',content,()=>{viewedJob=null;});
  viewedJob=j.localId;
}
function connectionCard(slot,title){
  const cfg=state.config,d={base:cfg[slot+'Base']||'',token:'',clear:false,studio:'',clearStudio:false,reuse:cfg.llmReuseMedia};
  const c=card(title),has=cfg['has'+slot[0].toUpperCase()+slot.slice(1)+'Token'];
  if(slot==='llm')c.append(check('复用媒体工坊地址与密钥',d,'reuse',v=>{base.querySelector('input').disabled=v;token.querySelector('input').disabled=v;}));
  const base=field('Base URL',d,'base',{placeholder:'https://…',disabled:slot==='llm'&&d.reuse});
  const token=field(slot==='media'?'普通密钥':'Token / 密钥',d,'token',{type:'password',placeholder:has?'已保存 · 留空保留':'请输入密钥',disabled:slot==='llm'&&d.reuse});
  token.querySelector('input').autocomplete='off';
  add(c,row(badge(has?'密钥已保存':'未配置密钥',has?'ready':'warn'),slot==='llm'&&cfg.llmReuseMedia?badge('复用媒体工坊','ready'):null),base,token,check('清除已保存密钥',d,'clear'));
  if(slot==='media'){
    const studio=field('高级视频工坊密钥',d,'studio',{type:'password',placeholder:cfg.hasStudioToken?'已保存 · 留空保留':'请输入高级视频工坊密钥'});studio.querySelector('input').autocomplete='off';
    c.append(details('高级视频工坊 / Studio Key',badge(cfg.hasStudioToken?'密钥已保存':'未配置密钥',cfg.hasStudioToken?'ready':'warn'),studio,check('清除高级视频工坊密钥',d,'clearStudio')));
  }
  const catalog=state[slot+'Catalog'];
  add(c,hint(catalog?'已缓存目录 · '+(catalog.updatedAt||catalog.version||'可离线查看'):'暂无缓存目录'),row(button('保存连接',async b=>{
    b.disabled=true;
    try{
      const body={[slot+'Base']:d.base};if(d.clear||d.token)body[slot+'Token']=d.clear?'':d.token;
      if(slot==='media'&&(d.clearStudio||d.studio))body.studioToken=d.clearStudio?'':d.studio;
      if(slot==='llm')body.llmReuseMedia=d.reuse;
      const updated=await api('settings/'+slot,body);state=updated;render();toast(updated.warning||'连接已保存');
    }finally{b.disabled=false;}
  },'primary'),button('刷新目录',async()=>{await api(slot+'/refresh',slot==='codex'?{force:true}:{});await reload();toast('目录已刷新');})));
  return c;
}
function settingsView(){
  const pref={keepAllJobs:!!state.config.keepAllJobs},voice=!!(window.SpeechRecognition||window.webkitSpeechRecognition);
  return add(el('div'),hero('CONNECTION / 连接','连接与本机存储','独立设置三种创作引擎。密钥仅保存在本机服务。'),
    connectionCard('codex','CodexTask'),connectionCard('media','媒体工坊'),connectionCard('llm','本地模型'),
    card('作品保留策略',choices({false:'保留最近 30 条',true:'保留全部作品'},pref.keepAllJobs,async v=>{
      if(v==='false'&&pref.keepAllJobs&&!confirm('切换后将删除超出最近 30 条的本地作品，继续？'))return;
      state=await api('settings/storage',{keepAllJobs:v==='true'});render();
    }),hint('当前 '+state.jobs.length+' 条任务 · 本机媒体占用 '+bytes(state.storageBytes)),
    nativeAPI()?.open_data_dir?button('打开本机数据目录',async()=>{const result=await nativeAPI().open_data_dir();if(!result.ok)throw Error(result.error||'无法打开本机数据目录');}):null,
    button('清空任务历史',async()=>{ensureKidsIdle();if(scriptRuns.size||hasActiveAssetRuns()||variantRun)throw Error('请等待工作流结束后清空历史');if(confirm('删除所有本地任务、参考素材与产物？角色素材库不受影响。')){state=await api('jobs/clear',{});render();toast('任务历史已清空');}},'danger')),
    card('端侧语音套件',voicePackPanel()),
    card('本机能力',row(badge(state.ffmpegSource==='bundled'?'本机视频裁剪 (ffmpeg)：已内置可用':state.ffmpegAvailable?'本机视频裁剪 (ffmpeg)：系统可用':'本机视频裁剪 (ffmpeg)：不可用',state.ffmpegAvailable?'ready':'warn'),badge(voice?'浏览器语音识别可用':'浏览器语音识别不可用',voice?'ready':'warn'),badge(navigator.mediaDevices?'相机 / 麦克风可请求授权':'相机 / 麦克风不可用')),hint('本机服务始终只监听环回地址。媒体、目录、任务历史与角色素材均保存在本机。')));
}
document.querySelector('.brand').addEventListener('click',e=>{e.preventDefault();navigate('create');});
// Clipboard images can also be pasted directly into the Codex composer.
document.addEventListener('paste',async e=>{
  if(e.defaultPrevented||page!=='create'||engine!=='codex'||$('dialog').open)return;
  const files=[...e.clipboardData.files].filter(f=>f.type.startsWith('image/'));
  if(files.length){e.preventDefault();try{for(const f of files)codex.images.push(await fileToAsset(f,'image'));render();}catch(err){toast(err.message);}}
});
// The bridge is injected asynchronously by the native renderer.
window.addEventListener?.('pywebviewready',()=>{
  document.querySelector('link[rel="manifest"]')?.remove();
  if(page==='settings')render();
});
reload().then(()=>{
  void refreshStartupMediaCatalog();
  if(state.nativeDesktop||nativeAPI())document.querySelector('link[rel="manifest"]')?.remove();
  else if('serviceWorker' in navigator)navigator.serviceWorker.register('/sw.js').catch(()=>{});
}).catch(e=>{render();toast(e.message);$('connection').lastChild.textContent=' 本机服务未连接';});
setInterval(pollAll,350);
setInterval(pollAsr,1000);

setInterval(tickProgress,1000);
