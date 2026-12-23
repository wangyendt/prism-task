// Optional dependency-free Node smoke tests for the vanilla frontend.
// These exercise rendering logic and pure workflow contracts, not browser APIs.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

class Element {
  constructor(tag) {
    this.tagName = tag;
    this.children = [];
    this.style = {};
    this.classList = {add(){},remove(){}};
    this.value = '';
    this.listeners = {};
    this.attributes = {};
    this.isConnected = true;
    this.offsetHeight = 116;
  }
  set innerHTML(_) { throw Error('Unsafe HTML sink'); }
  append(...children) { this.children.push(...children); }
  replaceChildren(...children) { this.children = children; }
  setAttribute(name,value) { this.attributes[name]=String(value); }
  removeAttribute(name) { delete this.attributes[name];delete this[name]; }
  setPointerCapture() {}
  addEventListener(name, handler) {
    const previous=this.listeners[name];
    this.listeners[name]=previous?e=>{previous(e);return handler(e);}:handler;
  }
  focus(){context.document.activeElement=this;this.listeners.focus?.();}
  setSelectionRange(start,end){this.selectionStart=start;this.selectionEnd=end;}
  closest(tag){return this.tagName===tag?this:null;}
  querySelector(tag) {
    const tags = tag.split(',').map(t=>t.trim());
    if (tags.includes(this.tagName)) return this;
    for (const c of this.children) {
      const found = c.querySelector?.(tag);
      if (found) return found;
    }
    return null;
  }
  showModal(){this.open=true;}
  close(){this.open=false;this.onclose?.();}
  get lastChild() { return this.children.at(-1); }
  text() { return [this.textContent||'',...this.children.map(c=>c.text?.()||'')].join(' '); }
}
const ids = new Map();
const byId=id=>{if(!ids.has(id))ids.set(id,new Element('div'));return ids.get(id);};
byId('connection').append(new Element('span'));
const documentListeners=new Map();
const context = vm.createContext({
  document: {createElement: tag=>new Element(tag), getElementById:byId,
    querySelector:()=>new Element('a'),
    addEventListener(name,fn){if(!documentListeners.has(name))documentListeners.set(name,new Set());documentListeners.get(name).add(fn);},
    removeEventListener(name,fn){documentListeners.get(name)?.delete(fn);}},
  navigator:{}, window:{location:{origin:'http://127.0.0.1:1234',href:'http://127.0.0.1:1234/'}}, URL, crypto:require('node:crypto').webcrypto,
  setInterval(){}, clearInterval(){}, setTimeout(){}, clearTimeout(){}, Blob,
  fetch: async url=>({ok:true,blob:async()=>new Blob([url]),json:async()=>({
    config:{hasCodexToken:true,hasMediaToken:true,hasStudioToken:true,llmReuseMedia:true},
    jobs:[],characters:{groups:[],items:[]},storageBytes:0
  })})
});
context.XMLHttpRequest=class {
  upload={};
  open(method,url){this.method=method;this.url=url;}
  setRequestHeader(){}
  async send(body){
    this.upload.onprogress?.({lengthComputable:true,loaded:45,total:100});
    try{
      const response=await context.fetch(this.url,{method:this.method,body});
      this.status=response.ok?202:400;this.responseText=JSON.stringify(await response.json());this.onload();
    }catch{this.onerror();}
  }
};
const source=fs.readFileSync(path.join(__dirname,'static','app.js'),'utf8');
vm.runInContext(source,context);
const run=code=>vm.runInContext(code,context);

test('startup media catalog refresh is once-only, non-blocking, and silent on failure',async()=>{
  await new Promise(resolve=>setImmediate(resolve));
  const old={state:run('state'),api:run('api'),render:run('render'),toast:run('toast'),started:run('startupMediaRefreshStarted')};
  const calls=[],renders=[],toasts=[];let resolveFetch,rejectFetch;
  context.startupRefreshApi=(route,body)=>{calls.push({route,body});return new Promise((resolve,reject)=>{resolveFetch=resolve;rejectFetch=reject;});};
  context.startupRefreshRender=()=>renders.push(true);
  context.startupRefreshToast=(...args)=>toasts.push(args);
  context.startupRefreshOld=old;
  try{
    run('api=startupRefreshApi;render=startupRefreshRender;toast=startupRefreshToast;state={...state,config:{hasMediaToken:false,mediaBase:"https://fixture.example"},mediaCatalog:{routes:{},tasks:{}}};startupMediaRefreshStarted=false');
    await run('refreshStartupMediaCatalog()');assert.equal(calls.length,0);
    run('state.config.hasMediaToken=true;state.config.mediaBase="";startupMediaRefreshStarted=false');
    await run('refreshStartupMediaCatalog()');assert.equal(calls.length,0);
    run('state.config.mediaBase="https://fixture.example";startupMediaRefreshStarted=false');
    const cached=run('state.mediaCatalog'),pending=run('refreshStartupMediaCatalog()');
    assert.equal(calls.length,1);assert.equal(calls[0].route,'media/refresh');
    assert.equal(run('state.mediaCatalog'),cached);assert.equal(renders.length,0);
    await run('refreshStartupMediaCatalog()');assert.equal(calls.length,1);
    rejectFetch(Error('offline'));await pending;
    assert.equal(run('state.mediaCatalog'),cached);assert.equal(toasts.length,0);assert.equal(renders.length,0);
    run('startupMediaRefreshStarted=false');
    const unchanged=run('refreshStartupMediaCatalog()');resolveFetch({routes:{},tasks:{}});await unchanged;
    assert.equal(renders.length,0);assert.equal(run('state.mediaCatalog'),cached);
  }finally{
    run('state=startupRefreshOld.state;api=startupRefreshOld.api;render=startupRefreshOld.render;toast=startupRefreshOld.toast;startupMediaRefreshStarted=startupRefreshOld.started');
    for(const k of ['startupRefreshApi','startupRefreshRender','startupRefreshToast','startupRefreshOld'])delete context[k];
  }
});

test('changed startup catalog updates only catalog, preserving drafts, focus, dialogs and scroll',async()=>{
  const old={state:run('state'),api:run('api'),render:run('render'),toast:run('toast'),started:run('startupMediaRefreshStarted'),focus:context.document.activeElement,
    scroll:context.window.scrollTo,x:context.window.scrollX,y:context.window.scrollY,dialog:byId('dialog').open,gallery:byId('gallery').open,draft:run('draft("image_to_video").prompt')};
  let next,resolveFetch;const renders=[],toasts=[],scrolls=[];
  context.startupRefreshApi=()=>new Promise(resolve=>{resolveFetch=resolve;});
  context.startupRefreshRender=()=>renders.push(true);
  context.startupRefreshToast=(...args)=>toasts.push(args);
  context.startupRefreshOld=old;
  context.window.scrollX=9;context.window.scrollY=137;context.window.scrollTo=(x,y)=>scrolls.push([x,y]);
  try{
    run('api=startupRefreshApi;render=startupRefreshRender;toast=startupRefreshToast;state={...state,config:{hasMediaToken:true,mediaBase:"https://fixture.example"},mediaCatalog:{version:"cached",routes:{},tasks:{}}};draft("image_to_video").prompt="unsaved"');
    const stateBefore=run('state'),draftBefore=run('draft("image_to_video")');
    for(const [focus,modal,gallery,expected] of [[null,false,false,1],['input',false,false,1],['textarea',false,false,1],[null,true,false,1],[null,false,true,1]]){
      context.document.activeElement=focus?new Element(focus):null;
      byId('dialog').open=modal;byId('gallery').open=gallery;
      run('startupMediaRefreshStarted=false');
      const pending=run('refreshStartupMediaCatalog()');
      next={version:String(expected)+String(focus)+String(modal)+String(gallery),routes:{},tasks:{},h3_loras:[]};
      resolveFetch(next);await pending;
      assert.equal(run('state.mediaCatalog'),next);
      assert.equal(run('state'),stateBefore);assert.equal(run('draft("image_to_video")'),draftBefore);
      assert.equal(run('draft("image_to_video").prompt'),'unsaved');
      assert.equal(renders.length,expected);
      assert.equal(context.document.activeElement?.tagName,focus??undefined);
    }
    assert.deepEqual(scrolls,[[9,137]]);assert.equal(toasts.length,0);
    run('startupMediaRefreshStarted=false');
    const superseded=run('refreshStartupMediaCatalog()');
    run('state.mediaCatalog={version:"manual"}');
    resolveFetch({version:'old-startup'});await superseded;
    assert.equal(run('state.mediaCatalog.version'),'manual');
    next=run('state.mediaCatalog');
    run('startupMediaRefreshStarted=false');
    const stale=run('refreshStartupMediaCatalog()');run('state.config.mediaBase="https://other.example"');
    resolveFetch({version:'stale'});await stale;
    assert.equal(run('state.mediaCatalog'),next);
  }finally{
    run('draft("image_to_video").prompt=startupRefreshOld.draft;state=startupRefreshOld.state;api=startupRefreshOld.api;render=startupRefreshOld.render;toast=startupRefreshOld.toast;startupMediaRefreshStarted=startupRefreshOld.started');
    context.document.activeElement=old.focus;context.window.scrollTo=old.scroll;context.window.scrollX=old.x;context.window.scrollY=old.y;
    byId('dialog').open=old.dialog;byId('gallery').open=old.gallery;
    for(const k of ['startupRefreshApi','startupRefreshRender','startupRefreshToast','startupRefreshOld'])delete context[k];
  }
});

test('all top-level pages, engines and media task composers render', async()=>{
  await new Promise(resolve=>setImmediate(resolve));
  for(const code of [
    "page='create';engine='codex';render();",
    "page='create';engine='llm';render();",
    "page='create';engine='media';for(const t of Object.keys(taskNames).filter(t=>t!=='extract')){mediaTask=t;render();}",
    "mediaTask='video.studio';for(const mode of ['swap','refine','wan_refine','upscale']){draft(mediaTask).mode=mode;render();}",
    "page='workflows';for(const t of ['director','kids','script']){workflowTab=t;render();}",
    "page='workflows';workflowTab='kids';kids.tab='story';render();",
    "page='library';render();",
    "page='history';render();",
    "page='settings';render();"
  ]) assert.doesNotThrow(()=>run(code),code);
  assert.match(byId('workspace').text(),/作品保留策略/);
});

test('H3 plans always meet the frame lattice and budget',()=>{
  for(let seconds of [5,10,20,30,60,180,300,600])for(let count of [0,1,2,6,60,120]){
    const frames=Array.from(run('planFrames('+seconds+','+count+')'));
    assert.ok(frames.length>=1&&frames.length<=120);
    if(count)assert.equal(frames.length,count);
    assert.ok(frames.every(f=>f>=39&&f<=243&&(f-5)%17===0));
    assert.ok(frames.reduce((a,b)=>a+b,0)<=14400);
  }
});

test('60s and 180s plans target net duration with snappier 175-frame raw pacing',()=>{
  const fixtures=[[60,[192,192,...Array(7).fill(175)]],[180,[192,...Array(27).fill(175)]]];
  for(const [seconds,expected] of fixtures){
    const frames=Array.from(run('planFrames('+seconds+')')),raw=frames.reduce((a,b)=>a+b,0);
    assert.deepEqual(frames,expected);
    assert.ok(Math.abs((raw-22*(frames.length-1))/24-seconds)<=3);
    assert.ok(raw<=14400);
    const fixed=Array.from(run('planFrames('+seconds+','+frames.length+')'));
    assert.deepEqual(fixed,frames);
  }
});

test('script parser handles fenced JSON, role names and plain-text scenes',()=>{
  const raw='前言\n```json\n{"title":"森林","shots":[{"prompt":"小鹿跑过森林","frames":243,"characters":["小鹿"]},{"prompt":"森林","frames":243},{"prompt":"<Picture 1>","frames":243}]}\n```';
  const result=run('parseScript('+JSON.stringify(raw)+',[{id:"deer",name:"小鹿"}],20)');
  assert.ok(result.structured);
  assert.equal(result.shots[0].characterIds[0],'deer');
  assert.equal(result.shots[2].characterIds[0],'deer');
  assert.ok(result.shots.reduce((n,s)=>n+s.frames,0)<=14400);
  const plain=run('parseScript("镜头 1：小鹿跑\\n\\n镜头 2：森林全景",[{id:"deer",name:"小鹿"}],10)');
  assert.equal(plain.structured,false);
  assert.equal(plain.shots.length,2);
  assert.equal(plain.shots[0].characterIds[0],'deer');
  assert.equal(result.shots[0].prompt,'<Picture 1>跑过森林');
  assert.equal(plain.shots[0].prompt,'<Picture 1>跑');
});

test('director binding remaps once in active order, binds literal names and guarantees selected tags',()=>{
  const cast=[{id:'l',name:'landiy'},{id:'m',name:'manping'},{id:'a',name:'Al'},{id:'c',name:'小鹿'}];
  const bind=(prompt,ids)=>run(`bindDirectorPrompt(${JSON.stringify(prompt)},${JSON.stringify(cast)},${JSON.stringify(ids)})`);
  assert.equal(bind('LANDIY and manping wave',['l','m']),'<Picture 1> and <Picture 2> wave');
  assert.equal(bind('<Picture 2> greets <Picture 1>',['m']),'<Picture 1> greets landiy');
  assert.equal(bind('<Picture 1> greets <Picture 2>',['m','l']),'<Picture 2> greets <Picture 1>');
  assert.equal(bind('Al walks with al; walk, Aladdin, _Al',['a']),'<Picture 1> walks with <Picture 1>; walk, Aladdin, _Al');
  assert.equal(bind('小鹿在森林里',['c']),'<Picture 1>在森林里');
  assert.equal(bind('<Picture 1> and <Picture 2>',['l','m']),'<Picture 1> and <Picture 2>');
  assert.equal(bind('A forest',['missing','m','l']),'本镜参考人物：<Picture 1>、<Picture 2>。A forest');
  assert.equal(bind('landiy sees <Picture 2>',[]),'landiy sees <Picture 2>');
  const parsed=run(`parseScript('manping walks',${JSON.stringify(cast)},5)`);
  assert.equal(parsed.shots[0].prompt,'<Picture 2> walks');
  assert.equal(bind(parsed.shots[0].prompt,['m']),'<Picture 1> walks');
  assert.match(run(`scriptPrompt('story',${JSON.stringify(cast)},10)`),/"prompt":"中景：<Picture 1> 和 <Picture 2>/);
});

test('director binding removes redundant own-tag names but preserves dialogue and other prose',()=>{
  const cast=[{id:'x',name:'林夏'},{id:'z',name:'周远'},{id:'a',name:'Al'}];
  const bind=(prompt,ids=['x'])=>run('bindDirectorPrompt('+JSON.stringify(prompt)+','+JSON.stringify(cast)+','+JSON.stringify(ids)+')');
  assert.equal(bind('<Picture 1> 林夏走下台阶'),'<Picture 1> 走下台阶');
  assert.equal(bind('<Picture 1>林夏的围巾，林夏抬头'),'<Picture 1>的围巾，林夏抬头');
  assert.equal(bind('<Picture 1> 林夏'),'<Picture 1>');
  assert.equal(bind('<Picture 2> 周远说「林夏，等你好久了」，<Picture 1>林夏走近',['z','x']),'<Picture 1> 说「林夏，等你好久了」，<Picture 2>走近');
  assert.equal(bind('「林夏，等你好久了」'),'本镜参考人物：<Picture 1>。「林夏，等你好久了」');
  assert.equal(bind('<Picture 1>说「<Picture 1> 林夏」；“林夏”'),'<Picture 1>说「<Picture 1> 林夏」；“林夏”');
  assert.equal(bind('<Picture 3> Aladdin turns, then <Picture 3> AL walks',['a']),'<Picture 1> Aladdin turns, then <Picture 1> walks');
});

test('character prompt uses visual description for Codex and keeps names for local or empty appearance',()=>{
  for(const engine of ['codex','media']){
    const prompt=run(`characterPrompt('汪汪队','阿奇（Chase）','蓝色制服','turnaround',true,'${engine}')`);
    assert.match(prompt,/蓝色制服/);assert.match(prompt,/三视图/);assert.match(prompt,/唯一身份依据/);
    if(engine==='codex')assert.doesNotMatch(prompt,/汪汪队|阿奇|Chase/);
    else assert.match(prompt,/汪汪队.*阿奇（Chase）/);
  }
  assert.match(run("characterPrompt('汪汪队','阿奇','  ','single',false,'codex')"),/汪汪队.*阿奇/);
});

test('failed Codex job shows the exact error code and upstream explanation',()=>{
  run(`showJob({localId:'failed-binding',kind:'codex',status:'failed',errorMessage:'生成失败 · 上游说明：图片请求被拦截',result:{errorCode:'DIRECT_EMPTY_IMAGE'}})`);
  const modal=byId('dialog');assert.match(modal.text(),/DIRECT_EMPTY_IMAGE/);assert.match(modal.text(),/图片请求被拦截/);
  modal.close();
});

test('failed tasks of every engine display one safe error code in history and detail',()=>{
  try {
    for(const kind of ['codex','llm','media','studio','extract']){
      const fixture={localId:'failure',kind,status:'failed',created:1,errorMessage:'服务端资源繁忙，请重试',
        result:{errorCode:'FUTURE_GATEWAY_FAILURE'}};
      context.failureFixture=fixture;
      run('state.jobs=[failureFixture];filter="all";showJob(failureFixture)');
      for(const content of [byId('dialog').text(),run('historyView().text()')]){
        assert.match(content,/服务端资源繁忙/);
        assert.equal(content.split('（错误码：FUTURE_GATEWAY_FAILURE）').length,2);
      }
      fixture.errorMessage+='（错误码：FUTURE_GATEWAY_FAILURE）';
      assert.equal(run('jobError(failureFixture)'),fixture.errorMessage);
      fixture.errorMessage='';fixture.result.errorCode='https://private.test';
      assert.doesNotMatch(run('jobError(failureFixture)'),/private/);
    }
  }finally{run('state.jobs=[];closeDialog()');delete context.failureFixture;}
});

test('rprmax thinking warning is amber, unique, and responds to checkbox and model selection',()=>{
  const previous=run('state.llmCatalog');
  try{
    run("state.llmCatalog={models:[{id:'RPRMAX-local',ready:true,runnable:true,gpus_required:1},{id:'abliterix',ready:true,runnable:true,gpus_required:1}]}");
    for(const compact of [false,true]){
      const controls=run("llmControls({model:'RPRMAX-local',maxTokens:1024,thinking:false},"+compact+")");
      const checkbox=descendants(controls,'input').find(n=>n.type==='checkbox');
      const warnings=()=>descendants(controls,'p').filter(n=>n.className.includes('thinking-warning'));
      assert.equal(warnings().length,0);
      checkbox.checked=true;checkbox.listeners.change();
      assert.equal(warnings().length,1);
      assert.match(warnings()[0].textContent,/rprmax.*EMPTY.*abliterix \/ 397b/);
      if(compact){
        const select=descendants(controls,'select')[0];
        select.value='abliterix';select.listeners.input();assert.equal(warnings().length,0);
        select.value='RPRMAX-local';select.listeners.input();assert.equal(warnings().length,1);
      }
      checkbox.checked=false;checkbox.listeners.change();assert.equal(warnings().length,0);
      assert.doesNotMatch(run("llmControls({model:'abliterix',maxTokens:1024,thinking:true},"+compact+").text()"),/易耗尽生成长度/);
    }
  }finally{context.previousCatalog=previous;run('state.llmCatalog=previousCatalog');delete context.previousCatalog;}
});

test('model profile, slot and authorization defaults match Android',()=>{
  assert.equal(run('profileName("text_to_image","flux")'),'FLUX.3');
  assert.equal(run('profileName("reference_video","depth")'),'H3 + Depth');
  assert.equal(run('draft("video.studio").algorithm'),'v4');
  assert.equal(run('draft("video.studio").variant'),'1a');
  assert.equal(run('draft("video.studio").consent'),false);
  assert.equal(run('allowedSlots("reference_video",{profile:"h3"}).length'),6);
  assert.equal(run('allowedSlots("video.studio",{mode:"refine"}).includes("audio_source")'),true);
  assert.equal(run('validWan(81,true)'),true);
  assert.equal(run('validWan(85,true)'),false);
  assert.equal(run('validDimensions(832,480)'),true);
  assert.equal(run('validDimensions(1536,1536)'),false);
});

test('native download uses the save bridge; browser download stays a link',async()=>{
  const link=run('download({url:"/media/artifacts/example.mp4",filename:"example.mp4"})');
  let prevented=false, calls=[];
  const event={preventDefault(){prevented=true;}};
  await link.listeners.click(event);
  assert.equal(prevented,false);
  context.window.pywebview={api:{
    save_file:async(...args)=>{calls.push(args);return {ok:true,cancelled:true};},
    open_data_dir:async()=>({ok:true})
  }};
  try{
    await link.listeners.click(event);
    assert.equal(prevented,true);
    assert.deepEqual(calls,[['/media/artifacts/example.mp4','example.mp4']]);
    for(const folder of ['voices','library']){
      const saved=run(`download({url:'/media/${folder}/fixture.wav',filename:'fixture.wav'})`);
      await saved.listeners.click(event);
      assert.deepEqual(calls.at(-1),[`/media/${folder}/fixture.wav`,'fixture.wav']);
    }
    assert.match(run('settingsView().text()'),/打开本机数据目录/);
  }finally{delete context.window.pywebview;}
});

test('offline ASR model is the default and download status is rendered independently',()=>{
  run("state.asr={nativeAvailable:true,downloaded:true,downloading:false,progress:100};state.ffmpegAvailable=true;state.ffmpegSource='bundled';draft('asr').profile='';mediaTask='asr';page='create';engine='media';render();");
  assert.equal(run("draft('asr').profile"),'sensevoice-small-int8');
  assert.match(byId('workspace').text(),/离线极速 · SenseVoice-Small/);
  assert.match(byId('workspace').text(),/云端 · Paraformer/);
  assert.match(byId('workspace').text(),/模型已就绪/);
  run("updateAsr({nativeAvailable:true,downloaded:false,downloading:true,progress:42,downloadedBytes:42,totalBytes:100})");
  assert.match(byId('workspace').text(),/42%/);
  assert.match(byId('workspace').text(),/取消下载/);
  run("updateAsr({nativeAvailable:true,downloaded:false,downloading:false,progress:0})");
  assert.match(byId('workspace').text(),/下载离线语音模型/);
  assert.match(run('settingsView().text()'),/本机视频裁剪 \(ffmpeg\)：已内置可用/);
});

test('local ASR submits directly to the local API without any gateway',async()=>{
  const oldFetch=context.fetch;
  const calls=[];
  context.fetch=async(url,options)=>{calls.push([url,JSON.parse(options.body)]);return {ok:true,json:async()=>({text:'你好',engine:'sensevoice-small-int8',localId:'fixture'})};};
  context.FileReader=class{readAsDataURL(){this.result='data:audio/wav;base64,Zml4dHVyZQ==';this.onload();}};
  try{
    const result=await run("state.asr={nativeAvailable:true,downloaded:true};submitMedia('asr',{profile:LOCAL_ASR,slots:{audio:{mime:'audio/wav',blob:{type:'audio/wav'}}}})");
    assert.equal(result.text,'你好');
    assert.equal(calls.length,1);
    assert.equal(calls[0][0],'/api/local/asr/transcribe');
    assert.deepEqual(calls[0][1],{mime:'audio/wav',dataBase64:'Zml4dHVyZQ==',saveToHistory:true,taskLabel:'离线语音识别'});
  }finally{context.fetch=oldFetch;delete context.FileReader;}
});

test('voice suite displays all three model statuses and availability',()=>{
  run("updateVoicePack({asr:{nativeAvailable:true,downloaded:true,streaming:{nativeAvailable:true,downloading:true,progress:55,totalBytes:200,downloadedBytes:110}},polish:{nativeAvailable:true,downloaded:false,totalBytes:400}})");
  const panel=run('voicePackPanel().text()');
  assert.match(panel,/Zipformer/);
  assert.match(panel,/SenseVoice-Small/);
  assert.match(panel,/Qwen3-0.6B/);
  assert.match(panel,/55%/);
  assert.match(panel,/一键下载全套端侧语音模型/);
  assert.equal(run('voiceReady()'),true);
});

test('voice modal streams PCM, edits and copies each transcript, toggles and inserts/replaces',async()=>{
  const oldFetch=context.fetch,oldInterval=context.setInterval,calls=[],tracks=[],inserted=[],constraints=[],modules=[];
  const find=(node,caption)=>node.textContent===caption?node:node.children.map(c=>find(c,caption)).find(Boolean);
  const byClass=(node,cls)=>node.className===cls?node:node.children.map(c=>byClass(c,cls)).find(Boolean);
  let processor,flush,granted=false,now=10000;
  context.Date=class extends Date{static now(){return now;}};
  context.setInterval=(fn,ms)=>{if(ms===120)flush=fn;};
  const storage=new Map([['prism.voice.mic','mic-2']]);
  context.localStorage={getItem:key=>storage.get(key),setItem:(key,value)=>storage.set(key,value)};
  context.navigator.mediaDevices={
    enumerateDevices:async()=>[{kind:'audioinput',deviceId:'mic-1',label:granted?'Laptop Mic':''},
      {kind:'audioinput',deviceId:'mic-2',label:granted?'USB Mic':''},{kind:'audiooutput',deviceId:'speaker',label:'Speaker'}],
    getUserMedia:async options=>{constraints.push(options);granted=true;return {getTracks:()=>[{stop:()=>tracks.push('stopped')}],getAudioTracks:()=>[{label:'Laptop Mic'}]};}
  };
  context.window.AudioContext=context.AudioContext=class{
    constructor(){this.sampleRate=16000;this.destination={};this.audioWorklet={addModule:async path=>modules.push(path)};}
    createMediaStreamSource(){return {connect(){}};}
    createGain(){return {gain:{},connect(){}};}
    createScriptProcessor(){return processor={connect(){},disconnect(){}};}
    async resume(){} async close(){}
  };
  context.AudioWorkletNode=class{
    constructor(ctx,name){assert.equal(name,'prism-mic');this.port={};processor=this;}
    connect(){} disconnect(){}
  };
  context.FileReader=class{readAsDataURL(blob){blob.arrayBuffer().then(data=>{this.result='data:application/octet-stream;base64,'+Buffer.from(data).toString('base64');this.onload();});}};
  context.insertVoice=(...args)=>inserted.push(args);
  context.fetch=async(url,options)=>{
    calls.push([url,options.body?JSON.parse(options.body):null]);
    const data=url.endsWith('/start')?{sessionId:'fixture'}:url.endsWith('/chunk')?{committedText:'你好。',partialText:'世界'}:
      url.endsWith('/finish')?{rawText:'嗯你好世界',ruleCleanedText:'你好世界',seconds:.08}:
      url.endsWith('/run')?{polishedText:'你好世界。',seconds:.41,engine:'qwen3-0.6b'}:
      {asr:{nativeAvailable:true,downloaded:true,streaming:{nativeAvailable:true,downloaded:true}},polish:{nativeAvailable:true,downloaded:true}};
    return {ok:true,json:async()=>data};
  };
  try{
    run("state.asr={nativeAvailable:true,downloaded:true,streaming:{nativeAvailable:true,downloaded:true}};state.polish={nativeAvailable:true,downloaded:true};dictate(insertVoice)");
    const modal=byId('dialog');
    const editor=byClass(modal,'voice-editor'),live=byClass(modal,'voice-transcript');
    assert.equal(editor.hidden,false);assert.equal(live.hidden,true);
    await new Promise(resolve=>setImmediate(resolve));
    const mic=byClass(modal,'voice-mic'),language=byClass(modal,'voice-language'),warning=byClass(modal,'voice-silent-warning');
    assert.equal(mic.value,'mic-2');
    assert.equal(language.value,'zh');
    mic.value='mic-1';mic.onchange();
    assert.equal(storage.get('prism.voice.mic'),'mic-1');
    language.value='auto';await language.onchange();
    await find(modal,'开始说话').listeners.click();
    assert.equal(editor.hidden,true);assert.equal(live.hidden,false);
    assert.equal(constraints[0].audio.deviceId.exact,'mic-1');
    assert.equal(constraints[0].audio.echoCancellation,true);
    assert.equal(constraints[0].audio.noiseSuppression,true);
    assert.equal(constraints[0].audio.autoGainControl,true);
    assert.equal(constraints[0].audio.channelCount,1);
    assert.deepEqual(modules,['/audio-worklet.js']);
    assert.match(modal.text(),/当前麦克风：Laptop Mic/);
    assert.match(mic.text(),/USB Mic/);
    assert.equal(calls.find(c=>c[0].endsWith('/start'))[1].language,'auto');
    assert.equal(warning.hidden,true);
    now+=2600;flush();
    assert.equal(warning.hidden,false);
    assert.match(warning.textContent,/未检测到麦克风声音/);
    processor.port.onmessage({data:new Float32Array(3520).fill(.5)});
    flush();
    assert.equal(warning.hidden,true);
    assert.equal(byClass(modal,'voice-level-fill').style.width,'50%');
    await find(modal,'停止').listeners.click();
    const paths=calls.map(c=>c[0]);
    assert.ok(paths.includes('/api/local/asr/warmup'));
    assert.ok(paths.includes('/api/local/polish/warmup'));
    assert.deepEqual(calls.filter(c=>c[0].endsWith('/asr/warmup')).map(c=>c[1].language),['zh','auto']);
    assert.ok(paths.indexOf('/api/local/asr/stream/chunk')<paths.indexOf('/api/local/asr/stream/finish'));
    assert.ok(paths.indexOf('/api/local/asr/stream/finish')<paths.indexOf('/api/local/polish/run'));
    const pcm=Buffer.from(calls.find(c=>c[0].endsWith('/chunk'))[1].dataBase64,'base64');
    assert.equal(pcm.length,7040);assert.equal(pcm.readInt16LE(0),16383);
    assert.match(modal.text(),/终稿 0.08s · 优化 0.41s/);
    assert.equal(editor.hidden,false);assert.equal(live.hidden,true);assert.equal(editor.value,'你好世界。');
    const copies=[];context.navigator.clipboard={writeText:async text=>copies.push(text)};
    editor.value='优化后的手工编辑';editor.listeners.input();
    await find(modal,'复制').listeners.click();
    assert.deepEqual(copies,['优化后的手工编辑']);
    await find(modal,'恢复原文').listeners.click();
    assert.equal(editor.value,'嗯你好世界');
    editor.value='原文手工修订';editor.listeners.input();
    await find(modal,'查看优化版').listeners.click();
    assert.equal(editor.value,'优化后的手工编辑');
    await find(modal,'恢复原文').listeners.click();
    assert.equal(editor.value,'原文手工修订');
    await find(modal,'替换提示词').listeners.click();
    assert.deepEqual(inserted,[['原文手工修订',true]]);
    run('dictate(insertVoice)');
    const manual=byClass(modal,'voice-editor'),insert=find(modal,'一键插入提示词');
    assert.equal(insert.disabled,true);
    manual.value='   ';manual.listeners.input();assert.equal(insert.disabled,true);
    manual.value='手动输入';manual.listeners.input();assert.equal(insert.disabled,false);
    await insert.listeners.click();
    assert.deepEqual(inserted,[['原文手工修订',true],['手动输入']]);
    assert.equal(tracks.length,1);
  }finally{
    context.fetch=oldFetch;context.setInterval=oldInterval;delete context.Date;delete context.localStorage;delete context.AudioWorkletNode;
    delete context.FileReader;delete context.AudioContext;delete context.window.AudioContext;delete context.navigator.mediaDevices;delete context.navigator.clipboard;
  }
});

test('worklet forwards copied mono samples and fallback graph stays live',async()=>{
  let registered,posted;
  const worklet=fs.readFileSync(path.join(__dirname,'static','audio-worklet.js'),'utf8');
  vm.runInNewContext(worklet,{Float32Array,AudioWorkletProcessor:class{constructor(){this.port={postMessage:(frame,transfer)=>{posted={frame,transfer};}};}},
    registerProcessor:(name,ctor)=>{assert.equal(name,'prism-mic');registered=ctor;}});
  const node=new registered(),frame=new Float32Array([.1,.2]);
  assert.equal(node.process([[frame]]),true);
  assert.notEqual(posted.frame,frame);
  assert.deepEqual(posted.frame,frame);
  assert.equal(posted.transfer[0],posted.frame.buffer);
  let fallback,gain,received;
  context.fakeMicCtx={destination:{},createMediaStreamSource:()=>({connect(){}}),
    createGain:()=>gain={gain:{},connect(){}},createScriptProcessor:()=>fallback={connect(){}}};
  context.receiveFrame=x=>received=x;
  try{
    await run('micProcessor(fakeMicCtx,{},receiveFrame)');
    assert.equal(gain.gain.value,1e-6);
    fallback.onaudioprocess({inputBuffer:{getChannelData:()=>frame}});
    assert.equal(received,frame);
  }finally{delete context.fakeMicCtx;delete context.receiveFrame;}
});

function descendants(node,tag){
  return [...(node.tagName===tag?[node]:[]),...node.children.flatMap(c=>descendants(c,tag))];
}
const findText=(node,value)=>node.textContent===value?node:node.children.map(c=>findText(c,value)).find(Boolean);
const findClass=(node,cls)=>node.className?.split(' ').includes(cls)?node:node.children.map(c=>findClass(c,cls)).find(Boolean);
test('shot editor updates the binding hint live and insertion auto-selects the cast member',async()=>{
  context.bindingDraft={cast:[{id:'l',name:'landiy'},{id:'m',name:'manping'}],shots:[{prompt:'manping walks',frames:73,characterIds:['m']}]};
  try{
    const box=run('shotEditor(bindingDraft)'),notice=findClass(box,'binding-hint'),input=box.querySelector('textarea');
    assert.equal(notice.hidden,false);assert.match(notice.textContent,/manping → <Picture 2>/);
    input.value='<Picture 2> walks';input.listeners.input();assert.equal(notice.hidden,true);
    input.value='manping walks';input.listeners.input();assert.equal(notice.hidden,false);
    await findText(box,'+ 插入 <Picture 1> landiy').listeners.click();
    assert.equal(context.bindingDraft.shots[0].prompt,'manping walks <Picture 1>');
    assert.deepEqual(context.bindingDraft.shots[0].characterIds,['m','l']);
  }finally{delete context.bindingDraft;}
});

test('submitted director prompts use shot-local numbers; history continuation restores global numbers',async()=>{
  const oldApi=run('api'),oldFiles=run('mediaFiles'),oldDirector=run('({...director})');
  context.localBindingDraft={width:832,height:480,seed:'',cast:[{id:'l',name:'landiy',image:{}},{id:'m',name:'manping',image:{}}],shots:[{prompt:'<Picture 2> walks',frames:73,characterIds:['m']}]};
  let sent;context.captureBinding=async(route,body)=>{sent=body;return body;};
  try{
    run('api=captureBinding;mediaFiles=async()=>({})');
    await run('submitDirector(localBindingDraft,"导演模式")');
    assert.equal(sent.job.shots[0].prompt,'<Picture 1> walks');
    assert.deepEqual(Array.from(sent.job.shots[0].images),['m']);
    assert.equal(context.localBindingDraft.shots[0].prompt,'<Picture 2> walks');
    context.localBindingJob={kind:'media',workflowDraft:sent.workflowDraft,retry:{job:sent.job}};
    await run('restoreWorkflow(localBindingJob,localBindingJob.retry,localBindingJob.retry.job,"")');
    assert.equal(run('director.shots[0].prompt'),'<Picture 2> walks');
  }finally{
    context.oldApiBinding=oldApi;context.oldFilesBinding=oldFiles;context.oldDirectorBinding=oldDirector;
    run('api=oldApiBinding;mediaFiles=oldFilesBinding;Object.assign(director,oldDirectorBinding)');
    for(const key of ['localBindingDraft','captureBinding','localBindingJob','oldApiBinding','oldFilesBinding','oldDirectorBinding'])delete context[key];
  }
});
test('prompt editor toggles raw text, renders rich blur, and protects toolbar and submit clicks',async()=>{
  const oldSet=context.setTimeout,oldClear=context.clearTimeout;
  let pending;context.setTimeout=(fn,ms)=>{assert.equal(ms,180);pending=fn;return 1;};
  context.clearTimeout=()=>{pending=null;};
  const calls=[];context.window.katex={render:(expr,node,opts)=>{assert.equal(opts.trust,false);calls.push(expr);node.textContent='math';}};
  const inputText='# Heading\n**bold** \\(a \\star b = a+b+ab\\)';
  context.promptFixture={prompt:''};
  try{
    const box=run('promptField(promptFixture)'),input=box.querySelector('textarea'),preview=findClass(box,'prompt-rendered');
    assert.equal(input.hidden,false);assert.equal(preview.hidden,true);
    input.focus();input.value=inputText;input.listeners.input();
    await findText(box,'预览渲染').listeners.click();
    assert.equal(input.hidden,true);assert.equal(preview.hidden,false);
    assert.ok(descendants(preview,'strong').length);assert.equal(calls.at(-1),'a \\star b = a+b+ab');
    preview.listeners.click();assert.equal(input.hidden,false);assert.equal(input.value,inputText);
    assert.equal(context.document.activeElement,input);assert.equal(input.selectionStart,inputText.length);
    const submit=new Element('button');context.document.activeElement=submit;
    input.listeners.blur({relatedTarget:submit});assert.equal(pending,null);assert.equal(input.hidden,false);
    const toolbar=findText(box,'导入文本');input.listeners.blur({relatedTarget:toolbar});assert.equal(pending,null);
    context.document.activeElement=null;input.listeners.blur({relatedTarget:null});assert.ok(pending);
    input.focus();assert.equal(pending,null);
    context.document.activeElement=null;input.listeners.blur({relatedTarget:null});assert.ok(pending);
    for(const fn of documentListeners.get('pointerdown'))fn({target:submit});
    assert.equal(pending,null);assert.equal(input.hidden,false);
    input.listeners.blur({relatedTarget:null});assert.equal(pending,null);
    for(const fn of documentListeners.get('pointerup'))fn({});
    context.document.activeElement=null;input.listeners.blur({relatedTarget:null});pending();
    assert.equal(input.hidden,true);assert.equal(preview.hidden,false);assert.equal(preview.style.height,'116px');
    const pick=box.querySelector('input');pick.files=[{text:async()=>'$y$'}];await pick.onchange();
    assert.equal(input.hidden,true);assert.equal(calls.at(-1),'y');
    await findText(box,'编辑原文').listeners.click();assert.equal(input.value,inputText+'\n$y$');
    pick.files=[{text:async()=>'plain'}];await pick.onchange();assert.equal(input.hidden,false);assert.equal(input.value,inputText+'\n$y$\nplain');
    const originalDictate=run('dictate');
    try{
      run("dictate=insert=>insert('**voice**')");
      await findText(box,'🎙 语音输入').listeners.click();
      assert.equal(input.hidden,false);assert.ok(input.value.endsWith('**voice**'));
      await findText(box,'预览渲染').listeners.click();
      run("dictate=insert=>insert('$z$',true)");
      await findText(box,'🎙 语音输入').listeners.click();
      assert.equal(input.hidden,true);assert.equal(calls.at(-1),'z');
    }finally{context.dictate=originalDictate;}
    assert.equal(run('promptField(promptFixture).querySelector("textarea").hidden'),true);
    for(const value of ['$$x$$','\\[x\\]','$x$','**bold**','# title','```js','- item','1. item','| a | b |']){
      assert.equal(run('hasRichSyntax('+JSON.stringify(value)+')'),true,value);
    }
    assert.equal(run('hasRichSyntax("ordinary text")'),false);
  }finally{context.setTimeout=oldSet;context.clearTimeout=oldClear;delete context.window.katex;delete context.promptFixture;context.document.activeElement=null;}
});
test('history and modal render full and legacy prompts, with one raw toggle for input and output',async()=>{
  const prompt='# Input\n**bold** $a+b$';
  const calls=[];context.window.katex={render:(expr,node,opts)=>{assert.equal(opts.trust,false);calls.push(expr);node.textContent='math';}};
  context.promptJob={localId:'input',status:'completed',prompt,promptPreview:'truncated',result:{text:'# Output $x$'}};
  context.legacyJob={localId:'legacy',status:'completed',promptPreview:'## Legacy $y$',result:{}};
  try{
    run('state.jobs=[promptJob,legacyJob];filter="all"');const history=run('historyView()');
    assert.ok(findClass(history,'job-prompt'));assert.match(history.text(),/Input.*bold/);assert.match(history.text(),/Legacy/);
    assert.doesNotMatch(history.text(),/truncated/);assert.deepEqual(calls,['a+b','y']);
    run('showJob(promptJob)');const modal=byId('dialog'),input=findClass(modal,'result-input-box');
    assert.match(input.text(),/Input.*bold/);assert.equal(calls.at(-1),'x');
    await findText(modal,'查看原始文本').listeners.click();
    assert.deepEqual(descendants(modal,'pre').map(n=>n.textContent),[prompt,'# Output $x$']);
    run('showJob(promptJob,true)');assert.equal(descendants(modal,'pre').length,2);
    await findText(modal,'渲染视图').listeners.click();assert.equal(descendants(modal,'pre').length,0);
    run('showJob(legacyJob)');assert.match(findClass(modal,'result-input-box').text(),/Legacy/);
    await findText(modal,'查看原始文本').listeners.click();assert.equal(descendants(modal,'pre')[0].textContent,'## Legacy $y$');
  }finally{run('state.jobs=[];closeDialog()');delete context.window.katex;delete context.promptJob;delete context.legacyJob;}
});
test('Markdown and math render through DOM nodes with strict KaTeX options and no HTML sink',()=>{
  const input=[
    '# Title','###### Small','',
    'Inline \\(1\\), $x^2$, $100 and $200. **bold** *italic*',
    '\\[','\\begin{aligned}','a &= b \\\\','c &= d','\\end{aligned}','\\]',
    '$$\\begin{cases}x&x>0\\end{cases}$$',
    '\\begin{aligned}a&=b\\end{aligned}',
    '- first','* second','1. one','2. two','> quotation',
    '| a | b |','| --- | --- |','| $y$ | <img src=x onerror=alert(1)> |',
    '\x60\x60\x60js','const value = "$z$"; <script>alert(1)</script>','\x60\x60\x60',
    'Inline code: \x60$x$ <iframe>\x60 and <svg onload=alert(1)>'
  ].join('\n');
  context.markdownFixture=input;
  const calls=[];
  context.window.katex={render:(expr,node,opts)=>{
    calls.push([expr,JSON.parse(JSON.stringify(opts))]);node.textContent='rendered';
  }};
  try{
    const rendered=run('formattedText(markdownFixture)');
    assert.equal(descendants(rendered,'h1').length,1);
    assert.equal(descendants(rendered,'h6').length,1);
    assert.equal(descendants(rendered,'ul').length,1);
    assert.equal(descendants(rendered,'ol').length,1);
    assert.equal(descendants(rendered,'blockquote').length,1);
    assert.equal(descendants(rendered,'table').length,1);
    assert.equal(descendants(rendered,'strong').length,1);
    assert.equal(descendants(rendered,'em').length,1);
    assert.deepEqual(descendants(rendered,'code').map(c=>c.textContent),['const value = "$z$"; <script>alert(1)</script>','$x$ <iframe>']);
    for(const tag of ['script','img','svg','iframe'])assert.equal(descendants(rendered,tag).length,0);
    assert.match(rendered.text(),/\$100 and \$200/);
    assert.match(rendered.text(),/<img src=x onerror=alert\(1\)>/);
    assert.deepEqual(calls.map(c=>[c[0].trim(),c[1].displayMode]),[
      ['1',false],['x^2',false],['\\begin{aligned}\na &= b \\\\\nc &= d\n\\end{aligned}',true],
      ['\\begin{cases}x&x>0\\end{cases}',true],['\\begin{aligned}a&=b\\end{aligned}',true],['y',false]
    ]);
    for(const [,opts] of calls)assert.deepEqual(opts,{displayMode:opts.displayMode,throwOnError:false,trust:false,strict:false});
    delete context.window.katex;
    const fallback=run('formattedText(markdownFixture)');
    assert.equal(descendants(fallback,'span').filter(s=>s.className==='math-fallback').length,6);
    assert.match(fallback.text(),/\$x\^2\$/);
  }finally{delete context.window.katex;delete context.markdownFixture;}
});
test('local LLM model badges use minimum cards, ready priority, actual GPU counts and raw toggle',async()=>{
  run("state.llmCatalog={models:[{id:'missing',gpus_required:7,ready:false,runnable:false},{id:'blocked',gpus_required:3,ready:true,runnable:false},{id:'ready',repo:'L'+20,gpus_required:1,ready:true,runnable:true}]};llm.model='missing'");
  const controls=run('llmControls(llm)');
  assert.equal(run('llm.model'),'ready');
  assert.match(controls.text(),/至少 7 卡 · 自动多卡并行/);
  assert.match(controls.text(),/下载中 \/ 未下载/);
  assert.match(controls.text(),/可用卡数不足/);
  assert.match(controls.text(),/单卡起步 · 多卡自动加速/);
  assert.match(controls.text(),/已就绪/);
  assert.doesNotMatch(controls.text(),new RegExp('L'+'20','i'));
  const result=run("({localId:'fixture',kind:'llm',engineTag:'llm',status:'completed',jobId:'job',result:{text:'# Rendered $x$',gpus:[0,1,2,3,4,5,6,7]}})");
  context.resultFixture=result;
  run('showJob(resultFixture)');
  const modal=byId('dialog'),find=(node,label)=>node.textContent===label?node:node.children.map(c=>find(c,label)).find(Boolean);
  assert.match(modal.text(),/并行 8 卡/);
  assert.ok(descendants(modal,'h1').length);
  await find(modal,'查看原始文本').listeners.click();
  assert.ok(descendants(modal,'pre').some(n=>n.textContent==='# Rendered $x$'));
  await find(modal,'渲染视图').listeners.click();
  assert.ok(descendants(modal,'h1').length);
  run('state.jobs=[resultFixture];filter="all"');
  assert.match(run('historyView().text()'),/并行 8 卡/);
  run('state.jobs=[];closeDialog()');
  delete context.resultFixture;
});

const pointer=(target,clientX=5,clientY=50)=>({target,clientX,clientY,pointerId:1});
function backdropClick(d,down=pointer(d),up=down){
  d.listeners.pointerdown(down);
  d.listeners.click(up);
}

test('dialog rejects surface, selection, border and cancelled clicks; cleans up once on backdrop',()=>{
  const d=byId('dialog');
  d.getBoundingClientRect=()=>({left:10,right:90,top:10,bottom:90,width:80,height:80});
  let calls=0;
  context.cleanupSpy=()=>calls++;
  try{
    for(const [x,y] of [[5,50],[95,50],[50,5],[50,95]]){
      run("openDialog('Title',el('div'),cleanupSpy); enableBackdropDismiss($('dialog'),cleanupSpy)");
      const surface=findClass(d,'dialog-surface');
      assert.ok(surface);
      const before=calls;
      backdropClick(d,pointer(surface,50,50));
      backdropClick(d,pointer(surface,50,50),pointer(d));
      backdropClick(d,pointer(d,50,50));
      backdropClick(d,pointer(d,90,50));
      d.listeners.pointerdown(pointer(d));d.listeners.pointercancel();d.listeners.click(pointer(d));
      assert.ok(d.open);
      backdropClick(d,pointer(d,x,y));
      assert.equal(d.open,false);
      assert.equal(calls,before+1);
    }
  }finally{run('closeDialog()');delete context.cleanupSpy;delete d.getBoundingClientRect;}
});

test('live job refresh retains dialog surface and clears viewed job on dismissal',()=>{
  context.liveJob={localId:'live',status:'running',prompt:'input',result:{}};
  try{
    run('showJob(liveJob);showJob(liveJob,true)');
    const d=byId('dialog');
    assert.ok(findClass(d,'dialog-surface'));
    assert.equal(run('viewedJob'),'live');
    backdropClick(d);
    assert.equal(d.open,false);
    assert.equal(run('viewedJob'),null);
  }finally{run('closeDialog()');delete context.liveJob;}
});

test('gallery dismisses only on backdrop or an unzoomed blank tap, not image or pan',()=>{
  const d=byId('gallery'),open=()=>run("gallery([{url:'picture.png'}])");
  open();
  assert.ok(findClass(d,'gallery-surface'));
  backdropClick(d);
  assert.equal(d.open,false);
  open();
  const v=findClass(d,'viewport');
  v.onpointerdown(pointer(v.querySelector('img')));v.onpointerup(pointer(v));
  v.onpointerdown(pointer(v));v.onpointerup(pointer(v,11));
  v.onpointerdown(pointer(v));v.onpointermove(pointer(v,25));v.onpointerup(pointer(v));
  v.onwheel({preventDefault(){},deltaY:-100});
  v.onpointerdown(pointer(v));v.onpointerup(pointer(v));
  assert.ok(d.open);
  v.onwheel({preventDefault(){},deltaY:100});
  v.onpointerdown(pointer(v));v.onpointerup(pointer(v,8));
  assert.equal(d.open,false);
});

test('numeric inline formulas reach KaTeX but price comparisons stay literal',()=>{
  const calls=[];
  context.window.katex={render(expr,node,opts){assert.equal(opts.trust,false);calls.push(expr);}};
  try{
    const expressions=['2 \\times 3 \\times 4 \\times \\cdots \\times 101 = 101!','1 + 2 = 3','2 (x + 1)','101! - 1'];
    for(const expr of expressions){
      context.fixture='$'+expr+'$';
      run('formattedText(fixture)');
    }
    for(const price of ['$100 and $200','$100 到 $200','$5.99 for $x$']){
      context.fixture=price;
      assert.equal(run('formattedText(fixture)').text().trim(),price);
    }
    assert.deepEqual(calls,expressions);
  }finally{delete context.fixture;delete context.window.katex;}
});

// The actual composer event handlers, not just slot declarations, share the compact layout.
function matchingNodes(node, predicate) {
  return [...(predicate(node)?[node]:[]),...node.children.flatMap(c=>matchingNodes(c,predicate))];
}
const cls=(node,name)=>matchingNodes(node,n=>(n.className||'').split(/\s+/).includes(name));
const caption=(node,name)=>matchingNodes(node,n=>n.textContent===name);
const fixtureAsset=(name,mime='image/png')=>({name,mime,size:864256,url:'/fixture/'+name});

test('director and script casts import images directly; unified library is available in every mode',async()=>{
  const old=run('fileToAsset'),oldCast=run('director.cast'),oldTarget=run('script.target');
  context.fileToAsset=async file=>fixtureAsset(file.name);
  const picker=root=>matchingNodes(root,n=>n.type==='file'&&n.multiple)[0];
  try{
    run('director.cast=[];page="workflows";workflowTab="director";render()');
    const root=byId('workspace');
    assert.doesNotMatch(run('directorView().text()'),/从角色素材库选择|小朋友模式/);
    assert.match(run('directorView().text()'),/从素材库选角色 \/ 图片/);
    let pick=picker(root);
    assert.ok(pick);
    pick.files=[{name:' 小鹿.png'},{name:'Captain.v2.JPG'},{name:'image.png'}];
    await pick.onchange();
    assert.deepEqual(Array.from(run('director.cast.map(c=>c.name)')),['小鹿','Captain.v2','角色 3']);
    const direct=()=>cls(root,'drop-compact').find(box=>picker(box));
    await direct().onpaste({clipboardData:{files:[{name:'blob.jpg',type:'image/jpeg'}]},preventDefault(){}});
    await direct().ondrop({dataTransfer:{files:Array.from({length:8},(_,i)=>({name:'角色'+i+'.png'}))},preventDefault(){}});
    assert.equal(run('director.cast.length'),8);
    assert.equal(run('director.cast[3].name'),'角色 4');
    assert.equal(caption(direct(),'批量导入角色图片')[0].disabled,true);
    const first=cls(root,'cast')[0].children[0];
    const name=matchingNodes(first,n=>n.type==='text')[0];
    name.value='改名';name.listeners.input();
    const replacement=matchingNodes(first,n=>n.type==='file')[0];
    assert.equal(replacement.multiple,false);
    replacement.files=[{name:'new.png'}];await replacement.onchange();
    assert.equal(run('director.cast[0].name'),'改名');
    assert.equal(run('director.cast[0].image.name'),'new.png');
    assert.equal(caption(first,'替换图片').length,1);
    assert.doesNotMatch(run('script.target="director";scriptView().text()'),/从角色素材库选择/);
    assert.match(run('scriptView().text()'),/从素材库选角色 \/ 图片/);
    assert.ok(picker(run('scriptView()')));
    assert.match(run('script.target="kids";scriptView().text()'),/从角色素材库选择/);
    assert.match(run('kidsStory().text()'),/从角色素材库选择/);
    assert.ok(picker(run('codexView()')));
    assert.equal(run('defaultCharacterName(".png",5)'),'角色 5');
    assert.equal(run('defaultCharacterName("  ",6)'),'角色 6');
    assert.equal(run('defaultCharacterName("  场景.v2.webp  ",7)'),'场景.v2');
  }finally{
    context.fileToAsset=old;context.oldDirectorCast=oldCast;context.oldScriptTarget=oldTarget;
    run('director.cast=oldDirectorCast;script.target=oldScriptTarget');delete context.oldDirectorCast;delete context.oldScriptTarget;
  }
});

test('named media slot batch picks respect clicked-first order, occupied slots and overflow',async()=>{
  const old=run('fileToAsset');
  context.fileToAsset=async file=>fixtureAsset(file.name);
  try{
    for(const [task,profile,keys] of [['first_last','h3',['first','last']],['multi_image','flux',['actor','partner']],['reference_video','depth',['actor','partner','scene','depth']]]){
      run(`page='create';engine='media';mediaTask='${task}';draft(mediaTask).profile='${profile}';draft(mediaTask).slots={};draft(mediaTask).consent=true;render();`);
      const boxes=()=>cls(byId('workspace'),'slot-grid')[0].children;
      const pick=boxes().at(-1).querySelector('input');
      assert.equal(pick.multiple,true);
      pick.files=Array.from({length:keys.length+2},(_,i)=>({name:'p'+i+'.png'}));
      await pick.onchange();
      assert.deepEqual(Array.from(run(`[${keys.map(k=>`draft(mediaTask).slots.${k}.name`).join(',')}]`)),
        [...keys.slice(1).map((_,i)=>'p'+(i+1)+'.png'),'p0.png']);
      assert.equal(run('draft(mediaTask).consent'),false);
      await boxes()[0].ondrop({dataTransfer:{files:[{name:'replacement.png'},{name:'extra.png'}]},preventDefault(){}});
      assert.equal(run(`draft(mediaTask).slots.${keys[0]}.name`),'replacement.png');
      assert.equal(run(`draft(mediaTask).slots.${keys.at(-1)}.name`),'p0.png');
      run(`delete draft(mediaTask).slots.${keys.at(-1)};render()`);
      let replace=boxes()[0].querySelector('input');replace.files=[{name:'one.png'},{name:'two.png'}];await replace.onchange();
      assert.equal(run(`draft(mediaTask).slots.${keys[0]}.name`),'one.png');
      assert.equal(run(`draft(mediaTask).slots.${keys.at(-1)}.name`),'two.png');
      run('draft(mediaTask).slots={}');
    }
    run('mediaTask="video.studio";draft(mediaTask).mode="wan_refine";draft(mediaTask).slots={};render()');
    const actor=cls(byId('workspace'),'drop-compact').find(box=>caption(box,'人物 / 全身参考图').length);
    const pick=actor.querySelector('input');assert.equal(pick.multiple,true);
    pick.files=[{name:'actor.jpg'},{name:'face1.jpg'},{name:'face2.jpg'}];await pick.onchange();
    assert.deepEqual(Array.from(run('["actor","ref0","ref1"].map(k=>draft(mediaTask).slots[k].name)')),['actor.jpg','face1.jpg','face2.jpg']);
    run('draft(mediaTask).slots={}');
  }finally{context.fileToAsset=old;}
});

test('character library import queues multiple editable images and submits all in one action',async()=>{
  const old=run('fileToAsset'),oldFetch=context.fetch,oldReader=context.FileReader,calls=[];
  context.fileToAsset=async file=>({...fixtureAsset(file.name),blob:new Blob(['image'],{type:'image/png'})});
  context.FileReader=class{readAsDataURL(){this.result='data:image/png;base64,aW1hZ2U=';this.onload();}};
  context.fetch=async(url,options)=>{if(url==='/api/characters/items')calls.push(JSON.parse(options.body));return oldFetch(url,options);};
  try{
    run('characterUpload("测试 IP")');
    const dialog=byId('dialog'),box=()=>cls(dialog,'drop-compact')[0];
    const pick=box().querySelector('input');
    assert.equal(pick.multiple,true);
    pick.files=[{name:'Hero.png'},{name:' 小兔.jpg'},{name:'blob.png'}];await pick.onchange();
    await box().ondrop({dataTransfer:{files:[{name:'Friend.webp'}]},preventDefault(){}});
    const names=matchingNodes(dialog,n=>n.type==='text');
    assert.deepEqual(names.map(n=>n.value),['Hero','小兔','角色 3','Friend']);
    names[0].value='主角';names[0].listeners.input();
    const description=matchingNodes(dialog,n=>n.tagName==='textarea')[0];
    description.value='蓝色衣服';description.listeners.input();
    caption(dialog,'移除')[2].listeners.click();
    const submit=caption(dialog,'批量收录角色 (3 张)')[0];assert.ok(submit);
    await submit.listeners.click();
    assert.deepEqual(calls.map(c=>[c.group,c.name]),[['测试 IP','主角'],['测试 IP','小兔'],['测试 IP','Friend']]);
    assert.equal(calls[0].prompt,'蓝色衣服');
    assert.equal(dialog.open,false);
  }finally{context.fileToAsset=old;context.fetch=oldFetch;context.FileReader=oldReader;run('closeDialog()');}
});

test('camera capture auto-names cast and resumes the library batch queue after closing the camera',async()=>{
  const old=run('imagePrepared'),create=context.document.createElement,oldCast=run('director.cast');
  context.imagePrepared=async blob=>blob;
  context.queueMicrotask=queueMicrotask;
  let stops=0;
  context.navigator.mediaDevices={getUserMedia:async()=>({getTracks:()=>[{stop(){stops++;}}]})};
  context.document.createElement=tag=>{
    const node=create(tag);
    if(tag==='video'){node.play=async()=>{};node.videoWidth=320;node.videoHeight=240;}
    if(tag==='canvas'){node.getContext=()=>({drawImage(){}});node.toBlob=callback=>callback(new Blob(['photo'],{type:'image/jpeg'}));}
    return node;
  };
  try{
    run('director.cast=[];page="workflows";workflowTab="director";render()');
    await caption(byId('workspace'),'相机拍照')[0].listeners.click();
    await caption(byId('dialog'),'拍照并使用')[0].listeners.click();
    assert.equal(run('director.cast[0].name'),'角色 1');
    assert.equal(byId('dialog').open,false);
    run('characterUpload("Camera IP")');
    await caption(byId('dialog'),'相机拍照')[0].listeners.click();
    await caption(byId('dialog'),'拍照并使用')[0].listeners.click();
    await Promise.resolve();
    assert.equal(byId('dialog').open,true);
    assert.equal(matchingNodes(byId('dialog'),n=>n.type==='text')[0].value,'角色 1');
    assert.equal(caption(byId('dialog'),'批量收录角色 (1 张)').length,1);
    await caption(byId('dialog'),'相机拍照')[0].listeners.click();
    run('closeDialog()');await Promise.resolve();
    assert.equal(caption(byId('dialog'),'批量收录角色 (1 张)').length,1);
    assert.equal(stops,3);
  }finally{
    run('closeDialog()');context.imagePrepared=old;context.document.createElement=create;
    context.oldDirectorCast=oldCast;run('director.cast=oldDirectorCast');delete context.oldDirectorCast;
    delete context.navigator.mediaDevices;delete context.queueMicrotask;
  }
});

test('Studio and multi-image video have one reference dropzone with bounded batch pick, paste and compact removal',async()=>{
  const old=run('fileToAsset'),converted=[];
  context.fixtureFileToAsset=async(file,kind,prepare)=>{converted.push([file.name,kind,prepare]);return fixtureAsset(file.name);};
  run('fileToAsset=fixtureFileToAsset');
  try {
    for(const [task,max,prepare] of [['video.studio',5,8000000],['reference_video',6,3000000]]){
      run(`page='create';engine='media';mediaTask='${task}';draft(mediaTask).mode='swap';draft(mediaTask).profile='h3';draft(mediaTask).slots={};draft(mediaTask).consent=true;render();`);
      const root=byId('workspace'),refBox=()=>cls(root,'drop-compact').find(box=>caption(box,'参考图').length);
      assert.equal(cls(root,'drop-compact').length,task==='video.studio'?2:1);
      assert.equal(cls(root,'media-thumb-grid').length,0);
      let pick=matchingNodes(refBox(),n=>n.tagName==='input'&&n.type==='file')[0];
      assert.equal(pick.multiple,true);
      pick.files=[{name:'a.png'},{name:'b.png'},{name:'c.png'}];
      await pick.onchange();
      assert.equal(cls(root,'media-thumb-grid').length,1);
      assert.equal(cls(root,'media-thumb').length,3);
      assert.match(refBox().text(),new RegExp('3 / '+max));
      assert.deepEqual(converted.slice(-3).map(v=>v.slice(1)),Array(3).fill(['image',prepare]));
      assert.equal(run('draft(mediaTask).consent'),false);
      run('draft(mediaTask).consent=true');
      const remove=cls(root,'thumb-remove')[1];
      assert.equal(remove.attributes['aria-label'],'移除参考图 2');
      await remove.listeners.click();
      assert.equal(run('draft(mediaTask).slots.ref1.name'),'c.png');
      assert.equal(run('draft(mediaTask).slots.ref2'),undefined);
      assert.equal(run('draft(mediaTask).consent'),false);
      let stopped=false;
      await refBox().onpaste({clipboardData:{files:[{name:'pasted.png',type:'image/png'}]},preventDefault(){stopped=true;}});
      assert.equal(stopped,true);
      await refBox().ondrop({dataTransfer:{files:Array.from({length:10},(_,i)=>({name:'drop'+i+'.png'}))},preventDefault(){}});
      assert.equal(cls(root,'media-thumb').length,max);
      assert.deepEqual(Array.from(run('Object.keys(draft(mediaTask).slots)')),Array.from({length:max},(_,i)=>'ref'+i));
      assert.equal(caption(refBox(),'添加图片')[0].disabled,true);
      assert.equal(caption(refBox(),'相机拍照')[0].disabled,true);
      assert.deepEqual(cls(root,'thumb-index').map(n=>n.textContent),Array.from({length:max},(_,i)=>'#'+(i+1)));
      await cls(root,'thumb-open')[1].listeners.click();
      assert.equal(byId('gallery').open,true);
      assert.equal(matchingNodes(byId('gallery'),n=>n.tagName==='img')[0].src,'/fixture/c.png');
      byId('gallery').close();
    }
  } finally {context.fileToAsset=old;delete context.fixtureFileToAsset;run('draft("video.studio").slots={};draft("reference_video").slots={};');}
});

test('Studio video and named paired slots render compact horizontal and grid cards',()=>{
  context.videoFixture=fixtureAsset('source.mp4','video/mp4');
  context.imageFixture=fixtureAsset('portrait.png');
  try {
    const box=run('draft("video.studio").mode="refine";draft("video.studio").slots={video:videoFixture};mediaSlots("video.studio",draft("video.studio"))');
    const video=cls(box,'video-slot-card')[0],horizontal=cls(video,'media-horizontal')[0];
    assert.ok(horizontal);
    const player=matchingNodes(horizontal,n=>n.tagName==='video')[0];
    assert.equal(player.controls,true);
    const controls=cls(horizontal,'actions')[0];
    for(const name of ['裁剪 / 压缩','替换','相机录像','移除'])assert.equal(caption(controls,name).length,1,name);
    assert.equal(cls(video,'inline-extract-input').length,1);
    assert.equal(caption(video,'提取').length,1);
    player.videoWidth=624;player.videoHeight=832;player.duration=39.6;player.onloadedmetadata();
    assert.equal(cls(horizontal,'warn').length,0);
    assert.match(horizontal.text(),/624×832 · 39.6 秒/);
    for(const [task,profile,slots] of [['first_last','h3',['first','last']],['multi_image','flux',['actor','partner']],['reference_video','depth',['actor','partner','scene','depth']]]){
      const paired=run(`mediaSlots('${task}',{profile:'${profile}',slots:{${slots.map(k=>k+':imageFixture').join(',')}}})`);
      assert.equal(cls(paired,'slot-grid').length,1);
      assert.equal(cls(paired,'slot-grid')[0].children.length,slots.length);
      assert.equal(cls(paired,'single-thumb').length,slots.length);
      assert.equal(cls(paired,'media-horizontal').length,slots.length);
      assert.equal(cls(paired,'actions').length,slots.length);
    }
  } finally {delete context.videoFixture;delete context.imageFixture;run('draft("video.studio").slots={};');}
});

test('streaming Studio accepts long clips and the new combined upload budget',async()=>{
  const create=context.document.createElement, oldURL=context.URL, oldReader=context.FileReader;
  const oldCatalog=run('state.mediaCatalog');
  const mib=1048576;
  let duration=40;
  context.URL={createObjectURL:()=> 'blob:fixture',revokeObjectURL(){}};
  context.FileReader=class {readAsDataURL(){this.result='data:video/mp4;base64,AA==';this.onload();}};
  context.document.createElement=tag=>{
    const node=create(tag);
    if(tag==='video'){
      node.videoWidth=624;node.videoHeight=832;node.duration=duration;
      node.removeAttribute=()=>{};
      Object.defineProperty(node,'src',{set(){node.onloadedmetadata?.();}});
    }
    return node;
  };
  context.slotsFixture={video:{blob:{type:'video/mp4',size:90*mib}},audio_source:{blob:{type:'audio/wav',size:2*mib}}};
  try{
    run('state.mediaCatalog=null');
    for(const mode of ['swap','refine','upscale']){
      duration=40;
      assert.equal((await run(`mediaFiles(slotsFixture,'${mode}')`)).video.mime,'video/mp4');
      duration=180;
      await run(`mediaFiles(slotsFixture,'${mode}')`);
      duration=300;
      await run(`mediaFiles(slotsFixture,'${mode}')`);
      duration=300.01;
      await assert.rejects(run(`mediaFiles(slotsFixture,'${mode}')`),/裁剪/);
    }
    duration=20;
    await run("mediaFiles(slotsFixture,'wan_refine')");
    duration=20.01;
    await assert.rejects(run("mediaFiles(slotsFixture,'wan_refine')"),/裁剪/);
    await assert.rejects(run('mediaFiles(slotsFixture)'),/裁剪/);
    duration=40;
    context.slotsFixture.audio_source.blob.size++;
    await assert.rejects(run("mediaFiles(slotsFixture,'swap')"),/过大/);
    context.slotsFixture.audio_source.blob.size--;
    const audio=context.slotsFixture.audio_source;
    delete context.slotsFixture.audio_source;
    context.slotsFixture.video.blob.size=92*mib;
    await run("mediaFiles(slotsFixture,'swap')");
    context.slotsFixture.video.blob.size++;
    await assert.rejects(run("mediaFiles(slotsFixture,'swap')"),/过大/);
    context.slotsFixture.video.blob.size=90*mib;
    context.slotsFixture.audio_source=audio;
    run('state.mediaCatalog={limits:{studio_max_seconds:120,max_body_bytes:64*1048576}}');
    assert.equal(run("videoLimits('swap').maxDuration"),120);
    await assert.rejects(run("mediaFiles(slotsFixture,'swap')"),/过大/);
    duration=121;
    await assert.rejects(run("mediaFiles(slotsFixture,'swap')"),/裁剪/);
  }finally{
    context.document.createElement=create;context.URL=oldURL;context.FileReader=oldReader;
    context.catalogFixture=oldCatalog;run('state.mediaCatalog=catalogFixture');
    delete context.catalogFixture;delete context.slotsFixture;
  }
});

test('standalone video upscale uses long limits for metadata preview, trim and submission',async()=>{
  const old={create:context.document.createElement,url:context.URL,reader:context.FileReader,api:run('api'),catalog:run('state.mediaCatalog')};
  const calls=[];
  context.upscaleApi=async(route,body)=>{calls.push({route,body:plain(body)});return {status:'queued'};};
  context.URL={createObjectURL:()=> 'blob:upscale',revokeObjectURL(){}};
  context.FileReader=class {readAsDataURL(){this.result='data:video/mp4;base64,AA==';this.onload();}};
  let duration=180;
  context.document.createElement=tag=>{
    const node=old.create(tag);
    if(tag==='video'){
      node.videoWidth=1920;node.videoHeight=1080;node.duration=duration;
      node.removeAttribute=()=>{};
      Object.defineProperty(node,'src',{set(){node.onloadedmetadata?.();}});
    }
    return node;
  };
  context.upscaleFixture={name:'video.mp4',mime:'video/mp4',url:'blob:upscale',blob:{type:'video/mp4',size:1024}};
  try{
    run('api=upscaleApi;state.mediaCatalog=null');
    assert.deepEqual(plain(run('videoLimits(videoLimitMode("video_upscale",{}))')),
      {maxDuration:300,maxFrames:9000,maxPixels:2073600,maxEdge:2048});
    assert.equal(run('videoLimits(videoLimitMode("extend_video",{mode:"upscale"})).maxFrames'),250);
    const pane=run('mediaSlots("video_upscale",{profile:"restore",slots:{video:upscaleFixture}})');
    const player=matchingNodes(pane,n=>n.tagName==='video')[0];
    player.onloadedmetadata();
    assert.match(pane.text(),/180.0 秒/);assert.doesNotMatch(pane.text(),/需裁剪/);
    await caption(pane,'裁剪 / 压缩')[0].listeners.click();
    const dialog=byId('dialog'),preview=matchingNodes(dialog,n=>n.tagName==='video')[0];
    preview.onloadedmetadata();
    assert.equal(matchingNodes(dialog,n=>n.tagName==='label'&&n.text().includes('结束（秒）'))[0].querySelector('input').value,180);
    await caption(dialog,'裁剪并使用')[0].listeners.click();
    assert.equal(calls.at(-1).body.studioMode,'upscale');
    run('closeDialog()');
    for(const mode of ['restore','alternate','fast']){
      await run(`submitMedia("video_upscale",{profile:"${mode}",slots:{video:upscaleFixture}})`);
      assert.equal(calls.at(-1).body.job.profile,mode);
      assert.equal(calls.at(-1).body.job.capability,'video_upscale');
    }
    run('state.mediaCatalog={limits:{studio_max_seconds:120}}');
    await assert.rejects(run('submitMedia("video_upscale",{profile:"restore",slots:{video:upscaleFixture}})'),/裁剪/);
    duration=100;
    await run('submitMedia("video_upscale",{profile:"restore",slots:{video:upscaleFixture}})');
  }finally{
    context.document.createElement=old.create;context.URL=old.url;context.FileReader=old.reader;
    context.upscaleOld=old;run('closeDialog();api=upscaleOld.api;state.mediaCatalog=upscaleOld.catalog');
    delete context.upscaleOld;delete context.upscaleApi;delete context.upscaleFixture;
  }
});

test('trim dialog starts with the full 39.6-second Studio clip except Wan',()=>{
  const oldCatalog=run('state.mediaCatalog');
  context.trimFixture=fixtureAsset('video.mp4','video/mp4');
  try{
    run('state.mediaCatalog=null');
    for(const [mode,expected] of [['swap',39.6],['refine',39.6],['upscale',39.6],['wan_refine',20],[null,250/24]]){
      run(`trimDialog(trimFixture,${JSON.stringify(mode)},()=>{})`);
      const dialog=byId('dialog'),player=matchingNodes(dialog,n=>n.tagName==='video')[0];
      player.duration=39.6;player.videoWidth=624;player.videoHeight=832;player.onloadedmetadata();
      const end=matchingNodes(dialog,n=>n.tagName==='label'&&n.text().includes('结束（秒）'))[0];
      assert.equal(end.querySelector('input').value,expected);
      run('closeDialog()');
    }
  }finally{
    run('closeDialog()');context.catalogFixture=oldCatalog;run('state.mediaCatalog=catalogFixture');
    delete context.trimFixture;delete context.catalogFixture;
  }
});

test('Codex and multi-image results reuse compact thumbnail grid and preserve image actions',()=>{
  context.imageFixtures=[fixtureAsset('a.png'),fixtureAsset('b.png')];
  try {
    const codex=run('codex.images=imageFixtures;codexView()');
    assert.equal(cls(codex,'media-thumb-grid').length,1);
    assert.equal(cls(codex,'media-thumb').length,2);
    run('showJob({localId:"grid-fixture",status:"completed",artifacts:imageFixtures.map(a=>({...a,kind:"image",filename:a.name}))})');
    const dialog=byId('dialog');
    const grid=cls(dialog,'media-thumb-grid');
    assert.equal(grid.length,1);
    assert.equal(cls(grid[0],'media-thumb').length,2);
    for(const name of ['下载','送去超清','转图生视频','转图生图','☆ 收藏到素材库'])assert.equal(caption(grid[0],name).length,2,name);
  } finally {run('codex.images=[];closeDialog();');delete context.imageFixtures;}
});

test('semantic progress and retry controls appear in history and result for all states',()=>{
  const nodes=(node)=>[node,...node.children.flatMap(nodes)];
  for(const [status,initial] of Object.entries({submitting:12,uploading:0,downloading:0,queued:22,running:30,upscaling:86,completed:100,failed:100,cancelled:100,needs_input:70})){
    const job={localId:'x',jobId:'x',kind:'codex',engineTag:'codex',created:Date.now(),status,canRetry:true,result:{},references:[],artifacts:[]};
    context.testJob=job;
    const history=run("state.jobs=[testJob];filter='all';historyView()");
    assert.ok(nodes(history).some(n=>n.className==='card job status-'+status));
    assert.ok(nodes(history).some(n=>n.className?.includes('job-progress status-'+status)));
    run('showJob(testJob)');
    assert.ok(nodes(byId('dialog')).some(n=>n.className?.includes('job-progress status-'+status)));
    const retry=status==='failed'||status==='cancelled';
    for(const surface of [history,byId('dialog')])assert.equal(nodes(surface).some(n=>n.tagName==='button'&&n.textContent==='重试'),retry);
    assert.equal(run('statusProgress(testJob.status,0)'),initial);
  }
  assert.ok(run("statusProgress('running',90000)>30 && statusProgress('running',90000)<84"));
  assert.ok(run("statusProgress('upscaling',45000)>86 && statusProgress('upscaling',45000)<96"));
  run('closeDialog();state.jobs=[]');
});

test('byte progress is accurate, updates in-place, and uses fast transfer polling',()=>{
  const job={localId:'byte-fixture',status:'uploading',transferBytes:5.2*1048576,transferTotal:14.1*1048576,created:Date.now()};
  context.testJob=job;
  const block=run('state.jobs=[testJob];jobProgress(testJob)');
  assert.match(block.text(),/上传中 · 5.2 \/ 14.1 MiB · 37%/);
  assert.equal(run("statusProgress('uploading',999999,37,100)"),37);
  assert.equal(run("statusProgress('downloading',0,43,100)"),43);
  assert.equal(run("statusProgress('uploading',0,150,100)"),100);
  assert.equal(run("statusProgress('downloading',0,10,0)"),0);
  run('state.jobs=[{...testJob,transferBytes:14.1*1048576}];tickProgress()');
  assert.match(block.text(),/100%/);
  const downloading=run("state.jobs=[{...testJob,status:'downloading',transferBytes:4.8*1048576,transferTotal:11.2*1048576}];jobProgress(state.jobs[0])");
  assert.match(downloading.text(),/下载作品 · 4.8 \/ 11.2 MiB · 43%/);
  const waiting=run("state.jobs=[{...testJob,status:'downloading',stage:'排队下载结果',transferBytes:0}];jobProgress(state.jobs[0])");
  assert.match(waiting.text(),/排队下载结果 · 0.0 \/ 14.1 MiB · 0%/);
  assert.equal(run("pollInterval('uploading')"),350);
  assert.equal(run("pollInterval('downloading')"),350);
  assert.equal(run("pollInterval('queued')"),2000);
  run('state.jobs=[]');
});

test('real progress wins over elapsed time but never over bytes or terminal state',()=>{
  assert.equal(run("statusProgress('upscaling',999999,0,0,{percent:48.1,current:6,total:8})"),48.1);
  assert.equal(run("statusProgress('running',0,0,0,{current:6,total:8})"),75);
  assert.equal(run("statusProgress('running',0,0,0,{percent:200,current:10,total:8})"),100);
  assert.equal(run("statusProgress('queued',0,0,0,{percent:0})"),0);
  assert.equal(run("statusProgress('uploading',0,37,100,{percent:48.1})"),37);
  assert.equal(run("statusProgress('downloading',0,43,100,{percent:48.1})"),43);
  assert.equal(run("statusProgress('completed',0,0,0,{percent:48.1})"),100);
  for(const p of ['{percent:NaN}','{percent:Infinity}','{percent:"50"}','{current:6,total:0}','null'])
    assert.equal(run("statusProgress('running',90000,0,0,"+p+")"),run("statusProgress('running',90000)"));
});

test('rich progress summary matches Android for seconds, units, substeps, queue and GPUs',()=>{
  context.liveSample={label:'2× SPAN 超清',phase:'upscaling',percent:48.1,current:640,total:1331,unit:'frames',
    secondsDone:26.7,secondsTotal:55.5,gpus:[1,2,3,4,5,6,7]};
  assert.equal(run("progressSummary({status:'upscaling',progress:liveSample})"),
    '2× SPAN 超清 · 26.7s / 55.5s（640 / 1331 帧）· 48% · 并行 7 卡');
  assert.equal(run("progressSummary({status:'upscaling',progress:{...liveSample,step:5,steps:8}})"),
    '2× SPAN 超清 · 26.7s / 55.5s（640 / 1331 帧）· 步数 5/8 · 48% · 并行 7 卡');
  for(const [unit,suffix] of Object.entries({images:'张',items:'项',chunks:'段',segments:'段',shots:'镜',steps:'步'})){
    context.liveSample={label:'提升画质',unit,current:2,total:4,gpus:[1],...(unit==='steps'?{step:2,steps:4}:{})};
    assert.equal(run("progressSummary({status:'running',progress:liveSample})"),'提升画质 · 2 / 4 '+suffix+' · 50%');
  }
  assert.equal(run("progressSummary({status:'queued',progress:{phase:'queued',queuePosition:2}})"),'排队中 · 第 2 位');
  assert.equal(run("progressSummary({status:'running',progress:{label:'正在采样',unit:'steps',current:6,total:8,percent:75}})"),'正在采样 · 6 / 8 步 · 75%');
  assert.equal(run("progressSummary({status:'running',progress:{secondsDone:2.15,secondsTotal:3.25}})"),'2.1s / 3.3s');
  for(const status of ['completed','failed','cancelled','uploading','downloading'])
    assert.equal(run("progressSummary({status:"+JSON.stringify(status)+",progress:{percent:50}})"),'');
  assert.equal(run("progressSummary({status:'running',progress:{current:3,total:0}})"),'');
  delete context.liveSample;
});

test('polling granular metrics and ticking elapsed time update existing history and result nodes without redraw',async()=>{
  const old={state:run('state'),page:run('page'),filter:run('filter'),api:run('api'),now:run('Date.now')};
  context.liveOld=old;
  const job={localId:'live-metrics',kind:'media',engineTag:'media',created:Date.now()-59000,status:'running',
    stage:'正在处理',result:{},artifacts:[],references:[],progress:{label:'正在采样',percent:25,current:2,total:8,unit:'steps'}};
  context.liveJob=job;
  context.liveNow=job.created+59000;
  context.livePoll=async()=>({...job,progress:{...job.progress,percent:75,current:6}});
  const find=(n,cls)=>n.className===cls?n:n.children.map(c=>find(c,cls)).find(Boolean);
  try{
    run("Date.now=()=>liveNow;state={...state,jobs:[liveJob]};page='history';filter='all';api=livePoll;render();showJob(liveJob)");
    const history=byId('workspace'),dialog=byId('dialog');
    const hm=find(history,'job-progress-meta'),dm=find(dialog,'job-progress-meta');
    const hf=find(history,'job-progress-fill'),df=find(dialog,'job-progress-fill');
    const surface=find(dialog,'dialog-surface');surface.scrollTop=123;
    assert.equal(hf.style.width,'25%');assert.equal(df.style.width,'25%');
    assert.equal(hm.textContent,'正在采样 · 2 / 8 步 · 25% · 已用时 59 秒');assert.equal(dm.textContent,hm.textContent);
    await run('pollAll()');
    assert.equal(find(history,'job-progress-meta'),hm);assert.equal(find(dialog,'job-progress-meta'),dm);
    assert.equal(find(history,'job-progress-fill'),hf);assert.equal(find(dialog,'job-progress-fill'),df);
    assert.equal(hm.textContent,'正在采样 · 6 / 8 步 · 75% · 已用时 59 秒');assert.equal(dm.textContent,hm.textContent);
    assert.equal(hf.style.width,'75%');assert.equal(df.style.width,'75%');assert.equal(find(dialog,'dialog-surface'),surface);assert.equal(surface.scrollTop,123);
    // No new poll: the timer itself must advance alongside the same real progress.
    context.liveNow+=1000;run('tickProgress()');
    assert.equal(hm.textContent,'正在采样 · 6 / 8 步 · 75% · 已用时 1 分 0 秒');assert.equal(dm.textContent,hm.textContent);
    assert.equal(find(history,'job-progress-meta'),hm);assert.equal(find(dialog,'job-progress-meta'),dm);
    assert.equal(hf.style.width,'75%');assert.equal(df.style.width,'75%');
    assert.equal(find(dialog,'dialog-surface'),surface);assert.equal(surface.scrollTop,123);
    run("state.jobs[0].progress={percent:48.1};tickProgress()");
    assert.equal(hf.style.width,'48.1%');assert.equal(df.style.width,'48.1%');
    context.livePoll=async()=>({...job,status:'upscaling',stage:'超清增强中',progress:{percent:60}});
    run("api=livePoll;pollDue.delete(liveJob.localId)");
    await run('pollAll()');
    assert.equal(find(dialog,'dialog-surface').scrollTop,123);
    assert.equal(find(dialog,'job-progress-fill').style.width,'60%');
  }finally{
    run("closeDialog();pollDue.delete(liveJob.localId);pollErrors.delete(liveJob.localId);state=liveOld.state;page=liveOld.page;filter=liveOld.filter;api=liveOld.api;Date.now=liveOld.now");
    for(const key of ['liveOld','liveJob','livePoll','liveNow'])delete context[key];
  }
});

test('progress timer coexists with real frames and queue position, preserving fallback and transfer labels',()=>{
  const oldState=run('state'),oldNow=run('Date.now');
  context.timerFixture={oldState,oldNow,now:64000,job:{localId:'timer-fixture',created:1000,status:'upscaling',stage:'正在处理',
    progress:{label:'2× SPAN 超清',current:640,total:1331,unit:'frames',secondsDone:26.7,secondsTotal:55.5,percent:48.1,gpus:[1,2,3]}}};
  try{
    run('Date.now=()=>timerFixture.now;state={...state,jobs:[timerFixture.job]}');
    const block=run('jobProgress(timerFixture.job)'),meta=block.children[0];
    assert.equal(meta.textContent,'2× SPAN 超清 · 26.7s / 55.5s（640 / 1331 帧）· 48% · 并行 3 卡 · 已用时 1 分 3 秒');
    run("state.jobs[0]={...timerFixture.job,status:'queued',progress:{queuePosition:2}};tickProgress()");
    assert.equal(meta.textContent,'排队中 · 第 2 位 · 已用时 1 分 3 秒');
    run("state.jobs[0]={...timerFixture.job,status:'running',progress:null};tickProgress()");
    assert.match(meta.textContent,/已用时 1 分 3 秒$/);
    run("state.jobs[0]={...timerFixture.job,status:'downloading',transferBytes:1048576,transferTotal:2097152};tickProgress()");
    assert.match(meta.textContent,/1.0 \/ 2.0 MiB · 50%$/);assert.doesNotMatch(meta.textContent,/已用时/);
    run("state.jobs[0]={...timerFixture.job,status:'completed',finished:65000};tickProgress()");
    assert.match(meta.textContent,/ · 用时 1 分 4 秒$/);assert.doesNotMatch(meta.textContent,/已用时|48%/);
  }finally{
    run('state=timerFixture.oldState;Date.now=timerFixture.oldNow');delete context.timerFixture;
  }
});

test('Studio errors translate to specific Chinese hints',()=>{
  const cases={REF_NO_FACE:'参考图未检测到清晰人脸',REF_MULTIPLE_FACES:'多张人脸',
    REF_OVERSIZE:'800 万像素',VIDEO_NO_FACE:'视频中未检测到可用人脸',
    VIDEO_LIMIT:'分辨率、帧数或时长',OUTPUT_LIMIT:'成片体积'};
  for(const [code,expected] of Object.entries(cases))assert.ok(run('describeError('+JSON.stringify(code)+')').includes(expected));
});

test('submission immediately reports loopback upload then opens the uploading job',async()=>{
  const oldFetch=context.fetch,oldScroll=context.window.scrollTo;
  context.window.scrollTo=()=>{};
  let accept;
  const incoming={localId:'upload-fixture',kind:'media',engineTag:'media',status:'uploading',
    transferBytes:0,transferTotal:100,created:Date.now(),artifacts:[],references:[],result:{}};
  context.fetch=(url)=>{
    if(url.endsWith('/media/submit'))return new Promise(resolve=>{accept=()=>resolve({ok:true,json:async()=>incoming});});
    return Promise.resolve({ok:true,json:async()=>incoming});
  };
  try{
    const pending=run("submitTask(()=>api('media/submit',{kind:'media'}))");
    assert.match(byId('toast').textContent,/正在传送到本机服务 45%/);
    accept();
    await pending;
    assert.equal(run('page'),'history');
    assert.equal(run('state.jobs[0].status'),'uploading');
    assert.match(byId('workspace').text(),/上传中/);
  }finally{
    context.fetch=oldFetch;context.window.scrollTo=oldScroll;
    run("state.jobs=[]");
  }
});

test('download failures prefer re-download on history and result without resubmitting',async()=>{
  const oldFetch=context.fetch, calls=[];
  const nodes=node=>[node,...node.children.flatMap(nodes)];
  const buttons=surface=>nodes(surface).filter(n=>n.tagName==='button');
  context.testJob={localId:'download-failed',kind:'studio',status:'failed',stage:'下载失败',canRetry:true,canRedownload:true,
    created:Date.now(),artifacts:[],references:[],result:{}};
  const next={...context.testJob,status:'downloading',canRetry:false,canRedownload:false,stage:'正在下载结果',transferBytes:0,transferTotal:100};
  context.fetch=async(url,options)=>{
    calls.push([url,options.method]);
    return {ok:true,json:async()=>next};
  };
  try{
    for(const modal of [false,true]){
      run("state.jobs=[testJob];page='history';filter='all';closeDialog()");
      const history=run('historyView()');
      run('showJob(testJob)');
      for(const surface of [history,byId('dialog')]){
        const download=buttons(surface).find(b=>b.textContent==='重新下载');
        const generate=buttons(surface).find(b=>b.textContent==='重新生成');
        assert.match(download.className,/\bprimary\b/);
        assert.doesNotMatch(generate.className,/\bprimary\b/);
      }
      await buttons(modal?byId('dialog'):history).find(b=>b.textContent==='重新下载').listeners.click();
      await new Promise(resolve=>setImmediate(resolve));
      assert.equal(run('state.jobs[0].status'),'downloading');
      assert.equal(run('state.jobs[0].localId'),'download-failed');
    }
    assert.equal(calls.filter(([url,method])=>url==='/api/jobs/download-failed/redownload'&&method==='POST').length,2);
    assert.ok(calls.some(([url])=>url.endsWith('/poll')));
    assert.ok(calls.every(([url])=>/\/(redownload|poll)$/.test(url)));
  }finally{context.fetch=oldFetch;run('closeDialog();state.jobs=[]');}
});

test('explicit retry sends one request, studio requires consent, legacy offers edit',async()=>{
  const oldFetch=context.fetch, oldConfirm=context.confirm, oldScroll=context.window.scrollTo;
  const calls=[];
  context.window.scrollTo=()=>{};
  const next={localId:'new',kind:'codex',status:'queued',created:Date.now(),artifacts:[],references:[],result:{}};
  context.fetch=async(url,opts)=>{
    calls.push([url,opts.body]);
    return {ok:true,json:async()=>url.endsWith('/state')?{config:{},jobs:[],characters:{groups:[],items:[]},storageBytes:0}:next};
  };
  context.retryTestButton=new Element('button');
  try{
    context.testJob={localId:'old',kind:'studio',status:'failed',canRetry:true};
    context.confirm=()=>false;
    await run('retryJob(testJob,retryTestButton)');assert.equal(calls.length,0);
    context.confirm=()=>true;
    await run('retryJob(testJob,retryTestButton)');
    assert.deepEqual(calls[0],['/api/jobs/old/retry',JSON.stringify({consentConfirmed:true})]);
    calls.length=0;
    context.testJob={localId:'old',kind:'codex',status:'cancelled',canRetry:true};
    await run('retryJob(testJob,retryTestButton)');
    assert.deepEqual(calls[0],['/api/jobs/old/retry','{}']);
    calls.length=0;
    context.testJob={localId:'legacy',kind:'codex',status:'failed',canRetry:false,prompt:'legacy prompt',model:'legacy-model'};
    assert.equal(run('retryButton(testJob).textContent'),'重新编辑重试');
    await run('retryJob(testJob,retryTestButton)');
    assert.equal(calls.length,0);assert.equal(run('codex.prompt'),'legacy prompt');
  }finally{context.fetch=oldFetch;context.confirm=oldConfirm;context.window.scrollTo=oldScroll;run('closeDialog()');}
});

test('continued drafts survive source job deletion and can submit the original bytes',async()=>{
  const oldFetch=context.fetch,oldReader=context.FileReader,oldScroll=context.window.scrollTo;
  const oldPrepare=run('imagePrepared'),oldApi=run('api');
  const ref={name:'ref0',filename:'old.png',mime:'image/png',size:14,url:'/media/references/old.png'};
  const bytes='original image',files=new Map([[ref.url,new Blob([bytes],{type:ref.mime})]]),sent=[];
  context.window.scrollTo=()=>{};
  context.fetch=async url=>({ok:files.has(url),blob:async()=>files.get(url)});
  context.FileReader=class{readAsDataURL(blob){blob.arrayBuffer().then(data=>{this.result='data:'+blob.type+';base64,'+Buffer.from(data).toString('base64');this.onload();});}};
  context.captureSubmit=async (route,body)=>{sent.push(body);return {status:'queued'};};
  try{
    run('imagePrepared=async b=>b;api=captureSubmit');
    context.directorJob={kind:'media',references:[ref],retry:{job:{capability:'director',characters:[{id:'hero',name:'Hero',slot:'ref0'}],shots:[{prompt:'<Picture 1>',frames:73,images:['hero']}]}}};
    context.mediaJob={kind:'media',references:[{...ref,name:'image'}],retry:{job:{capability:'image_to_image',profile:'flux',prompt:'scene'}}};
    context.codexJob={kind:'codex',references:[ref],retry:{mode:'vision',model:'known',prompt:'scene'}};
    await run('continueJob(directorJob)');
    await run('continueJob(mediaJob)');
    await run('continueJob(codexJob)');
    files.delete(ref.url); // History has unlinked the original file.
    for(const expression of ['director.cast[0].image','draft("image_to_image").slots.image','codex.images[0]']){
      const asset=run(expression);
      assert.ok(asset.blob instanceof Blob);
      assert.match(asset.url,/^blob:/);
      assert.equal(asset.filename,ref.filename);
      assert.equal(asset.size,ref.size);
      assert.equal(await (await fetch(asset.url)).text(),bytes);
    }
    await run('submitDirector(director,"导演模式")');
    await run('submitMedia("image_to_image",draft("image_to_image"))');
    await run('submitCodex(codex)');
    const encoded=Buffer.from(bytes).toString('base64');
    assert.equal(sent[0].files.ref0.data,encoded);
    assert.equal(sent[1].files.image.data,encoded);
    assert.equal(sent[2].images[0].dataBase64,encoded);
    await run('continueJob(directorJob)');assert.equal(run('director.cast[0].image'),null);
    await run('continueJob(mediaJob)');assert.equal(run('draft("image_to_image").slots.image'),undefined);
    await run('continueJob(codexJob)');assert.equal(run('codex.images.length'),0);
  }finally{
    context.fetch=oldFetch;context.FileReader=oldReader;context.window.scrollTo=oldScroll;
    context.oldPrepare=oldPrepare;context.oldApi=oldApi;run('imagePrepared=oldPrepare;api=oldApi;closeDialog()');
  }
});

test('restored script and kids cast assets survive deletion and transfer to Director',async()=>{
  const oldFetch=context.fetch,oldScroll=context.window.scrollTo;
  const photo={slot:'cast0',filename:'custom.png',name:'custom.png',mime:'image/png',url:'/media/references/custom.png'};
  const audio={name:'audio',filename:'voice.wav',mime:'audio/wav',voiceId:'original-voice',url:'/media/references/voice.wav'};
  const sources=new Map([[photo.url,new Blob(['custom'],{type:photo.mime})],[audio.url,new Blob(['voice'],{type:audio.mime})]]);
  context.window.scrollTo=()=>{};
  context.fetch=async url=>({ok:sources.has(url),blob:async()=>sources.get(url)});
  try{
    const cast=[{id:'hero',name:'Hero',draftSlot:photo.slot}];
    const job={engineTag:'workflow',kind:'codex',status:'completed',draftReferences:[photo],result:{text:'{"shots":[{"prompt":"<Picture 1>","frames":73,"characters":["Hero"]}]}'}};
    context.testJob={...job,taskLabel:'剧本生成',workflowDraft:{tab:'script',cast}};
    await run('continueJob(testJob)');
    context.testJob={...job,taskLabel:'小朋友扩展剧情',workflowDraft:{tab:'kids',kidsTab:'story',cast}};
    await run('continueJob(testJob)');
    context.testJob={kind:'local_asr',references:[audio]};await run('continueJob(testJob)');
    context.testJob={kind:'studio',retry:{job:{task:'audio.clone'}},references:[audio]};await run('continueJob(testJob)');
    sources.clear();
    for(const d of ['script','kids']){
      assertDetached(run(d+'.cast[0].image'),photo);
      await run(`toDirector(${d}.cast,${d}.shots)`);
      assert.equal(run('director.cast[0].image.blob'),run(d+'.cast[0].image.blob'));
      assert.equal(await (await fetch(run('director.cast[0].image.url'))).text(),'custom');
    }
    for(const task of ['asr','tts']){
      const asset=run(`draft('${task}').slots.audio`);
      assertDetached(asset,audio);assert.equal(await asset.blob.text(),'voice');
    }
    const broken=run('mediaPreview({url:"/missing.png"},"image")');let fallback;
    broken.replaceWith=node=>{fallback=node;};broken.onerror();
    assert.equal(fallback.textContent,'图片已不可用');
  }finally{context.fetch=oldFetch;context.window.scrollTo=oldScroll;run('closeDialog()');}
});

test('edit-retry restores surviving reference files independently of exact replay',async()=>{
  const oldScroll=context.window.scrollTo;
  context.window.scrollTo=()=>{};
  const video={name:'video',mime:'video/mp4',filename:'old-0.mp4',url:'/media/references/old-0.mp4'};
  const photo={name:'ref0',mime:'image/png',filename:'old-1.png',url:'/media/references/old-1.png'};
  const second={...photo,name:'ref1',filename:'old-2.png',url:'/media/references/old-2.png'};
  try{
    context.testJob={kind:'studio',status:'failed',canRetry:false,taskLabel:'视频换脸',references:[video,photo,second]};
    await run("draft('video.studio').consent=true;editRetry(testJob,true)");
    assert.equal(run('mediaTask'),'video.studio');
    assert.equal(run('draft(mediaTask).mode'),'swap');
    assert.equal(run('draft(mediaTask).consent'),false);
    assertDetachedSlots(run('draft(mediaTask).slots'),{video,ref0:photo,ref1:second});
    assert.match(byId('toast').textContent,/已自动回填原素材/);
    context.testJob.references=[video,{...photo,available:false},second];
    await run('editRetry(testJob,true)');
    assertDetachedSlots(run('draft(mediaTask).slots'),{video,ref1:second});
    assert.match(byId('toast').textContent,/补充缺失/);
    context.testJob.references=[video];
    await run('editRetry(testJob,true)');
    assert.equal(run('draft(mediaTask).mode'),'upscale');
    context.testJob={kind:'media',status:'failed',canRetry:false,taskLabel:'图生图',model:'flux',prompt:'hello',
      references:[{...photo,name:'image'},second]};
    await run('editRetry(testJob,true)');
    assert.equal(run('mediaTask'),'image_to_image');
    assertDetachedSlots(run('draft(mediaTask).slots'),{image:{...photo,name:'image'}});
    context.testJob={kind:'codex',status:'failed',canRetry:false,taskLabel:'识图',model:'legacy-model',prompt:'hello',
      references:[{...photo,name:'original.png'},{...second,available:false}]};
    await run('editRetry(testJob,true)');
    assert.equal(run('codex.mode'),'vision');
    assert.equal(run('codex.images[0].name'),'original.png');
    assert.equal(run('codex.images.length'),1);
    context.testJob={...context.testJob,canRetry:true,references:[photo,second],retry:{mode:'image',size:'1536x1024'}};
    await run('editRetry(testJob)');
    assert.equal(run('codex.mode'),'image');
    assert.equal(run('codex.size'),'1536x1024');
    assert.equal(run('codex.images.length'),2);
  }finally{context.window.scrollTo=oldScroll;run('closeDialog()');}
});
const plain=value=>JSON.parse(JSON.stringify(value));
function assertDetached(asset,source){
  assert.ok(asset.blob instanceof Blob);
  assert.match(asset.url,/^blob:/);
  for(const [key,value] of Object.entries(source))if(key!=='url')assert.equal(asset[key],value,key);
}
function assertDetachedSlots(slots,source){
  assert.deepEqual(Object.keys(slots).sort(),Object.keys(source).sort());
  for(const [key,value] of Object.entries(source))assertDetached(slots[key],value);
}
test('universal continue routes and restores workflow drafts, legacy scripts and generated shots',async()=>{
  const oldScroll=context.window.scrollTo;context.window.scrollTo=()=>{};
  const oldState=run('state.characters'),oldCatalog=run('state.codexCatalog');
  const library={id:'lib',name:'Landiy',group:'IP',url:'/media/characters/landiy.png',mime:'image/png'};
  const custom={slot:'cast1',name:'cast1',filename:'draft-1.png',mime:'image/png',url:'/media/references/draft-1.png',available:true};
  context.lib=library;
  try{
    run("state.characters={groups:['IP'],items:[lib]};state.codexCatalog={models:[{id:'known'}]};");
    const cast=[{id:'hero',name:'Landiy',libraryId:'lib'},{id:'friend',name:'Manping',draftSlot:'cast1'}];
    const text={engine:'codex',model:'known',manual:true,effort:'high',maxTokens:4096,thinking:true};
    const result={text:JSON.stringify({title:'Velvet Tides',shots:[{prompt:'<Picture 1> meets <Picture 2>',frames:124,characters:['Landiy','Manping']}]})};
    const resume=async j=>{context.testJob=j;await run('continueJob(testJob)');};
    await resume({engineTag:'workflow',kind:'codex',taskLabel:'剧本生成',status:'completed',workflowDraft:{tab:'script',target:'director',premise:'Velvet Tides',style:'soft',seconds:15,count:3,text,cast},draftReferences:[custom],result});
    assert.equal(run('page+":"+workflowTab'),'workflows:script');
    assert.equal(run('script.premise'),'Velvet Tides');assert.equal(run('script.style'),'soft');
    assert.equal(run('script.seconds'),15);assert.equal(run('script.count'),3);
    assert.deepEqual(plain(run('script.text')),{...text,manual:false,system:'',twoStage:true});
    assert.equal(run('script.cast[0].image.url'),library.url);assertDetached(run('script.cast[1].image'),custom);
    assert.deepEqual(plain(run('script.shots[0].characterIds')),['hero','friend']);
    assert.equal(run('script.title'),'Velvet Tides');assert.equal(run('script.raw'),result.text);assert.equal(run('script.structured'),true);
    // Both real legacy prompt forms: with a cast roster, and without reference roles.
    for(const [premise,roster] of [['Landiy & Manping','<Picture 1> landiy\n<Picture 2> Manping'],['Velvet Tides','']]){
      const prompt='编写连贯的导演分镜剧本。\n故事创意：'+premise+'\n风格：\n参考角色（按素材顺序）：\n'+roster+'\n仅输出一个 JSON 对象，不要 Markdown 或解释：{}\n目标 20 秒，24fps；使用 4 个镜头';
      await resume({engineTag:'workflow',kind:'llm',taskLabel:'剧本生成',status:'completed',prompt,model:'local',retry:{job:{profile:'local',prompt,max_tokens:4096,enable_thinking:true}},result});
      assert.equal(run('page+":"+workflowTab'),'workflows:script');assert.equal(run('script.premise'),premise);
      assert.equal(run('script.style'),'');assert.equal(run('script.seconds'),20);assert.equal(run('script.count'),4);
      assert.equal(run('script.text.engine'),'llm');assert.equal(run('script.text.maxTokens'),4096);assert.equal(run('script.text.thinking'),true);
      assert.equal(run('script.cast.length'),roster?2:0);
      if(roster)assert.equal(run('script.cast[0].image.url'),library.url);
    }
    const story={tab:'kids',kidsTab:'story',premise:'Story',seconds:5,expand:true,text:{...text,engine:'llm',model:'local'},width:480,height:832,upscale:true,upscaleMode:'fast',seed:'42',cast};
    await resume({engineTag:'workflow',kind:'llm',taskLabel:'小朋友扩展剧情',status:'completed',retry:{workflowDraft:story},draftReferences:[custom],result});
    assert.equal(run('page+":"+workflowTab+":"+kids.tab'),'workflows:kids:story');assert.equal(run('kids.premise'),'Story');
    assertDetached(run('kids.cast[1].image'),custom);assert.deepEqual(plain(run('kids.shots[0].characterIds')),['hero','friend']);
    assert.equal(run('kids.width'),480);assert.equal(run('kids.height'),832);assert.equal(run('kids.upscaleMode'),'fast');
    await resume({engineTag:'workflow',kind:'codex',taskLabel:'小朋友扩展剧情',status:'completed',prompt:'扩写适合儿童观看的故事。\n故事创意：legacy\n风格：动画\n参考角色（按素材顺序）：\n<Picture 1> Landiy\n目标 5 秒；使用 1 个镜头',model:'unknown',result});
    assert.equal(run('kids.premise'),'legacy');assert.equal(run('kids.text.manual'),true);
    const ref0={name:'ref0',filename:'reference-0.png',mime:'image/png',url:'/media/references/reference-0.png'};
    const ref1={...ref0,name:'not-slot-name',filename:'reference-1.png',url:'/media/references/reference-1.png'};
    const job={capability:'director',width:480,height:832,seed:17,characters:[{id:'hero',name:'Landiy',slot:'ref0'},{id:'friend',name:'Manping',slot:'ref1'}],shots:[{prompt:'<Picture 2>',frames:73,images:['friend','missing']}]};
    const meta={cast:[{id:'hero',name:'Landiy',slot:'ref0',libraryId:'lib'},{id:'friend',name:'Manping',slot:'ref1'}]};
    for(const isKids of [false,true]){
      await resume({engineTag:'workflow',kind:'media',taskLabel:isKids?'小朋友模式':'导演模式',workflowDraft:{...(isKids?story:{tab:'director',upscale:true,upscaleMode:'alternate'}),...meta},
        references:[ref0,ref1],retry:{job,fileSlots:{ref0,ref1}}});
      assert.equal(run('workflowTab'),isKids?'kids':'director');const d=isKids?'kids':'director';
      assert.equal(run(d+'.cast[0].image.url'),library.url);assertDetached(run(d+'.cast[1].image'),ref1);
      assert.deepEqual(plain(run(d+'.shots[0].characterIds')),['friend']);
      assert.equal(run(d+'.width'),480);assert.equal(run(d+'.height'),832);
      assert.equal(run(d+'.seed'),isKids?'42':17);assert.equal(run(d+'.upscale'),true);
    }
    await resume({engineTag:'workflow',kind:'media',taskLabel:'导演模式',references:[ref0,ref1],retry:{job,fileSlots:{ref0,ref1},upscale:{enabled:true,mode:'fast'}}});
    assertDetached(run('director.cast[0].image'),ref0);assert.equal(run('director.upscaleMode'),'fast');
    for(const imageEngine of ['codex','media']){
      await resume({engineTag:'workflow',kind:imageEngine,taskLabel:'IP 角色生成',workflowDraft:{tab:'kids',kidsTab:'library',group:'IP',name:'Hero',appearance:'blue',imageEngine,model:'known',manual:true,effort:'high',size:'1536x1024',quality:'high',imageProfile:'flux',imageWidth:768,imageHeight:896,imageUpscale:true,imageUpscaleMode:'alternate'}});
      assert.equal(run('workflowTab+":"+kids.tab'),'kids:library');assert.equal(run('kids.imageEngine'),imageEngine);
      assert.equal(run('kids.name'),'Hero');assert.equal(run('kids.appearance'),'blue');assert.equal(run('kids.group'),'IP');
      assert.equal(run('kids.manual'),false);assert.equal(run('kids.imageWidth'),768);assert.equal(run('kids.imageUpscaleMode'),'alternate');
    }
    assert.match(run("scriptPrompt('hello',[],10)"),/不要在 prompt 中写入 <Picture k> 标记，characters 填空数组 \[\]/);
  }finally{context.oldCharacters=oldState;context.oldCatalog=oldCatalog;run('state.characters=oldCharacters;state.codexCatalog=oldCatalog;closeDialog()');context.window.scrollTo=oldScroll;}
});

test('universal continue restores creation engines, media slots and extract text',async()=>{
  const oldScroll=context.window.scrollTo;context.window.scrollTo=()=>{};
  const oldCatalog=run('state.codexCatalog');
  const ref=(name,mime='image/png')=>({name,mime,filename:name+'.file',url:'/media/references/'+name});
  const resume=async j=>{context.testJob=j;await run('continueJob(testJob)');};
  try{
    run("state.codexCatalog={models:[{id:'known'}]}");
    for(const mode of ['text','image','vision']){
      await resume({kind:'codex',references:[ref('original')],retry:{mode,model:mode==='vision'?'unknown':'known',prompt:'hello',effort:'high',size:'1536x1024',quality:'high'}});
      assert.equal(run('page+":"+engine'),'create:codex');assert.equal(run('codex.mode'),mode);assert.equal(run('codex.manual'),mode==='vision');
      assert.equal(run('codex.prompt'),'hello');assert.equal(run('codex.effort'),'high');assert.equal(run('codex.quality'),'high');assert.equal(run('codex.images.length'),1);
    }
    await resume({kind:'llm',retry:{job:{profile:'local',prompt:'ask',system_prompt:'system',max_tokens:4096,enable_thinking:true}}});
    assert.equal(run('page+":"+engine'),'create:llm');assert.deepEqual(plain(run('llm')),{model:'local',prompt:'ask',system:'system',maxTokens:4096,thinking:true});
    const cases=[
      ['image_to_image',{profile:'flux'},['image']],['first_last',{profile:'h3'},['first','last']],
      ['reference_video',{profile:'depth'},['actor','partner','scene','depth']],['reference_video',{profile:'h3'},['ref0','ref1','ref2','ref3','ref4','ref5']],
      ['asr',{profile:'paraformer'},['audio']],['motion_transfer',{profile:'wan'},['actor','video']],
      ['video.studio',{task:'video.studio',mode:'refine',algorithm:'fast',variant:'1c',active_frames:34,consent:true},['video','ref0','ref1','audio_source']]
    ];
    for(const [task,spec,slots] of cases){
      const fileSlots=Object.fromEntries(slots.map(s=>[s,ref(s,s==='video'||s==='audio_source'?'video/mp4':s==='audio'?'audio/wav':'image/png')]));
      await resume({kind:task==='video.studio'?'studio':'media',references:Object.values(fileSlots),retry:{job:{capability:task,prompt:'create',width:480,height:832,seed:123,frames:73,voice:'voice',...spec},fileSlots,upscale:{enabled:true,mode:'fast'}}});
      assert.equal(run('page+":"+engine+":"+mediaTask'),'create:media:'+task);
      const restored=plain(run('draft(mediaTask)'));
      assertDetachedSlots(run('draft(mediaTask).slots'),fileSlots);assert.equal(restored.seed,123);assert.equal(restored.width,480);assert.equal(restored.upscaleMode,'fast');assert.equal(restored.consent,false);
      if(task==='video.studio'){assert.equal(restored.mode,'refine');assert.equal(restored.activeFrames,34);assert.equal(restored.algorithm,'fast');assert.equal(restored.variant,'1c');}
    }
    await resume({kind:'local_asr',references:[ref('audio','audio/wav')],autoPolish:true});
    assert.equal(run('page+":"+engine+":"+mediaTask'),'create:media:asr');
    assert.equal(run('draft(mediaTask).profile'),run('LOCAL_ASR'));assert.equal(run('draft(mediaTask).autoPolish'),true);assert.equal(run('draft(mediaTask).slots.audio.name'),'audio');
    await resume({kind:'extract',retry:{text:'https://example.test/video'}});
    assert.equal(run('page+":"+engine+":"+mediaTask'),'create:media:extend_video');
    assert.equal(cls(byId('workspace'),'inline-extract-input')[0].value,'https://example.test/video');
    assert.equal(byId('dialog').open,false);
  }finally{context.oldCatalog=oldCatalog;run('state.codexCatalog=oldCatalog;closeDialog()');context.window.scrollTo=oldScroll;}
});
test('inline extraction stays in its video slot, reports provider block, and attaches the MP4',async()=>{
  const oldFetch=context.fetch,oldTimeout=context.setTimeout;
  const expected='抖音限制了无登录自动提取（需要登录或验证），请先在抖音保存视频后直接导入';
  const id='a'.repeat(32),calls=[];
  const beforeJobs=plain(run('state.jobs'));
  let fail=true,polls=0;
  context.setTimeout=(fn)=>{queueMicrotask(fn);return 1;};
  context.fetch=async(url,opts={})=>{
    calls.push([url,opts.method||'GET']);
    if(url.endsWith('/file'))return {ok:true,blob:async()=>new Blob(['video'],{type:'video/mp4'})};
    if(opts.method==='DELETE')return {ok:true,json:async()=>({ok:true})};
    if(url==='/api/extract/inline'){
      assert.match(JSON.parse(opts.body).text,/douyin/);polls=0;
      return {ok:true,json:async()=>({id,status:'running',stage:'正在提取抖音视频…'})};
    }
    assert.equal(url,'/api/extract/inline/'+id);
    return {ok:true,json:async()=>fail?{id,status:'failed',errorCode:'EXTRACT_CHALLENGE_OR_BLOCKED',errorMessage:expected}:
      ++polls===1?{id,status:'downloading',transferBytes:4,transferTotal:5}:{id,status:'completed',filename:'抖音视频.mp4'}};
  };
  try{
    for(const task of ['video.studio','extend_video','motion_transfer','video_upscale']){
      run(`delete drafts['${task}'];draft('${task}').mode='refine'`);
      const view=run(`mediaSlots('${task}',draft('${task}'))`);
      assert.equal(cls(view,'inline-extract-row').length,task==='video.studio'?2:1);
    }
    run("engine='media';page='create';mediaTask='extend_video';render()");
    const slot=()=>cls(byId('workspace'),'video-slot-card')[0];
    const input=cls(slot(),'inline-extract-input')[0];
    input.value='https://v.douyin.com/demo/';input.oninput();
    await caption(slot(),'提取')[0].listeners.click();
    assert.match(slot().text(),new RegExp('EXTRACT_CHALLENGE_OR_BLOCKED'));
    assert.ok(slot().text().includes(expected));
    assert.equal(run('draft(mediaTask).slots.video'),undefined);
    fail=false;
    await input.onkeydown({key:'Enter',preventDefault(){}});
    assert.equal(run('draft(mediaTask).slots.video.mime'),'video/mp4');
    assert.equal(await run('draft(mediaTask).slots.video.blob.text()'),'video');
    assert.equal(cls(slot(),'media-horizontal').length,1);
    assert.deepEqual(plain(run('state.jobs')),beforeJobs);
    assert.ok(calls.every(([url])=>url.startsWith('/api/extract/inline')));
    assert.ok(calls.some(([url,method])=>url.endsWith(id)&&method==='DELETE'));
  }finally{context.fetch=oldFetch;context.setTimeout=oldTimeout;run("delete drafts.extend_video");}
});
test('inline extraction survives rendering and cancellation during acceptance',async()=>{
  const oldFetch=context.fetch,calls=[],id='b'.repeat(32);
  let accept;
  context.fetch=async(url,options={})=>{
    calls.push([url,options.method]);
    if(url==='/api/extract/inline')return new Promise(resolve=>{accept=()=>resolve({
      ok:true,json:async()=>({id,status:'running'})});});
    return {ok:true,json:async()=>({ok:true})};
  };
  try{
    run("delete drafts['video.studio'];engine='media';page='create';mediaTask='video.studio';draft(mediaTask).mode='refine';render()");
    const slots=()=>cls(byId('workspace'),'video-slot-card');
    const input=cls(slots()[0],'inline-extract-input')[0];
    input.value='https://v.douyin.com/demo/';input.oninput();
    const starting=caption(slots()[0],'提取')[0].listeners.click();
    assert.equal(caption(slots()[0],'取消').length,1);
    run('render()');
    assert.equal(caption(slots()[0],'取消').length,1);
    assert.equal(caption(slots()[1],'提取').length,1);
    await caption(slots()[0],'取消')[0].listeners.click();
    accept();await starting;
    assert.match(slots()[0].text(),/已取消/);
    assert.equal(run('draft(mediaTask).slots.video'),undefined);
    assert.deepEqual(calls,[['/api/extract/inline','POST'],['/api/extract/inline/'+id+'/cancel','POST'],['/api/extract/inline/'+id,'DELETE']]);
  }finally{context.fetch=oldFetch;run("delete drafts['video.studio']");}
});
test('workflow text draft serializes only custom local materials and captures story settings',async()=>{
  const reader=context.FileReader;
  context.FileReader=class{readAsDataURL(blob){blob.arrayBuffer().then(data=>{this.result='data:'+blob.type+';base64,'+Buffer.from(data).toString('base64');this.onload();});}};
  const before=run('script.cast'),beforeKids=run('kids.cast');
  try{
    run("script.cast=[{id:'lib',name:'Library',libraryId:'lib',image:{url:'/not-read'}},{id:'custom',name:'Custom',image:{blob:new Blob(['custom'],{type:'image/png'})}}];script.text={engine:'codex',model:'known',manual:false,effort:'high',maxTokens:4096,thinking:true};script.target='kids';script.premise='Premise';script.style='Style';script.seconds=15;script.count=3;");
    const s=plain(await run('textWorkflowDraft(script)'));
    assert.deepEqual(s.workflowDraft.cast,[{id:'lib',name:'Library',libraryId:'lib'},{id:'custom',name:'Custom',draftSlot:'cast1'}]);
    assert.deepEqual(s.draftFiles,{cast1:{mime:'image/png',data:Buffer.from('custom').toString('base64')}});
    assert.equal(s.workflowDraft.count,3);assert.equal(s.workflowDraft.text.effort,'high');
    run("kids.cast=script.cast;kids.width=480;kids.height=832;kids.seed='12';kids.upscale=true;kids.upscaleMode='fast';");
    const k=plain(await run('textWorkflowDraft(kids)'));
    assert.equal(k.workflowDraft.kidsTab,'story');assert.equal(k.workflowDraft.width,480);assert.equal(k.workflowDraft.upscaleMode,'fast');
    assert.deepEqual(k.draftFiles,s.draftFiles);
  }finally{
    context.beforeCast=before;context.beforeKidsCast=beforeKids;
    run('script.cast=beforeCast;kids.cast=beforeKidsCast');context.FileReader=reader;
  }
});

test('continue controls are present on every history and result status, and script results import their parsed cast and shots',async()=>{
  const oldScroll=context.window.scrollTo;context.window.scrollTo=()=>{};
  try{
    for(const status of ['queued','running','failed','cancelled','completed','needs_input']){
      context.testJob={localId:'continue-fixture',kind:'llm',engineTag:'workflow',taskLabel:'剧本生成',status,canRetry:true,
        workflowDraft:{tab:'script',target:'director',premise:'fixture',style:'',seconds:10,count:1,text:{engine:'llm',model:'fixture'},cast:[]},
        references:[],result:{text:'{"title":"Fixture","shots":[{"prompt":"Scene","frames":73,"characters":[]}]}'},artifacts:[]};
      const history=run("state.jobs=[testJob];filter='all';historyView()");
      assert.ok(descendants(history,'button').some(b=>b.textContent==='续写'));
      run('showJob(testJob)');
      const buttons=descendants(byId('dialog'),'button');
      assert.ok(buttons.some(b=>b.textContent==='继续续写'));
      if(status==='completed'){
        await buttons.find(b=>b.textContent==='导入导演模式').listeners.click({stopPropagation(){}});
        assert.equal(run('page+":"+workflowTab'),'workflows:director');
        assert.equal(run('director.shots[0].prompt'),'Scene');
      }
    }
  }finally{context.window.scrollTo=oldScroll;run('closeDialog();state.jobs=[]');}
});

test('IP roster discovery prompt and parser support structured, fenced, fallback and bounded deduplicated rosters',()=>{
  const prompt=run("ipRosterPrompt('汪汪队','3D 动画',6)");
  for(const term of ['汪汪队','3D 动画','6 位','"characters"','"role"','"appearance"','JSON'])assert.ok(prompt.includes(term),term);
  assert.match(run("ipRosterPrompt('IP','',0)"),/4–8/);
  const raw=JSON.stringify({ip:'Pony',style:'3D',characters:[
    {name:'Rainbow Dash',role:'pilot',appearance:'blue {coat}'},{name:' Ｒａｉｎｂｏｗ dash ',appearance:'duplicate'},
    {name:'Twilight',appearance:'purple'},{}]});
  for(const input of [raw,'prose {bad}\n```json\n'+raw+'\n```']){
    context.rosterRaw=input;
    const roster=plain(run('parseIpRoster(rosterRaw)'));
    assert.equal(roster.structured,true);assert.equal(roster.ip,'Pony');assert.equal(roster.style,'3D');
    assert.deepEqual(roster.characters.map(({name,role,appearance,selected})=>({name,role,appearance,selected})),[
      {name:'Rainbow Dash',role:'pilot',appearance:'blue {coat}',selected:true},
      {name:'Twilight',role:'',appearance:'purple',selected:true}]);
    assert.notEqual(roster.characters[0].id,roster.characters[1].id);
  }
  context.rosterRaw='1. 阿奇：蓝色制服\n2、毛毛: 红色帽子\n3. 阿奇: 重复';
  const fallback=plain(run('parseIpRoster(rosterRaw)'));
  assert.equal(fallback.structured,false);assert.deepEqual(fallback.characters.map(c=>[c.name,c.appearance]),[['阿奇','蓝色制服'],['毛毛','红色帽子']]);
  context.rosterRaw=JSON.stringify({characters:Array.from({length:20},(_,i)=>({name:'Hero '+i}))});
  assert.equal(run('parseIpRoster(rosterRaw).characters.length'),12);
  assert.equal(run("parseIpRoster('').characters.length"),0);
});

test('character sheet prompts specify layout, identity and reference preservation',()=>{
  for(const [style,terms] of Object.entries({single:['单角色全身','三分之四'],turnaround:['正面','侧面','背面'],expressions:['2×3','大笑','左侧三分之一']})){
    context.sheet=style;
    const p=run("characterPrompt('Pony','Rainbow','blue',sheet,false)");
    for(const term of [...terms,'Rainbow','blue','无文字','水印'])assert.ok(p.includes(term),term);
    assert.ok(!p.includes('唯一身份依据'));
    const ref=run("characterPrompt('Pony','Rainbow','blue',sheet,true)");
    assert.ok(ref.startsWith(p));assert.match(ref,/唯一身份依据/);assert.match(ref,/面部特征/);
  }
});

test('existing character expansion sends source image to both image engines and keeps original unless replacing',async()=>{
  const originalApi=run('api'),originalPoll=run('pollAll'),originalPrepare=run('imagePrepared'),originalReader=context.FileReader,oldState=run('state');
  const bodies=[];
  context.captureSubmit=async(route,body)=>{bodies.push({route,body});return {localId:'reference-'+bodies.length,status:'queued'};};
  context.FileReader=class{readAsDataURL(blob){blob.arrayBuffer().then(data=>{this.result='data:'+blob.type+';base64,'+Buffer.from(data).toString('base64');this.onload();});}};
  try{
    run("api=captureSubmit;pollAll=async()=>{};imagePrepared=async b=>b;state={...state,jobs:[]}");
    const fixture="{group:'Pony',name:'Rainbow · 多表情',appearance:'blue',sheetStyle:'expressions',imageEngine:'codex',model:'known',manual:true,size:'1536x1024',quality:'high',imageWidth:1024,imageHeight:1024,imageProfile:'portrait',imageUpscale:true,imageUpscaleMode:'alternate'}";
    run("var expansionImage={id:'original',name:'Rainbow',mime:'image/png',blob:new Blob(['image fixture'],{type:'image/png'})}");
    await run("submitCharacter("+fixture+",null,expansionImage)");
    await run("submitCharacter({..."+fixture+",imageEngine:'media',sheetStyle:'turnaround'},expansionImage,expansionImage)");
    const codex=bodies[0],media=bodies[1];
    assert.equal(codex.route,'codex/submit');assert.equal(codex.body.images[0].dataBase64,Buffer.from('image fixture').toString('base64'));
    assert.equal(codex.body.workflow.itemId,undefined);assert.equal(codex.body.workflowDraft.sheetStyle,'expressions');assert.ok(codex.body.workflow.upscaleAfter);
    assert.match(codex.body.prompt,/唯一身份依据/);
    assert.equal(media.route,'media/submit');assert.equal(media.body.job.capability,'image_to_image');assert.equal(media.body.job.profile,'flux');
    assert.equal(media.body.files.image.data,Buffer.from('image fixture').toString('base64'));
    assert.equal(media.body.workflow.itemId,'original');assert.equal(media.body.workflowDraft.sheetStyle,'turnaround');
    assert.deepEqual(plain(media.body.upscale),{enabled:true,mode:'alternate'});
  }finally{
    context.originalApi=originalApi;context.originalPoll=originalPoll;context.originalPrepare=originalPrepare;context.originalState=oldState;
    run('api=originalApi;pollAll=originalPoll;imagePrepared=originalPrepare;state=originalState');context.FileReader=originalReader;
  }
});

test('discovery review does not submit images; one-click uses discovered roster and snapshotted image settings',async()=>{
  const originalApi=run('api'),originalPoll=run('pollAll'),originalBatch=run('startKidsBatch'),oldState=run('state'),oldPage=run('page');
  const bodies=[],batches=[];
  context.discoverApi=async(route,body)=>{
    assert.equal(route,'codex/submit');bodies.push(body);
    return {localId:'discovery-'+bodies.length,status:'completed',result:{text:'{"ip":"Pony","style":"3D","characters":[{"name":"Rainbow","appearance":"blue"}]}'}};
  };
  context.captureBatch=async(...args)=>batches.push(plain(args));
  try{
    run("api=discoverApi;pollAll=async()=>{};startKidsBatch=captureBatch;state={...state,jobs:[]};page='settings';Object.assign(kids,{ipName:'Pony',ipCount:4,ipNotes:'animation',sheetStyle:'turnaround',imageEngine:'codex',model:'image-model',manual:true,discoverText:{engine:'codex',model:'text-model',manual:true,effort:'high'}})");
    await run('discoverIp(false)');
    assert.equal(bodies[0].taskLabel,'IP 角色发现');assert.equal(bodies[0].mode,'text');assert.equal(bodies[0].model,'text-model');
    assert.equal(bodies[0].instructions,run('IP_ROSTER_SYSTEM'));
    assert.equal(bodies[0].workflowDraft.ipCount,4);assert.equal(batches.length,0);assert.equal(run('kids.roster[0].name'),'Rainbow');
    await run('discoverIp(true)');
    assert.equal(batches.length,1);assert.equal(batches[0][0][0].name,'Rainbow');assert.equal(batches[0][1],'Pony');
    assert.equal(batches[0][2].model,'image-model');assert.equal(batches[0][2].sheetStyle,'turnaround');assert.equal(batches[0][2].rosterStyle,'3D');
  }finally{
    context.originalApi=originalApi;context.originalPoll=originalPoll;context.originalBatch=originalBatch;context.originalState=oldState;context.originalPage=oldPage;
    run('api=originalApi;pollAll=originalPoll;startKidsBatch=originalBatch;state=originalState;page=originalPage;kids.discovering=false');
  }
});

test('continue IP discovery history restores settings and editable roster without submitting images',async()=>{
  const oldScroll=context.window.scrollTo;context.window.scrollTo=()=>{};
  try{
    for(const engine of ['codex','llm']){
      context.testJob={engineTag:'workflow',kind:engine,taskLabel:'IP 角色发现',status:'completed',
        workflowDraft:{tab:'kids',kidsTab:'library',ipName:'小马宝莉',ipNotes:'3D 动画',ipCount:8,sheetStyle:'turnaround',
          discoverText:{engine,model:'custom',effort:'high',maxTokens:4096,thinking:true}},
        result:{text:'{"ip":"小马宝莉","characters":[{"name":"云宝","role":"主角","appearance":"蓝色"}]}'}};
      await run('continueJob(testJob)');
      assert.equal(run('page+":"+workflowTab+":"+kids.tab'),'workflows:kids:library');
      assert.equal(run('kids.ipName'),'小马宝莉');assert.equal(run('kids.ipNotes'),'3D 动画');
      assert.equal(run('kids.ipCount'),8);assert.equal(run('kids.sheetStyle'),'turnaround');
      assert.equal(run('kids.discoverText.engine'),engine);assert.equal(run('kids.discoverText.maxTokens'),4096);
      assert.equal(run('kids.roster[0].name'),'云宝');assert.equal(run('kids.roster[0].selected'),true);
      assert.equal(run('kidsBatch.active'),false);
      context.testJob.status='failed';await run('continueJob(testJob)');assert.equal(run('kids.roster.length'),0);
    }
  }finally{context.window.scrollTo=oldScroll;run('closeDialog()');}
});

test('IP batch submits one image at a time, waits for upscale and library save, counts failures and stops remaining queue',async()=>{
  const before=run('state'),beforeApi=run('api'),beforePage=run('page');
  const jobs=new Map(),groups=[],items=[],events=[];
  let next=0,releaseSave;
  const snapshot=()=>({...before,characters:{groups:[...groups],items:[...items]},jobs:[...jobs.values()]});
  const job=(workflow,workflowDraft)=>{const j={localId:'batch-test-'+(++next),status:'queued',workflow,workflowDraft};jobs.set(j.localId,j);return j;};
  context.queueApi=async(route,body)=>{
    if(route==='state')return snapshot();
    if(route==='characters/groups'){groups.push(body.name);events.push('group:'+body.name);return snapshot().characters;}
    if(route==='codex/submit'){events.push('submit:'+body.workflow.name);assert.equal(body.workflow.sheetStyle,'expressions');return job(body.workflow,body.workflowDraft);}
    if(route==='characters/items'){
      events.push('saving:'+body.name);
      if(body.name==='A')await new Promise(resolve=>releaseSave=resolve);
      items.push({id:body.name,...body});events.push('saved:'+body.name);return items.at(-1);
    }
    const [_,id,action]=route.split('/');
    if(action==='poll')return jobs.get(id);
    if(action==='upscale-chain'){events.push('upscale:'+body.workflow.name);return job(body.workflow,body.workflowDraft);}
    if(action==='workflow-done'){const j={...jobs.get(id)};delete j.workflow;jobs.set(id,j);return j;}
    throw Error('Unexpected '+route);
  };
  const until=async predicate=>{for(let i=0;i<60;i++){if(predicate())return;await new Promise(resolve=>setImmediate(resolve));}assert.fail('batch did not advance');};
  const terminalJob=(id,status='completed')=>{
    const j={...jobs.get(id),status,artifacts:status==='completed'?[{kind:'image',filename:id+'.png'}]:[]};
    jobs.set(id,j);context.completedBatchJob=j;run('rememberJob(completedBatchJob);void pollAll()');
  };
  try{
    context.batchState=snapshot();
    run("api=queueApi;state=batchState;page='settings';Object.assign(kids,{discovering:false,imageEngine:'codex',model:'image-model',manual:true,sheetStyle:'expressions',imageUpscale:true,imageUpscaleMode:'restore'})");
    const done=run("startKidsBatch(['A','B','C','D'].map(name=>({name,appearance:'blue'})),'New IP')");
    await until(()=>events.includes('submit:A'));
    assert.deepEqual(events,['group:New IP','submit:A']);
    terminalJob('batch-test-1');await until(()=>events.includes('upscale:A'));
    assert.ok(!events.includes('submit:B'));
    terminalJob('batch-test-2');await until(()=>!!releaseSave);
    assert.ok(!events.includes('submit:B'));assert.equal(run('kidsBatch.done'),0);
    releaseSave();await until(()=>events.includes('submit:B'));
    assert.ok(events.indexOf('saved:A')<events.indexOf('submit:B'));assert.equal(run('kidsBatch.done'),1);
    terminalJob('batch-test-3','failed');await until(()=>events.includes('submit:C'));
    assert.equal(run('kidsBatch.failed'),1);
    run('kidsBatch.cancel=true');terminalJob('batch-test-4');await until(()=>events.includes('upscale:C'));
    terminalJob('batch-test-5');await done;
    assert.deepEqual(items.map(c=>c.name),['A','C']);
    assert.ok(!events.includes('submit:D'));assert.equal(run('kidsBatch.active'),false);
    assert.equal(run('kidsBatch.done'),2);assert.equal(run('kidsBatch.failed'),1);assert.equal(run('kidsBatch.queue.length'),0);
  }finally{
    if(releaseSave)releaseSave();
    context.beforeBatchState=before;context.beforeBatchApi=beforeApi;context.beforeBatchPage=beforePage;
    run('api=beforeBatchApi;state=beforeBatchState;page=beforeBatchPage;Object.assign(kidsBatch,{active:false,total:0,done:0,failed:0,cancel:false,queue:[]})');
  }
});

test('reference voice import, pairing, selection and continued clone jobs', async()=>{
  const oldState=run('state'),oldScroll=context.window.scrollTo;
  context.window.scrollTo=()=>{};
  try {
    context.voiceFiles=[Object.assign(new Blob(['audio'],{type:'audio/mpeg'}),{name:'侯亮平.mp3'}),
      Object.assign(new Blob(['原文'],{type:'text/plain'}),{name:'侯亮平.txt'}),
      Object.assign(new Blob(['audio'],{type:'audio/wav'}),{name:'李宏伟Bowie.wav'})];
    const items=await run('voiceImportEntries(voiceFiles)');
    assert.deepEqual(Array.from(items,x=>[x.name,x.transcript]),[['侯亮平','原文'],['李宏伟Bowie','']]);
    run('state={...state,config:{hasStudioToken:true},voices:[{id:"speaker",name:"侯亮平",transcript:"原文",mime:"audio/mpeg",size:5,url:"/media/voices/a.mp3"}]};delete drafts.tts;mediaTask="tts";draft("tts").ttsMode="clone";');
    assert.match(run('mediaView().text()'),/参考音色克隆.*音色素材库.*侯亮平/);
    run('selectVoice(draft("tts"),state.voices[0])');
    assert.equal(run('draft("tts").prompt_text'),'原文');
    assert.equal(run('draft("tts").slots.audio.voiceId'),'speaker');
    run('selectVoice(draft("tts"),state.voices[0])');
    assert.equal(run('draft("tts").slots.audio'),undefined);
    await run('continueJob({kind:"studio",retry:{job:{task:"audio.clone",prompt:"朗读",prompt_text:"参考",seed:7},fileSlots:{audio:{filename:"audio.wav"}}},references:[{name:"audio",filename:"audio.wav",url:"/media/references/audio.wav",mime:"audio/wav"}]})');
    assert.equal(run('page+":"+engine+":"+mediaTask'),'create:media:tts');
    assert.equal(run('draft("tts").ttsMode'),'clone');
    assert.equal(run('draft("tts").slots.audio.filename'),'audio.wav');
    assert.equal(run('draft("tts").prompt_text'),'参考');
    assert.equal(run('draft("tts").prompt'),'朗读');
    assert.equal(run('draft("tts").seed'),7);
    assert.equal(run('draft("tts").consent'),false);
  } finally {context.oldVoiceState=oldState;run('state=oldVoiceState;delete drafts.tts');delete context.oldVoiceState;context.window.scrollTo=oldScroll;}
});

test('ten minute director plans and parses full shot budgets',async()=>{
  const plan=Array.from(run('planFrames(600)'));
  const total=plan.reduce((a,b)=>a+b,0);
  assert.ok(plan.length>=59&&plan.length<=70);
  assert.ok(total<=14400&&total>=14380);
  assert.ok(plan.every(f=>f>=39&&f<=243&&(f-5)%17===0));
  const result=run('parseScript(JSON.stringify({shots:Array.from({length:125},()=>({prompt:"scene",frames:243}))}),[],600)');
  assert.equal(result.shots.length,120);
  assert.ok(result.shots.reduce((n,s)=>n+s.frames,0)<=14400);
  const oldFetch=context.fetch;let sent;
  try {
    context.fetch=async(url,opts)=>{sent=JSON.parse(opts.body);return {ok:true,json:async()=>({status:'queued'})};};
    await run('submitDirector({...videoDefaults(),cast:[],shots:parseScript(JSON.stringify({shots:Array.from({length:120},()=>({prompt:"scene",frames:243}))}),[],600).shots},"导演模式")');
    assert.equal(sent.job.shots.length,120);
    assert.ok(sent.job.shots.reduce((n,s)=>n+s.frames,0)<=14400);
  }finally{context.fetch=oldFetch;}
});

test('clone submission uses studio audio slot and requires fresh consent',async()=>{
  const oldState=run('state'),oldFetch=context.fetch,oldReader=context.FileReader;
  let sent;
  context.FileReader=class { async readAsDataURL(blob){this.result='data:'+blob.type+';base64,'+Buffer.from(await blob.arrayBuffer()).toString('base64');this.onload();} };
  context.fetch=async(url,options)=>{sent=JSON.parse(options.body);return {ok:true,json:async()=>({status:'queued'})};};
  try {
    run('state={...state,config:{hasStudioToken:true}};delete drafts.tts;Object.assign(draft("tts"),{ttsMode:"clone",prompt:"朗读",prompt_text:"原文",seed:"42",slots:{audio:fileAsset(new Blob(["audio"],{type:"audio/wav"}),"ref.wav")}})');
    await assert.rejects(run('submitMedia("tts",draft("tts"))'),/授权/);
    run('draft("tts").consent=true');
    await run('submitMedia("tts",draft("tts"))');
    assert.equal(sent.kind,'studio');
    assert.deepEqual(sent.job,{task:'audio.clone',prompt:'朗读',consent:true,prompt_text:'原文',seed:42});
    assert.equal(sent.files.audio.mime,'audio/wav');
    assert.equal(sent.files.audio.data,Buffer.from('audio').toString('base64'));
    assert.equal(run('draft("tts").consent'),false);
  }finally{
    context.oldVoiceState=oldState;run('state=oldVoiceState;delete drafts.tts');delete context.oldVoiceState;
    context.fetch=oldFetch;context.FileReader=oldReader;
  }
});

test('professional workflow prompts include continuity, duration budgets, appearance and outline schema',()=>{
  for(const [kind,terms] of Object.entries({
    director:['wardrobe_arc','lighting_palette','150 帧','24','原地','物理','<Picture k>','JSON'],
    kids:['安全','友谊','起承转合','150 帧','continuity_rules','<Picture k>','JSON'],
    ip:['核实','不虚构','材质','可直接绘制','appearance','JSON'],
    outline:['shot_range','start_state','end_state','key_beats','acts','bible','assets','JSON']
  })){
    const system=run('defaultWorkflowSystemPrompt('+JSON.stringify(kind)+')');
    for(const term of terms)assert.ok(system.includes(term),kind+': '+term);
    if(kind!=='ip')for(const term of ['自适应节奏','长时长仅有一两句创意','过渡微节拍','空间移动','家具互动','情绪递进','自然落地的结尾',
      '短时长包含密集情节','合并过渡节拍','任意两镜不得复用相同句子','新视觉推进','牛仔裤或外套','脱下/调整步骤','绝不脱去用户明确要求保留的衣物',
      '全景、中远景或中景','headroom','连续极端局部特写','切头'])assert.ok(system.includes(term),kind+': '+term);
  }
  const args=`'寻找钥匙',[{id:'a',name:'猫',description:'橙色毛发',prompt:'不要使用该备用描述'},{id:'b',name:'狗',prompt:'蓝色围巾'}],60,8,'手绘',true`;
  for(const name of ['scriptPrompt','scriptOutlinePrompt']){
    const prompt=run(name+'('+args+')');
    for(const term of ['橙色毛发','蓝色围巾','<Picture 1>','<Picture 2>','镜 8：','秒','8 个镜头','至多 6 张','寻找钥匙','手绘'])assert.ok(prompt.includes(term),term);
    assert.doesNotMatch(prompt,/不要使用该备用描述|简洁/);
    assert.match(prompt,/槽位的 <Picture k> 为唯一规范身份.*不混用两个名字/);
  }
  const rich=run('scriptPrompt('+args+')');
  assert.match(rich,/0–2 秒.*2–5 秒.*下一镜/);
  assert.match(rich,/"transition":"continue"/);
  const outline=run('parseScriptOutline(\'{"title":"规划","bible":{"setting":"窗户在左"},"assets":[],"acts":[{"shot_range":[1,8],"key_beats":[{"shot":1,"beat":"找钥匙"}]}]}\')');
  context.phaseOutline=outline;
  const expand=run('scriptExpandFromOutlinePrompt('+args+',phaseOutline)');
  assert.match(expand,/阶段 2.*全局圣经/);assert.match(expand,/窗户在左/);assert.match(expand,/找钥匙/);
  assert.match(expand,/保留核心故事、锁定的 bible 和 assets/);
  assert.match(expand,/主动审查并重写大纲中的重复节拍、无依据的空间回退，去重并补齐遗漏的服装与物理过渡步骤/);
  assert.doesNotMatch(expand,/保留其 bible、assets 和所有关键节拍/);
  assert.match(run('scriptExpandFromOutlinePrompt('+args+',parseScriptOutline("畸形大纲 {"))'),/畸形大纲/);
  assert.doesNotMatch(run("ipRosterPrompt('IP')"),/简洁/);
  assert.equal(run("libraryCast({id:'a',name:'猫',prompt:'毛色',url:'/img',mime:'image/png'}).prompt"),'毛色');
});

test('Director, outline and Stage 2 require centered framing and precise wardrobe continuity',()=>{
  const rules=['单人主体或核心角色默认位于画面中央区域','道具、台灯、家具仅为次要背景元素',
    '不得占据半幅画面或把主体挤到左右边缘','连续镜头中摄像机轻柔横摇或平移跟随主体',
    '保持主体居中、完整头部与充足头部空间','不切头、不在画面边缘裁切主体',
    '每次换装或脱下衣物必须逐步呈现并实际完成','外衣、裙装不得在镜头之间无故消失',
    '每一后续镜头必须逐件明确重述准确的颜色、面料/材质和衣物款式',
    '身穿黑色蕾丝胸罩与配套黑色蕾丝内裤，外衣与裙装已脱下置于身侧',
    '不得缩写成「仅余内衣」或省略服装细节','不凭空增加换装或脱衣情节，儿童故事保持安全适龄'];
  const director=run('defaultWorkflowSystemPrompt("director")'),outline=run('defaultWorkflowSystemPrompt("outline")');
  const expand=run('scriptExpandFromOutlinePrompt("成年角色换装后继续剧情",[],60,8,"",false,parseScriptOutline("大纲"))');
  for(const prompt of [director,outline,expand])for(const rule of rules)assert.ok(prompt.includes(rule),rule);
  assert.doesNotMatch(run('defaultWorkflowSystemPrompt("kids")'),/黑色蕾丝胸罩/);
  // Also enforce exact text parity when the Android source is available.
  const javaPath=path.join(__dirname,'..','app','src','main','java','com','wayne','prismtask','WorkflowProtocol.java');
  if(fs.existsSync(javaPath)){
    const java=fs.readFileSync(javaPath,'utf8').replaceAll('\r\n','\n');
    for(const [name,prompt] of [['DIRECTOR_SCRIPT_SYSTEM',director],['SCRIPT_OUTLINE_SYSTEM',outline]]){
      const start=java.indexOf(name+' = """\n')+(name+' = """\n').length;
      const end=java.indexOf('\n      """.stripTrailing();',start);
      assert.ok(start>name.length&&end>start);
      assert.equal(java.slice(start,end).split('\n').map(line=>line.replace(/^      /,'')).join('\n'),prompt);
    }
    const start=java.indexOf('"\\n阶段 2：')+3,end=java.indexOf('\\n"',start);
    assert.ok(start>3&&end>start);
    assert.equal(expand.split('\n').find(line=>line.startsWith('阶段 2：')),java.slice(start,end));
  }
});

test('duplicate detector catches repeated shot cycles, near duplicates and normalized equality but ignores short/distinct prompts',()=>{
  const a='中景：<Picture 1> 推开书房的木窗，阳光照亮桌上的青色花瓶，镜头缓慢推近。';
  const b='近景：<Picture 2> 将铜钥匙递给同伴，两人沿走廊走到蓝色大门前。';
  const c='特写：<Picture 1> 双手摊开地图，指向河流与山峰之间的蜿蜒小路。';
  const distinct='远景：火车驶过荒原，白云从山顶掠过，飞鸟向南方远去。';
  const detect=prompts=>plain(run('findDuplicateShots('+JSON.stringify(prompts.map(prompt=>({prompt})))+')'));
  assert.deepEqual(detect([a,b,c,a,b,c]),[[1,4],[2,5],[3,6]]);
  assert.deepEqual(detect([a,a.replace('中景','全景').replace('<Picture 1>','<picture 3>').replace(/[，。]/g,' ')]),[[1,2]]);
  assert.deepEqual(detect([a,a.replace('青色','蓝色')]),[[1,2]]);
  assert.deepEqual(detect([a,b,c,distinct,'近景：开门','特写：开门','']),[]);
  assert.deepEqual(detect([]),[]);
  assert.equal(detect(Array(120).fill(a)).length,8);
  // The original feedback job can be supplied locally, never checked in.
  if(process.env.PRISM_DUPLICATE_SHOT_FIXTURE){
    const fixture=JSON.parse(fs.readFileSync(process.env.PRISM_DUPLICATE_SHOT_FIXTURE,'utf8'));
    assert.deepEqual(detect(fixture.shots.map(s=>s.prompt)),[[20,28],[20,31],[21,27],[21,30],[27,30],[28,31],[29,32]]);
  }
});

test('long-script thresholds use actual shot plan and token floors never lower an existing setting',()=>{
  for(const [seconds,count,expected] of [[59,7,false],[60,1,true],[5,8,true],[5,7,false],[150,1,true],[30,16,true],[60,0,true]]){
    assert.equal(run(`shouldUseTwoStage(${seconds},${count})`),expected);
  }
  for(const [seconds,count,initial,expected] of [[59,7,2048,2048],[60,1,2048,8192],[5,8,4096,8192],[149,15,1024,8192],[150,1,8192,16384],[5,16,2048,16384],[10,1,16384,16384]]){
    assert.equal(run(`raiseScriptTokens({maxTokens:${initial}},${seconds},${count})`),expected);
  }
  assert.equal(run('textDefaults().twoStage'),true);
  assert.equal(run('textDefaults().system'),'');
  assert.equal(run("textSnapshot({...textDefaults(),twoStage:false,system:'override'}).twoStage"),false);
  assert.equal(run("textSnapshot({...textDefaults(),twoStage:false,system:'override'}).system"),'override');
});

test('script parser preserves rich metadata, validates transitions and carries omitted outline metadata',()=>{
  const bible={setting:'左窗右门',lighting_palette:'暖光',wardrobe_arc:['蓝衣','绿衣'],continuity_rules:['道具在右手']};
  const assets=[{type:'scene',name:'房间',prompt:'木窗、蓝门',shots:[1,2,2,-1,'3']}];
  context.richScript=JSON.stringify({title:'新作',bible,assets,notes:'不要跨轴',shots:[
    {prompt:'猫走向门',frames:124,characters:['猫'],transition:'continue'},
    {prompt:'<Picture 1>转身',frames:73,transition:'cut'},
    {prompt:'门的细节',frames:39,transition:'invalid'}]});
  const r=plain(run("parseScript('前言 {bad}\\n'+richScript,[{id:'cat',name:'猫'}],10)"));
  assert.deepEqual(r.bible,bible);
  assert.deepEqual(r.assets,[{...assets[0],shots:[1,2]}]);
  assert.equal(r.notes,'不要跨轴');assert.equal(r.structured,true);
  assert.deepEqual(r.shots.map(s=>s.transition),['continue','cut',undefined]);
  assert.equal(r.shots[0].prompt,'<Picture 1>走向门');
  assert.deepEqual(r.shots[1].characterIds,['cat']);
  context.outlineText=JSON.stringify({title:'大纲',bible,assets,acts:[{shot_range:[1,3],key_beats:[]}]});
  const fallback=plain(run('parseScript(\'{"shots":[{"prompt":"门","frames":73}]}\',[],5,parseScriptOutline(outlineText))'));
  assert.deepEqual(fallback.bible,bible);assert.deepEqual(fallback.assets,r.assets);
  const explicit=plain(run('parseScript(\'{"bible":{"setting":"新房间"},"assets":[],"shots":[{"prompt":"门"}]}\',[],5,parseScriptOutline(outlineText))'));
  assert.deepEqual(explicit.bible,{setting:'新房间'});assert.deepEqual(explicit.assets,[]);
  const legacy=plain(run('parseScript(\'{"title":"旧作","notes":"旧备注","shots":[{"prompt":"旧镜头","frames":39}]}\',[],5)'));
  assert.deepEqual(legacy,{title:'旧作',structured:true,shots:[{prompt:'旧镜头',frames:39,characterIds:[]}],bible:null,assets:[],notes:'旧备注'});
  const text=plain(run('parseScript("镜头1：门\\n镜头2：窗",[],5,parseScriptOutline(outlineText))'));
  assert.equal(text.structured,false);assert.equal(text.shots.length,2);assert.deepEqual(text.bible,bible);
  assert.equal(run('parseScriptOutline("{坏 JSON").structured'),false);
});

test('system override editors expose previews and reset; temporary cast descriptions are editable',async()=>{
  const oldCast=run('script.cast');
  try{
    run("script.cast=[{id:'temp',name:'猫',description:'橙色毛发'}]");
    const tile=run('castPicker(script)');
    assert.match(tile.text(),/外观描述/);
    const input=descendants(tile,'textarea')[0];input.value='绿色围巾';input.listeners.input();
    assert.equal(run('script.cast[0].description'),'绿色围巾');
    const editor=run("var phaseConfig={...textDefaults(),system:'自定义规则'};textEngine(phaseConfig,'kids')");
    await caption(editor,'预览当前系统提示词')[0].listeners.click();
    assert.match(editor.text(),/自定义规则/);
    const preview=descendants(editor,'pre')[0];assert.equal(preview.hidden,false);
    await caption(editor,'恢复内置默认')[0].listeners.click();
    assert.equal(run('phaseConfig.system'),'');assert.match(preview.textContent,/儿童动画/);
    assert.match(run('codexView().text()'),/系统提示词 \/ instructions/);
  }finally{context.phaseOldCast=oldCast;run('script.cast=phaseOldCast');}
});

// Run actual workflow submission logic with a synthetic loopback API and prepared image bytes.
async function withPhaseHarness(callback){
  const old={api:run('api'),poll:run('pollAll'),prepare:run('imagePrepared'),state:run('state'),page:run('page'),
    tab:run('workflowTab'),script:run('({...script})'),kids:run('({...kids})'),director:run('({...director})'),
    assetSettings:run('({...assetImageSettings})'),reader:context.FileReader,scroll:context.window.scrollTo};
  context.FileReader=class{readAsDataURL(blob){blob.arrayBuffer().then(data=>{this.result='data:'+blob.type+';base64,'+Buffer.from(data).toString('base64');this.onload();});}};
  context.window.scrollTo=()=>{};
  const calls=[],prepared=[];
  let respond=(route,body)=>({status:'completed',result:{text:'{"shots":[{"prompt":"<Picture 1>走近","frames":124,"transition":"continue"}]}'}});
  context.phaseApi=async(route,body)=>{
    calls.push({route,body:plain(body)});
    return {localId:'phase-'+calls.length,...await respond(route,body)};
  };
  context.phasePrepare=async(blob,maxPixels,maxEdge)=>{
    prepared.push({maxPixels,maxEdge,bytes:await blob.text()});
    return new Blob(['prepared:'+await blob.text()],{type:'image/jpeg'});
  };
  try{
    run("api=phaseApi;pollAll=async()=>{};imagePrepared=phasePrepare;state={...state,jobs:[],llmCatalog:{models:[{id:'local',ready:true,runnable:true}]},codexCatalog:{models:[{id:'known',reasoningLevels:[]}]}};page='settings';")
    const configure=(target,settings={})=>{
      context.phaseSettings=settings;
      run(`Object.assign(${target},{premise:'寻找钥匙',style:'暖光',target:${target==='script'?"'director'":"undefined"},seconds:10,count:2,
        text:{...textDefaults(),model:'known',manual:true},cast:[{id:'cat',name:'猫',description:'橙色毛发',image:fileAsset(new Blob(['cat'],{type:'image/png'}),'cat.png')}],
        shots:[],raw:'',title:'',bible:null,assets:[],notes:'',lastOutline:null,...phaseSettings})`);
    };
    await callback({calls,prepared,configure,respond:fn=>{respond=fn;}});
  }finally{
    context.phaseOld=old;run("api=phaseOld.api;pollAll=phaseOld.poll;imagePrepared=phaseOld.prepare;state=phaseOld.state;page=phaseOld.page;workflowTab=phaseOld.tab;Object.assign(script,phaseOld.script);Object.assign(kids,phaseOld.kids);Object.assign(director,phaseOld.director);Object.assign(assetImageSettings,phaseOld.assetSettings);scriptRuns.clear();assetRuns.clear();closeDialog()");
    context.FileReader=old.reader;context.window.scrollTo=old.scroll;
  }
}
test('long Director, Kids and Media Studio submissions retain every selected upscale mode',()=>withPhaseHarness(async({calls,configure,respond})=>{
  respond(()=>({status:'queued'}));
  for(const target of ['director','kids']){
    configure(target,{cast:[],shots:[{prompt:'first',frames:124,characterIds:[]},{prompt:'second',frames:243,characterIds:[]}],
      upscale:true,loras:[]});
    for(const mode of ['restore','alternate','fast']){
      run(`${target}.upscaleMode="${mode}"`);
      await run(`submitDirector(${target},"workflow")`);
      assert.deepEqual(calls.at(-1).body.upscale,{enabled:true,mode});
      assert.equal(calls.at(-1).body.workflowDraft.upscaleMode,mode);
    }
    assert.match(run(`upscaleControls(${target})`).text(),/全长度视频均按所选模型多卡并行超清/);
  }
  for(const mode of ['restore','alternate','fast']){
    await run(`submitMedia("text_to_video",{...draft("text_to_video"),profile:"h3",prompt:"scene",frames:243,seed:"",slots:{},loras:[],upscale:true,upscaleMode:"${mode}"})`);
    assert.deepEqual(calls.at(-1).body.upscale,{enabled:true,mode});
  }
}));

test('parallel result badge prefers upscale GPUs and accepts mediaMeta fallback',()=>{
  assert.equal(run('parallelBadge({status:"completed",result:{gpus:[0],upscaleGpus:[1,2,3]}})').textContent,'并行 3 卡');
  assert.equal(run('parallelBadge({status:"completed",result:{gpus:[0],upscaleGpus:[]},mediaMeta:{upscaleGpus:[1,2]}})').textContent,'并行 2 卡');
  assert.equal(run('parallelBadge({status:"completed",mediaMeta:{gpus:[0,1,2,3]}})').textContent,'并行 4 卡');
  assert.equal(run('parallelBadge({status:"completed",result:{gpus:[0]}})').textContent,'并行 1 卡');
  assert.equal(run('parallelBadge({status:"completed",result:{upscaleGpus:"bad",gpus:[]}})'),null);
  assert.equal(run('parallelBadge({status:"running",result:{upscaleGpus:[0,1]}})'),null);
  run('showJob({localId:"gpu-upscale",status:"completed",result:{upscaleGpus:[0,1,2]},artifacts:[]})');
  assert.match(byId('dialog').text(),/并行 3 卡/);
  run('closeDialog()');
});

test('director shot transitions survive script import, submission and history continuation',()=>withPhaseHarness(async({calls,configure,respond})=>{
  configure('script',{cast:[]});
  run(`script.shots=parseScript(JSON.stringify({shots:[
    {prompt:'First',frames:73,transition:'continue'},
    {prompt:'Second',frames:73,transition:'cut'},
    {prompt:'Third',frames:73}]}),[],10).shots;toDirector(script.cast,script.shots)`);
  assert.deepEqual(Array.from(run('director.shots.map(s=>s.transition)')),['continue','cut',undefined]);
  assert.equal(run('director.shots[0]===script.shots[0]'),false);
  respond(()=>({status:'queued'}));
  for(const target of ['director','kids']){
    if(target==='kids')run('kids.cast=[];kids.shots=cloneShots(script.shots)');
    await run(`submitDirector(${target},${JSON.stringify(target==='kids'?'小朋友模式':'导演模式')})`);
    const {job,workflowDraft,taskLabel}=calls.at(-1).body;
    assert.deepEqual(job.shots.map(s=>s.transition),[undefined,'cut','continue']);
    assert.equal(Object.hasOwn(job.shots[0],'transition'),false);
    assert.equal(run('netDirectorFrames('+target+'.shots)'),197);
    context.transitionHistory={kind:'media',engineTag:'workflow',taskLabel,workflowDraft,retry:{job}};
    await run('continueJob(transitionHistory)');
    assert.deepEqual(Array.from(run(`${target}.shots.map(s=>s.transition)`)),[undefined,'cut','continue']);
    assert.equal(run(`Object.hasOwn(${target}.shots[0],'transition')`),false);
    await run(`submitDirector(${target},"test")`);
    assert.deepEqual(calls.at(-1).body.job,job);
  }
  run("director.shots[2].transition='invalid'");
  await run('submitDirector(director,"导演模式")');
  assert.equal(calls.at(-1).body.job.shots[2].transition,'continue');
  delete context.transitionHistory;
}));

test('shot editor toggle stays in the header, flips both ways and leaves other shot fields alone',()=>withPhaseHarness(async({configure})=>{
  configure('script',{cast:[]});
  run(`script.shots=[{prompt:'First',frames:73,characterIds:[]},
    {prompt:'Second',frames:124,characterIds:[],transition:'cut'}];toDirector(script.cast,script.shots)`);
  const headers=()=>cls(byId('workspace'),'shot-header');
  assert.equal(headers().length,2);
  const toggle=i=>findClass(headers()[i],'shot-transition');
  assert.deepEqual(headers()[0].children.map(n=>n.textContent),['镜头 1','首镜','↑','↓','删除','试拍此镜']);
  assert.equal(toggle(0).disabled,true);
  assert.equal(toggle(0).title,'首镜无衔接');
  assert.equal(toggle(1).textContent,'切镜');
  await toggle(0).listeners.click();
  assert.equal(run('director.shots[0].transition'),undefined);
  await toggle(1).listeners.click();
  assert.equal(toggle(1).textContent,'连续 (22帧衔接)');
  assert.equal(run('netDirectorFrames(director.shots)'),175);
  assert.match(byId('workspace').text(),/净时长 7.29 秒/);
  await toggle(1).listeners.click();
  assert.equal(toggle(1).textContent,'切镜');
  assert.equal(run('netDirectorFrames(director.shots)'),197);
  assert.deepEqual(plain(run('director.shots')),[
    {prompt:'First',frames:73,characterIds:[]},
    {prompt:'Second',frames:124,characterIds:[],transition:'cut'}]);
  assert.equal(run('script.shots[0].transition'),undefined);
}));

test('wardrobe derivation uses image edit, retains family identity and replaces only target shots',()=>withPhaseHarness(async({calls,configure,respond})=>{
  configure('script');
  run("script.shots=[{prompt:'<Picture 1>室内',frames:73,characterIds:['cat']},{prompt:'<Picture 1>换上蓝衣',frames:73,characterIds:['cat']}]");
  const prompt=run('buildWardrobeVariantPrompt(" 猫 "," 蓝衣 ")');
  assert.equal(prompt,'以参考图中的「猫」为唯一主体进行图生图编辑。严格保持完全相同的脸部、身份、年龄、发型和身体比例，仅改变指定服装、配饰与状态：蓝衣。单人居中构图，干净清晰的光线，无其他人物，无文字水印。');
  assert.equal(caption(run('castPicker(script)'),'派生造型').length,1);
  respond(()=>({status:'completed',artifacts:[{kind:'image',url:'/media/artifacts/variant.png',filename:'variant.png'}]}));
  await run("generateWardrobeVariant(script,script.cast[0],{name:'蓝衣猫',description:'蓝衣',engine:'media',profile:preferredWardrobeProfile(),shots:'2'})");
  const first=calls.at(-1).body;
  assert.equal(first.job.capability,'image_to_image');assert.equal(first.job.profile,'qwen');assert.equal(first.job.prompt,prompt);assert.ok(first.files.image);
  assert.equal(run('script.cast[1].baseCharacterId'),'cat');
  assert.deepEqual(plain(run('script.shots.map(s=>s.characterIds)')),[['cat'],[run('script.cast[1].id')]]);
  assert.equal(run('script.shots[1].prompt'),'<Picture 2>换上蓝衣');
  assert.match(run('castPicker(script)').text(),/同脸造型 · <Picture 1>/);
  await run("generateWardrobeVariant(script,script.cast[1],{name:'红衣猫',description:'红衣',engine:'codex',model:'known',shots:'2'})");
  assert.equal(calls.at(-1).body.mode,'image');assert.equal(calls.at(-1).body.images.length,1);
  assert.equal(run('script.cast[2].baseCharacterId'),'cat');
  assert.equal(run('script.shots[1].prompt'),'<Picture 3>换上蓝衣');
  assert.equal(run("replaceWardrobeVariant(script.cast,{prompt:'换上红衣',frames:73,characterIds:[script.cast[1].id]},script.cast[2].id).prompt"),'本镜参考人物：<Picture 3>。换上红衣');
  assert.equal((await run('textWorkflowDraft(script)')).workflowDraft.cast[2].baseCharacterId,'cat');
  await assert.rejects(run("generateWardrobeVariant(script,script.cast[0],{name:'错',description:'错',engine:'media',profile:'qwen',shots:'9'})"),/镜头编号/);
}));

test('wardrobe script assets select a base and replace sibling outfits; explicit fallback is text-to-image',()=>withPhaseHarness(async({calls,configure,respond})=>{
  configure('script');
  run("script.cast.push({...script.cast[0],id:'old',name:'旧造型',baseCharacterId:'cat'});script.shots=[{prompt:'<Picture 1>与<Picture 2>切换',frames:73,characterIds:['cat','old']}];script.assets=[{type:'wardrobe',name:'新造型',prompt:'红衣',shots:[1]},{type:'wardrobe',name:'摆件造型',prompt:'蓝衣',shots:[1],baseCharacterId:''}]");
  assert.equal(run('wardrobeAssetBase(script.assets[0],script.cast)'),'cat');
  assert.match(run('scriptMetadata(script,true)').text(),/同脸参考角色/);
  respond(()=>({status:'completed',artifacts:[{kind:'image',url:'/media/artifacts/variant.png',filename:'variant.png'}]}));
  run("assetImageSettings.engine='media'");
  await run('generateScriptAsset(script.assets[0])');
  assert.equal(calls.at(-1).body.job.capability,'image_to_image');assert.ok(calls.at(-1).body.files.image);
  assert.equal(run('script.cast[2].baseCharacterId'),'cat');
  assert.deepEqual(plain(run('script.shots[0].characterIds')),[run('script.cast[2].id')]);
  assert.equal(run('script.shots[0].prompt'),'<Picture 3>与<Picture 3>切换');
  await run('generateScriptAsset(script.assets[1])');
  assert.equal(calls.at(-1).body.job.capability,'text_to_image');assert.equal(run('script.cast[3].baseCharacterId'),undefined);
}));

test('Director quick test sends only active shot and refs, no transition or upscale; bible and family survive history',()=>withPhaseHarness(async({calls,configure,respond})=>{
  configure('script');
  run("script.cast.push({...script.cast[0],id:'variant',name:'造型',baseCharacterId:'cat'});script.shots=[{prompt:'<Picture 1>室内',frames:73,characterIds:['cat']},{prompt:'<Picture 2>室外',frames:124,characterIds:['variant'],transition:'cut'}];script.bible={setting:'室内'};script.notes='保持一致';toDirector(script.cast,script.shots,null,script);Object.assign(director,{videoModel:'h3_eros',width:832,height:480,seed:'42',upscale:true,loras:[{name:'test.safetensors',strength:0.6}]})");
  assert.match(run('directorView()').text(),/全局连续性圣经（对照参考）/);
  respond(()=>({status:'queued'}));await run('submitDirectorShotTest(director,1)');
  let b=calls.at(-1).body;
  assert.equal(b.taskLabel,'导演试拍 · 镜 2');assert.equal(b.job.profile,'h3md_ref_eros');assert.equal(b.job.seed,42);
  assert.deepEqual(b.job.loras,[{name:'test.safetensors',strength:0.6}]);assert.equal(b.job.width,832);assert.equal(b.job.height,480);
  assert.deepEqual(b.job.shots,[{prompt:'<Picture 1>室外',frames:124,images:['variant']}]);
  assert.deepEqual(Object.keys(b.files),['ref0']);assert.equal(b.upscale,undefined);assert.equal(b.workflowDraft.upscale,false);
  assert.equal(run('director.shots[1].transition'),'cut');
  await run('submitDirector(director,"导演模式")');b=calls.at(-1).body;
  assert.deepEqual(b.workflowDraft.bible,{setting:'室内'});assert.equal(b.workflowDraft.notes,'保持一致');assert.equal(b.workflowDraft.cast[1].baseCharacterId,'cat');
  context.contHistory={kind:'media',taskLabel:'导演模式',workflowDraft:b.workflowDraft,retry:{job:b.job}};
  await run('continueJob(contHistory)');assert.equal(run('director.cast[1].baseCharacterId'),'cat');assert.equal(run('director.bible.setting'),'室内');assert.equal(run('director.notes'),'保持一致');
  delete context.contHistory;
}));

test('continuity preflight flags all four rules and exposes safe one-click fixes',()=>withPhaseHarness(async({configure})=>{
  configure('director');
  run("director.cast.push({...director.cast[0],id:'v1',name:'蓝衣',baseCharacterId:'cat'},{...director.cast[0],id:'v2',name:'红衣',baseCharacterId:'cat'});director.shots=[{prompt:'室内 <Picture 1> <Picture 2> <Picture 3>',frames:73,characterIds:['cat','v1','v2']},{prompt:'街头',frames:73,characterIds:['v2']},{prompt:'承接上镜',frames:73,transition:'cut',characterIds:['v2']}];director.loras=[{name:'a',strength:0.7},{name:'b',strength:0.6}]");
  const findings=plain(run('analyzeDirectorContinuity(director.cast,director.shots,director.loras)'));
  assert.deepEqual(findings.map(f=>f.code),['variant_conflict','transition_mismatch','transition_mismatch','lora_face_drift']);
  assert.deepEqual(findings.slice(0,3).map(f=>f.action.value),['v2','cut','continue']);
  const preflight=run('directorContinuityCard(director).node');
  await caption(preflight,'保留最新造型')[0].listeners.click();
  assert.deepEqual(plain(run('director.shots[0].characterIds')),['v2']);assert.equal(run('director.shots[0].prompt'),'室内 <Picture 3> <Picture 3> <Picture 3>');
  await caption(preflight,'改为切镜')[0].listeners.click();assert.equal(run('director.shots[1].transition'),'cut');
  await caption(preflight,'改为连续')[0].listeners.click();assert.equal(run('director.shots[2].transition'),'continue');
  assert.equal(run("analyzeDirectorContinuity([{id:'cat',image:{}}],[{prompt:'脱下外套',characterIds:['cat']}],[])[0].code"),'wardrobe_no_variant');
  assert.equal(run("analyzeDirectorContinuity([{id:'v1',baseCharacterId:'cat'},{id:'v2',baseCharacterId:'cat'}],[{prompt:'同场景',characterIds:['v1','v2']}],[])[0].code"),'variant_conflict');
  assert.equal(run("analyzeDirectorContinuity([{id:'cat',image:{}}],[{prompt:'室内',characterIds:['cat']}],[{strength:0.91}])[0].code"),'lora_face_drift');
  assert.equal(run("analyzeDirectorContinuity([{id:'cat'}],[{prompt:'室内',characterIds:['cat']}],[{strength:0.9},{strength:0.3}]).length"),0);
}));

test('cross-cut time-of-day checks retain established periods, allow explicit jumps and append anchors in place',()=>withPhaseHarness(async({configure})=>{
  configure('director',{cast:[],loras:[]});
  run("director.shots=[{prompt:'雨夜街头',frames:73,characterIds:[]},{prompt:'人物走近',frames:73,characterIds:[]},{prompt:'室内房间，',frames:124,characterIds:[],transition:'cut'}]");
  const drift=()=>plain(run("analyzeDirectorContinuity(director.cast,director.shots,director.loras).filter(f=>f.code==='time_of_day_drift')"));
  const value='窗外保持漆黑夜色与湿润街灯，延续同一夜晚时段。';
  assert.deepEqual(drift(),[{level:'warn',code:'time_of_day_drift',shotIndex:2,message:'切镜未明确延续前段时段（如「夜晚/雨夜」），跨组并行渲染容易出现室内窗外变白天等天色穿帮。',action:{type:'append_time_anchor',shotIndex:2,value}}]);
  const card=run('directorContinuityCard(director).node');
  await caption(card,'补全时段锚点')[0].listeners.click();
  assert.equal(run('director.shots[2].prompt'),'室内房间。\n'+value);
  assert.equal(run('director.shots[2].transition'),'cut');assert.equal(run('director.shots[2].frames'),124);
  assert.deepEqual(drift(),[]);
  assert.equal(run('appendDirectorTimeAnchor(director.shots[2].prompt,'+JSON.stringify(value)+')'),'室内房间。\n'+value);
  const cases=[
    ['雨夜','窗外漆黑夜色',null],['夜晚','白天的房间','night'],['雨夜','次日进入房间',null],
    ['夜晚','第二天早晨',null],['黄昏','咖啡馆','dusk'],['白天','室内房间','day']
  ];
  for(const [first,last,expected] of cases){
    context.timeShots=[{prompt:first,characterIds:[]},{prompt:last,transition:'cut',characterIds:[]}];
    const findings=plain(run("analyzeDirectorContinuity([],timeShots,[]).filter(f=>f.code==='time_of_day_drift')"));
    assert.equal(findings.length,expected?1:0);
    if(expected)assert.match(findings[0].action.value,expected==='night'?/夜晚/:expected==='dusk'?/黄昏/:/白天/);
  }
  // A following cut without an anchor still inherits the last established
  // consistent period, and the append action resolves an explicit mismatch.
  run("director.shots[2].prompt='白天的房间'");
  assert.equal(drift().length,1);
  await caption(run('directorContinuityCard(director).node'),'补全时段锚点')[0].listeners.click();
  assert.deepEqual(drift(),[]);
  run("director.shots[2].prompt='次日进入房间';director.shots.push({prompt:'咖啡馆',transition:'cut',characterIds:[]})");
  assert.deepEqual(drift(),[]);
  delete context.timeShots;
}));

test('Director and both outline stages require positive visual prompting and universal environmental continuity',()=>{
  const prompts=[run('DIRECTOR_SCRIPT_SYSTEM'),run('SCRIPT_OUTLINE_SYSTEM'),run('scriptExpandFromOutlinePrompt("寻宝",[],10,2,"",false,parseScriptOutline("大纲"))')];
  for(const p of prompts)for(const rule of ['正向视觉表达（禁用否定词）','每镜画面 shot.prompt 严禁','领口敞开清爽','环境因果与可观察物理细节','可观察的物理表现与交互反馈','风吹发丝衣摆','自然环境声','同一空间锁定建筑结构、门窗方位、家具摆位、主光方向/色温','跨 cut 切镜重述时段与窗外天色','首句即正向锁定新空间的整体色调、光线明暗、背景布局与窗外天色','避免纯色人物参考图把新镜首帧拉灰','无人空镜（scene）与阶段造型（wardrobe）','一坐一站或有明显身高差的多人镜头','站立角色头顶留足空间、不切头','真实相对尺度与放置位置','避免尺度突变'])assert.ok(p.includes(rule),rule);
});

test('Director scripting requires native dialogue, forward movement, and shot-specific wardrobe ownership',()=>{
  const prompts=[run('DIRECTOR_SCRIPT_SYSTEM'),run('SCRIPT_OUTLINE_SYSTEM'),run('scriptExpandFromOutlinePrompt("寻宝",[],10,2,"",false,parseScriptOutline("大纲"))')];
  const dialogue=['原生对白与声景','每 4 秒约 8–15 字','安静无对白，仅自然环境声','直接写 <Picture k> 接动作','不要紧跟重复拼写角色中文名','人物朝向与前进方向矢量','镜头同步平稳后退跟拍','相邻 continue 镜头保持一致行进方向'];
  const assets=['type 为 wardrobe 专指已有角色在剧情换装','单独静物衣物/围巾标为 prop 而非 wardrobe','assets.shots 仅填写实际需要该资产的镜头号','左侧角色身后椅背','右侧角色椅背','跨镜不互换左右'];
  for(const p of prompts)for(const rule of [...dialogue,...assets])assert.ok(p.includes(rule),rule);
  const context=run('scriptContext("寻宝",[],60,0,"",false)');
  for(const rule of assets)assert.ok(context.includes(rule),rule);
  assert.match(context,/非首镜 continue 每次扣除 22 帧计算，cut 不扣帧/);
});

test('indoor-to-outdoor exit cues advise a cut without changing the shot',()=>{
  for(const cue of ['推门而出','走出','步出','回到室外','走上街头']){
    const shot={prompt:cue,characterIds:[],transition:'continue'};
    const input=[{prompt:'咖啡馆',characterIds:[]},shot];
    const result=plain(run('analyzeDirectorContinuity([],'+JSON.stringify(input)+',[])'));
    assert.equal(result[0].code,'transition_mismatch');
    assert.deepEqual(result[0].action,{type:'set_transition',shotIndex:1,value:'cut'});
    shot.transition='cut';
    assert.deepEqual(plain(run('analyzeDirectorContinuity([],'+JSON.stringify(input)+',[])')),[]);
  }
});

test('lower garment step gap warns once per missing transition and respects removal in either shot',()=>{
  const check=prompts=>plain(run("analyzeDirectorContinuity([],"+JSON.stringify(prompts.map(prompt=>({prompt,characterIds:[]})))+",[]).filter(f=>f.code==='garment_step_gap')"));
  const gap=check(['身穿长裤和衬衫，脱下衬衫置于椅背','黑色蕾丝内裤','环境空镜，长裤放在椅背','黑色蕾丝内裤，长裤放在椅背']);
  assert.deepEqual(gap,[{level:'warn',code:'garment_step_gap',shotIndex:1,message:'前镜仍穿着下装，但中间未交代脱下裤/裙的步骤即过渡到内层衣物，容易导致下装凭空消失，建议补写下装脱卸步骤。'}]);
  assert.deepEqual(check(['身穿长裤和衬衫，脱下衬衫，褪下长裤','黑色蕾丝内裤']),[]);
  assert.deepEqual(check(['身穿长裤和衬衫，脱下衬衫','褪下长裤置于椅背，黑色蕾丝内裤']),[]);
  assert.deepEqual(check(['身穿长裙','长裙滑落置于椅背','平角内裤']),[]);
  assert.equal(check(['穿着长裤并把衬衫脱下','黑色蕾丝内裤']).length,1);
  assert.deepEqual(check(['长裤','内裤','内裤，长裤放在椅背','换上西裤','三角内裤']).map(f=>f.shotIndex),[1,4]);
});

test('empty cutaways enter and return with one-click cut fixes without ping-pong',()=>withPhaseHarness(async({configure})=>{
  configure('director');
  run("director.shots=[{prompt:'人物坐在椅上',frames:73,characterIds:['cat']},{prompt:'特写空镜：玻璃水珠，无人物入画',frames:73,characterIds:[],transition:'continue'},{prompt:'承接上镜空镜氛围，人物起身',frames:73,characterIds:['cat'],transition:'continue'}];director.loras=[]");
  const findings=()=>plain(run("analyzeDirectorContinuity(director.cast,director.shots,[]).filter(f=>f.code==='transition_mismatch')"));
  assert.deepEqual(findings().map(f=>f.action),[
    {type:'set_transition',shotIndex:1,value:'cut'},{type:'set_transition',shotIndex:2,value:'cut'}]);
  assert.equal(findings()[1].message,'空镜与人物镜头切换建议使用切镜，避免 22 帧连续重叠导致人物生硬淡入或停顿。');
  await caption(run('directorContinuityCard(director).node'),'改为切镜')[0].listeners.click();
  assert.deepEqual(findings().map(f=>f.shotIndex),[2]);
  await caption(run('directorContinuityCard(director).node'),'改为切镜')[0].listeners.click();
  assert.deepEqual(findings(),[]);
  assert.equal(run('isCutawayShot(director.shots[2],director.cast)'),false);
  assert.equal(run("isCutawayShot({prompt:'玻璃水珠',characterIds:[]},director.cast)"),true);
  assert.equal(run("isCutawayShot({prompt:'场景空镜',characterIds:[]},[])"),true);
  assert.deepEqual(plain(run("analyzeDirectorContinuity([],[{prompt:'桌子',characterIds:[]},{prompt:'窗户',characterIds:[],transition:'continue'}],[])")),[]);
}));

test('long continue chains warn at shots 5 and 9, deduplicate cut suggestions, and fix in one click',()=>withPhaseHarness(async({configure})=>{
  configure('director',{cast:[],loras:[]});
  const setup=n=>run("director.shots=Array.from({length:"+n+"},(_,i)=>({prompt:'同一场景',frames:73,characterIds:[],...(i%2?{transition:'continue'}:{})}))");
  const findings=()=>plain(run('analyzeDirectorContinuity(director.cast,director.shots,director.loras)'));
  const chainWarnings=()=>findings().filter(f=>f.code==='long_continue_chain');
  setup(4);assert.deepEqual(chainWarnings(),[]);
  setup(5);assert.deepEqual(chainWarnings(),[{level:'warn',code:'long_continue_chain',shotIndex:4,
    message:'同一连续组已达 5 镜，后半段容易出现主体漂移出画或画质模糊；建议在此镜借换景别切镜，并共同绑定同一场景空镜与角色造型图。',
    action:{type:'set_transition',shotIndex:4,value:'cut'}}]);
  setup(8);
  const card=run('directorContinuityCard(director).node');
  assert.equal(caption(card,'改为切镜').length,1);
  await caption(card,'改为切镜')[0].listeners.click();
  assert.equal(run('director.shots[4].transition'),'cut');
  assert.deepEqual(chainWarnings(),[]);
  setup(9);assert.deepEqual(chainWarnings().map(f=>f.shotIndex),[4,8]);
  run("director.shots[4].prompt='镜头切至街头'");
  assert.deepEqual(findings().filter(f=>f.shotIndex===4).map(f=>f.code),['transition_mismatch']);
  assert.deepEqual(chainWarnings().map(f=>f.shotIndex),[8]);
}));

test('Director and both outline prompts require the same long-chain drift prevention rule',()=>{
  const rule='防长链漂移：同一场景连续 continue 镜头一般不超过 4 镜；更长同场景剧情可在第 4–5 镜处借景别或角度变化（如中景切中近景）插入一次 cut，继续共用同一场景空镜参考图，首帧主体直接位于画面中央，避免长链后半段主体出画或画质模糊。';
  for(const prompt of [run('DIRECTOR_SCRIPT_SYSTEM'),run('SCRIPT_OUTLINE_SYSTEM'),run('scriptExpandFromOutlinePrompt("寻宝",[],10,2,"",false,parseScriptOutline("大纲"))')])assert.ok(prompt.includes(rule));
});

test('Director and outline prompts specify each garment step and both cutaway boundaries',()=>{
  const prompts=[run('DIRECTOR_SCRIPT_SYSTEM'),run('SCRIPT_OUTLINE_SYSTEM'),run('scriptExpandFromOutlinePrompt("寻宝",[],10,2,"",false,parseScriptOutline("大纲"))')];
  for(const p of prompts)for(const rule of ['逐件写出每件外衣的完整脱卸步骤与放置去向','先脱上衣再解扣褪下长裤或裙装','严禁只演上衣脱卸而让下装在镜间凭空消失','进入空镜与从空镜切回人物镜头均须使用 transition: cut','避免 22 帧连续重叠导致人物在空镜中生硬淡入或停顿'])assert.ok(p.includes(rule),rule);
});

// Local trial output is ignored by git; when present, verify it without editing it.
const wardrobeCutbackFixture=path.join(__dirname,'..','outputs','wardrobe-cutback-trial','script_parsed.json');
test('real wardrobe-cutback trial detects Shot 2 garment gap and Shot 4 return cut',{skip:!fs.existsSync(wardrobeCutbackFixture)},()=>{
  const raw=fs.readFileSync(wardrobeCutbackFixture),{shots}=JSON.parse(raw.toString('utf8'));
  const cast=[...new Set(shots.flatMap(s=>s.characterIds))].map(id=>({id,name:id}));
  const findings=plain(run('analyzeDirectorContinuity('+JSON.stringify(cast)+','+JSON.stringify(shots)+',[])'));
  assert.deepEqual(findings.filter(f=>f.code==='garment_step_gap').map(f=>f.shotIndex),[1]);
  assert.ok(findings.some(f=>f.code==='transition_mismatch'&&f.shotIndex===3&&f.action?.value==='cut'));
  assert.deepEqual(fs.readFileSync(wardrobeCutbackFixture),raw);
});

test('preflight advises positive wording for negative visual prompts without changing shot or time-anchor fixes',()=>{
  const analyze=shots=>plain(run('analyzeDirectorContinuity([],'+JSON.stringify(shots)+',[])'));
  const bad=['绝非白天','不要出现灰色背景','不能出现多余人物','别出现围巾','不要围巾','没有围巾'];
  for(const prompt of bad){
    const shot={prompt,frames:73,transition:'continue',characterIds:[]};
    assert.deepEqual(analyze([shot]),[{level:'info',code:'negative_prompt_pitfall',shotIndex:0,message:'画面描述含否定/反向词，建议改写为正向可见特征（如「领口敞开清爽」），避免激活错误先验。'}]);
  }
  assert.deepEqual(analyze([{prompt:'领口敞开清爽，漆黑午夜窗玻璃映出暖黄吊灯',characterIds:[]}]),[]);
  const shots=[{prompt:'雨夜街头',characterIds:[]},{prompt:'不要出现灰色背景',transition:'cut',characterIds:[]}];
  const findings=analyze(shots);
  assert.deepEqual(findings.map(f=>f.code),['time_of_day_drift','negative_prompt_pitfall']);
  assert.equal(findings[0].action.value,'窗外保持漆黑夜色与湿润街灯，延续同一夜晚时段。');
  assert.doesNotMatch(findings[0].action.value,/绝非|不要|不能出现|别出现|没有/);
  assert.equal(shots[1].prompt,'不要出现灰色背景');
});

test('both premise composers render just one cast-name bar, insert at caret or append in preview, and track renames',()=>withPhaseHarness(async({configure})=>{
  try{
    for(const [target,view,placeholder] of [['script','scriptView()','故事创意、场景、情节'],['kids','kidsStory()','想讲一个什么故事？']]){
      configure(target,{cast:[],premise:'前后'});
      assert.equal(findClass(run(view),'cast-name-chips'),undefined);
      run(target+".cast=[{id:'blank',name:'   '}]");
      assert.equal(findClass(run(view),'cast-name-chips'),undefined);
      run(target+".cast.push({id:'cat',name:' 小猫 '},{id:'dog',name:'小狗'})");
      const pane=run(view),bars=cls(pane,'cast-name-chips'),bar=bars[0];
      assert.equal(bars.length,1);
      assert.deepEqual(bar.children.map(b=>b.textContent),['+ 小猫','+ 小狗']);
      const input=descendants(pane,'textarea').find(n=>n.placeholder===placeholder);
      const container=matchingNodes(pane,n=>n.children[1]===bar)[0];
      assert.equal(container.children[0].querySelector('textarea'),input);
      input.focus();input.setSelectionRange(1,1);
      let prevented=false;bar.children[0].listeners.pointerdown({preventDefault(){prevented=true;}});
      assert.ok(prevented);
      await bar.children[0].listeners.click();
      assert.equal(input.value,'前小猫后');assert.equal(input.selectionStart,3);
      assert.equal(run(target+'.premise'),'前小猫后');
      input.setSelectionRange(1,3);
      await bar.children[1].listeners.click();
      assert.equal(input.value,'前小狗后');
      context.document.activeElement=null;
      await bar.children[0].listeners.click();
      assert.equal(input.value,'前小狗后 小猫');
      input.value='**故事**';input.listeners.input();
      await findText(container,'预览渲染').listeners.click();
      await bar.children[1].listeners.click();
      assert.equal(input.hidden,true);
      assert.equal(run(target+'.premise'),'**故事** 小狗');
      assert.match(findClass(container,'prompt-rendered').text(),/小狗/);
      const nameInput=descendants(pane,'input').find(n=>n.value==='小狗');
      nameInput.value='小鹿';nameInput.listeners.input();
      assert.deepEqual(findClass(pane,'cast-name-chips').children.map(b=>b.textContent),['+ 小猫','+ 小鹿']);
    }
  }finally{context.document.activeElement=null;}
}));

test('duplicate-shot warning is a single conditional hint in both results and clears on edit',()=>withPhaseHarness(async({configure})=>{
  const shot=prompt=>({prompt,frames:73,characterIds:[]});
  const a='全景：她走过栅栏来到河边，弯腰拾起一块圆润的石头。';
  const b='远景：一列火车穿过树林，远处群山笼罩在雾气中。';
  for(const [target,view] of [['script','scriptView()'],['kids','kidsStory()']]){
    configure(target,{cast:[],structured:true,shots:[shot(a),shot(b)]});
    let pane=run(view),warning=findClass(pane,'duplicate-shot-warning');
    assert.ok(warning.hidden);assert.equal(warning.textContent,'');
    configure(target,{cast:[],structured:true,shots:[shot(a),shot(a.replace('全景','近景'))]});
    pane=run(view);warning=findClass(pane,'duplicate-shot-warning');
    assert.equal(cls(pane,'duplicate-shot-warning').length,1);
    assert.equal(warning.hidden,false);assert.match(warning.textContent,/镜 1 \/ 2.*深度思考.*切换模型.*微调/);
    if(target==='script'){
      const card=matchingNodes(pane,n=>n.children.includes(warning))[0];
      assert.equal(card.children[card.children.indexOf(warning)-1].textContent,'已解析结构化分镜');
    }
    const editor=descendants(pane,'textarea').filter(n=>n.placeholder==='画面描述 · 景别、动作、环境与镜头运动')[1];
    editor.value=b;editor.listeners.input();
    assert.ok(warning.hidden);assert.equal(warning.textContent,'');
  }
}));

test('director and kids script requests use task system prompts in both engines; only Codex receives images',()=>withPhaseHarness(async({calls,prepared,configure})=>{
  for(const [target,engine] of [['script','codex'],['script','llm'],['kids','codex'],['kids','llm']]){
    configure(target,{text:{engine,model:engine==='codex'?'known':'local',manual:true,maxTokens:2048,twoStage:true,system:''}});
    run(`${target}.cast.push({id:'no-image',name:'无图角色',description:'蓝衣'}, {id:'dog',name:'狗',prompt:'红围巾',image:fileAsset(new Blob(['dog'],{type:'image/png'}),'dog.png')})`);
    await run('generateScriptWorkflow('+target+')');
    const {route,body}=calls.at(-1),system=run(target==='script'?'DIRECTOR_SCRIPT_SYSTEM':'KIDS_SCRIPT_SYSTEM');
    assert.equal(body.taskLabel,target==='script'?'剧本生成':'小朋友扩展剧情');
    assert.equal(body.workflowDraft.text.twoStage,true);
    assert.equal(body.workflowDraft.cast[0].description,'橙色毛发');
    if(engine==='codex'){
      assert.equal(route,'codex/submit');assert.equal(body.mode,'text');assert.equal(body.instructions,system);
      assert.deepEqual(body.images.map(a=>a.name),['<Picture 1> 猫','<Picture 3> 狗']);
      assert.deepEqual(body.images.map(a=>a.dataBase64),['cat','dog'].map(v=>Buffer.from('prepared:'+v).toString('base64')));
      assert.deepEqual(body.draftFiles,{});
      assert.equal(body.workflowDraft.cast[2].slot,'<Picture 3> 狗');
      assert.match(body.prompt,/红围巾/);
    }else{
      assert.equal(route,'media/submit');assert.equal(body.kind,'llm');assert.equal(body.job.system_prompt,system);
      assert.equal(body.files,undefined);assert.equal(body.images,undefined);
      assert.equal(body.draftFiles.cast0.mime,'image/png');
      assert.match(body.job.prompt,/红围巾/);assert.match(body.job.prompt,/橙色毛发/);
    }
  }
  assert.equal(prepared.length,4);
}));

test('two-stage workflow submits outline before expansion, preserves metadata, reuses images and applies override',()=>withPhaseHarness(async({calls,prepared,configure,respond})=>{
  const bible={setting:'窗户朝东'},assets=[{type:'prop',name:'钥匙',prompt:'铜钥匙',shots:[2]}];
  const outline={title:'规划',bible,assets,acts:[{shot_range:[1,8],goal:'寻钥匙',key_beats:[{shot:1,beat:'开门'}]}]};
  const final={title:'分镜',shots:[{prompt:'<Picture 1>开门',frames:158,transition:'continue'},{prompt:'拾起钥匙',frames:158,transition:'cut'}],notes:'保持暖光'};
  for(const [target,engine] of [['script','codex'],['kids','llm']]){
    configure(target,{seconds:150,count:16,text:{engine,model:engine==='codex'?'known':'local',manual:true,maxTokens:512,system:' 自定义分镜规则 ',twoStage:true}});
    const before=calls.length;
    respond((route,body)=>({status:'completed',result:{text:JSON.stringify(body.taskLabel==='剧本规划'?outline:final)}}));
    const result=plain(await run('generateScriptWorkflow('+target+')'));
    const [stage1,stage2]=calls.slice(before).map(c=>c.body);
    assert.equal(calls.length-before,2);assert.equal(stage1.taskLabel,'剧本规划');
    assert.equal(stage2.taskLabel,target==='script'?'剧本生成':'小朋友扩展剧情');
    assert.equal(stage1.instructions??stage1.job.system_prompt,run('SCRIPT_OUTLINE_SYSTEM'));
    assert.equal(stage2.instructions??stage2.job.system_prompt,'自定义分镜规则');
    assert.match(stage2.prompt??stage2.job.prompt,/窗户朝东/);assert.match(stage2.prompt??stage2.job.prompt,/开门/);
    assert.deepEqual(stage2.workflowDraft.outline.bible,bible);assert.equal(stage2.workflowDraft.text.maxTokens,16384);
    assert.deepEqual(result.bible,bible);assert.deepEqual(result.assets,assets);assert.equal(result.notes,'保持暖光');
    if(engine==='codex')assert.deepEqual(stage1.images,stage2.images);
    else{assert.equal(stage1.job.max_tokens,16384);assert.equal(stage2.job.max_tokens,16384);assert.equal(stage2.files,undefined);}
  }
  assert.equal(prepared.length,1);
}));

test('two-stage opt-out, raw outline fallback, cancellation and failure stop correctly',()=>withPhaseHarness(async({calls,configure,respond})=>{
  configure('script',{seconds:60,count:8,text:{engine:'codex',model:'known',manual:true,maxTokens:2048,twoStage:false}});
  await run('generateScriptWorkflow(script)');
  assert.deepEqual(calls.map(c=>c.body.taskLabel),['剧本生成']);
  assert.equal(calls[0].body.workflowDraft.text.maxTokens,8192);
  configure('script',{seconds:60,count:8});
  respond((route,body)=>({status:'completed',result:{text:body.taskLabel==='剧本规划'?'部分大纲 {格式出错':'{"shots":[{"prompt":"开门"}]}'}}));
  await run('generateScriptWorkflow(script)');
  assert.match(calls.at(-1).body.prompt,/部分大纲/);
  for(const status of ['failed','cancelled','needs_input']){
    configure('script',{seconds:60,count:8});
    respond(()=>({status,errorMessage:'规划停止'}));
    const before=calls.length;
    await assert.rejects(run('generateScriptWorkflow(script)'),/规划停止|已取消/);
    assert.equal(calls.length,before+1);assert.equal(run('scriptRuns.has(script)'),false);
  }
  // A queued Stage 1 must not submit Stage 2 until its result is terminal.
  configure('script',{seconds:60,count:8});
  respond(()=>({status:'queued'}));
  const before=calls.length,pending=run('generateScriptWorkflow(script)');
  for(let i=0;i<50&&!run('waiting.size');i++)await new Promise(resolve=>setImmediate(resolve));
  assert.equal(calls.length,before+1);
  run('scriptRuns.get(script).stop=true');
  const id='phase-'+calls.length;
  context.phaseCompleted={localId:id,status:'completed',result:{text:'{"acts":[]}'}};
  run('rememberJob(phaseCompleted);var phaseCallback=waiting.get(phaseCompleted.localId);waiting.delete(phaseCompleted.localId);phaseCallback(phaseCompleted)');
  assert.equal(await pending,null);assert.equal(calls.length,before+1);assert.equal(run('scriptRuns.has(script)'),false);
}));

test('Stage 2 history action is offered only for completed workflow plans with nonblank text',()=>withPhaseHarness(async()=>{
  const valid={localId:'plan',engineTag:'workflow',kind:'codex',status:'completed',taskLabel:'剧本规划',result:{text:' 大纲 '}};
  const label='继续生成阶段 2 分镜';
  for(const [job,eligible] of [[valid,true],...[
    {status:'running'},{status:'failed'},{status:'cancelled'},{taskLabel:'剧本生成'},{taskLabel:'小朋友扩展剧情'},
    {engineTag:'codex'},{result:{}},{result:{text:'  \n '}},{result:{text:42}},{result:null}
  ].map(patch=>[{...valid,...patch},false])]){
    context.phaseHistory=job;
    assert.equal(run('canContinueStage2(phaseHistory)'),eligible);
    const actions=caption(run('jobActions(phaseHistory)'),label);
    assert.equal(actions.length,Number(eligible));
    if(eligible)assert.equal(actions[0].className,'primary compact');
    run('showJob(phaseHistory)');
    const detail=caption(byId('dialog'),label);
    assert.equal(detail.length,Number(eligible));
    if(eligible)assert.equal(detail[0].className,'primary');
  }
}));

test('one-click Stage 2 restores either composer and references, skips planning even with two-stage disabled',()=>withPhaseHarness(async({calls,respond})=>{
  const bible={setting:'窗户朝东'},assets=[{name:'铜钥匙',type:'prop',prompt:'铜钥匙',shots:[1]}];
  const raw=JSON.stringify({bible,assets,acts:[{goal:'打开门'}]});
  const label='继续生成阶段 2 分镜';
  for(const [target,engine] of [['script','codex'],['kids','llm']]){
    const before=calls.length,model=engine==='codex'?'known':'local';
    context.phaseHistory={localId:'plan-'+target,engineTag:'workflow',kind:engine,status:'completed',taskLabel:'剧本规划',
      workflowDraft:{tab:target,kidsTab:'story',target:'director',premise:'寻找钥匙',style:'暖光',seconds:10,count:2,
        text:{engine,model,manual:true,twoStage:false,system:'定制规则'},cast:[{id:'cat',name:'猫',description:'橙毛',draftSlot:'cast0'}]},
      draftReferences:[{slot:'cast0',name:'cat.png',filename:'cat.png',blob:new Blob(['cat'],{type:'image/png'}),mime:'image/png'}],
      result:{text:raw}};
    respond(()=>({status:'completed',result:{text:'{"shots":[{"prompt":"<Picture 1>打开门","frames":124}]}'}}));
    await run('continueJob(phaseHistory)');
    assert.equal(run('workflowTab'),target);
    assert.equal(run(target+'.premise'),'寻找钥匙');
    assert.equal(run(target+'.text.model'),model);
    assert.equal(run(target+'.text.twoStage'),false);
    assert.equal(run(target+'.cast[0].description'),'橙毛');
    assert.equal(run(target+'.cast[0].image.blob.size'),3);
    assert.equal(run('matchingScriptOutline('+target+').raw'),raw);
    assert.equal(caption(run(target==='script'?'scriptView()':'kidsStory()'),'基于已有规划继续阶段 2').length,1);
    if(target==='script'){
      const actions=run('jobActions(phaseHistory)');
      await caption(actions,label)[0].listeners.click();
    }else{
      run('showJob(phaseHistory)');
      await caption(byId('dialog'),label)[0].listeners.click();
      assert.equal(byId('dialog').open,false);
    }
    assert.equal(calls.length,before+1);
    const body=calls.at(-1).body;
    assert.equal(body.taskLabel,target==='script'?'剧本生成':'小朋友扩展剧情');
    assert.match(body.prompt??body.job.prompt,/阶段 2：.*阶段 1/);
    assert.match(body.prompt??body.job.prompt,/打开门/);
    assert.equal(body.instructions??body.job.system_prompt,'定制规则');
    assert.deepEqual(body.workflowDraft.outline.bible,bible);
    assert.deepEqual(body.workflowDraft.outline.assets,assets);
    assert.deepEqual(plain(run(target+'.bible')),bible);
    assert.deepEqual(plain(run(target+'.assets')),assets);
    assert.equal(body.workflowDraft.cast[0].id,'cat');
    if(engine==='codex')assert.equal(body.images[0].name,'<Picture 1> 猫');
    else assert.equal(body.draftFiles.cast0.data,Buffer.from('cat').toString('base64'));
    assert.equal(caption(run(target==='script'?'scriptView()':'kidsStory()'),'基于已有规划继续阶段 2').length,0);
    run(target==='script'?'scriptRuns.set(script,{})':'scriptRuns.set(kids,{})');
    await assert.rejects(run('continueStage2FromJob(phaseHistory)'),/等待当前/);
    run('scriptRuns.clear();assetRuns.add({})');
    await assert.rejects(run('continueStage2FromJob(phaseHistory)'),/等待当前/);
    run('assetRuns.clear()');
    assert.equal(calls.length,before+1);
  }
}));

test('failed Stage 2 leaves a matching plan across model/engine changes but not core draft edits',()=>withPhaseHarness(async({calls,configure,respond})=>{
  const raw='{"bible":{"setting":"木屋"},"assets":[{"name":"钥匙","prompt":"铜钥匙"}],"acts":[{"goal":"寻宝"}]}';
  for(const [target,code] of [['script','BUSY'],['kids','EMPTY']]){
    configure(target,{seconds:60,count:8,text:{...plain(run('textDefaults()')),engine:'llm',model:'122b-rprmax'}});
    run("state.llmCatalog.models=[{id:'122b-rprmax',ready:true,runnable:true},{id:'122b-abliterix',ready:true,runnable:true}]");
    respond((route,body)=>body.taskLabel==='剧本规划'?{status:'completed',result:{text:raw}}:{status:'failed',errorMessage:code});
    const before=calls.length;
    await assert.rejects(run('generateScriptWorkflow('+target+')'),new RegExp(code));
    assert.equal(calls.length,before+2);
    assert.equal(run(target+'.lastOutline.outline.raw'),raw);
    const view=target==='script'?'scriptView()':'kidsStory()',label='基于已有规划继续阶段 2';
    run(target+'.text.model="122b-abliterix";'+target+'.text.thinking=true');
    assert.equal(caption(run(view),label).length,1);
    run(target+'.text.engine="codex"');
    assert.ok(run('matchingScriptOutline('+target+')'));
    run(target+'.text.engine="llm"');
    for(const [field,change] of [['premise','"新故事"'],['seconds','180'],['count','20'],['cast','[]'],...(target==='script'?[['style','"冷光"'],['target','"kids"']]:[])]){
      run('var savedCoreField='+target+'.'+field+';'+target+'.'+field+'='+change);
      assert.equal(run('matchingScriptOutline('+target+')'),null);
      assert.equal(caption(run(view),label).length,0);
      run(target+'.'+field+'=savedCoreField');
    }
    run('var savedImage='+target+'.cast[0].image;'+target+'.cast[0].image=fileAsset(new Blob(["replacement"],{type:"image/png"}),"cat.png")');
    assert.equal(run('matchingScriptOutline('+target+')'),null);
    run(target+'.cast[0].image=savedImage');
    const pane=run(view);
    const premise=descendants(pane,'textarea').find(n=>n.placeholder===(target==='script'?'故事创意、场景、情节':'想讲一个什么故事？'));
    const original=premise.value;
    premise.value='';premise.listeners.input();
    assert.equal(caption(pane,label).length,0);
    premise.value=original;premise.listeners.input();
    respond(()=>({status:'completed',result:{text:'{"shots":[{"prompt":"找到钥匙"}]}'}}));
    await caption(pane,label)[0].listeners.click();
    assert.equal(calls.length,before+3);
    assert.equal(calls.at(-1).body.job.profile,'122b-abliterix');
    assert.match(calls.at(-1).body.job.prompt,/阶段 2：/);
    assert.equal(run(target+'.bible.setting'),'木屋');
    assert.equal(run(target+'.assets[0].name'),'钥匙');
  }
}));

test('IP discovery sends built-in or overridden system prompt to selected text engine',()=>withPhaseHarness(async({calls,respond})=>{
  respond(()=>({status:'completed',result:{text:'{"ip":"Pony","characters":[{"name":"Hero","appearance":"blue"}]}'}}));
  for(const [engine,system] of [['llm',''],['codex',' 自定义角色提示词 ']]){
    context.ipConfig={engine,system,manual:true,model:engine==='llm'?'local':'known',maxTokens:2048};
    run("Object.assign(kids,{ipName:'Pony',discovering:false,discoverText:{...textDefaults(),...ipConfig}})");
    await run('discoverIp()');
    const body=calls.at(-1).body;
    assert.equal(body.instructions??body.job.system_prompt,system.trim()||run('IP_ROSTER_SYSTEM'));
    assert.equal(body.taskLabel,'IP 角色发现');assert.equal(body.files,undefined);
  }
}));

test('script asset image prompts remove portrait clauses and picture markers',()=>{
  const scene='空镜场景摄影，画面中完全无人、无人物、无动物（empty scene, no people, no person, no characters）：';
  const sceneEnd='。清晰环境实景，无人物入画，无文字水印。';
  const prop='纯静物道具独立展示，完全无人、无手、无人物（isolated object only, no people, no hands）：';
  const propEnd='。干净中性背景，无文字水印。';
  const build=(type,prompt)=>run('buildScriptAssetImagePrompt('+JSON.stringify(type)+','+JSON.stringify(prompt)+')');
  assert.equal(build('scene','温馨卧室一角，米色墙面，木地板，柔和的暖色灯光，背景虚化，适合人物居中构图'),
    scene+'温馨卧室一角，米色墙面，木地板，柔和的暖色灯光'+sceneEnd);
  assert.equal(build('prop','复古深木色扶手椅，坐垫柔软，作为 <Picture 1> 的主要落座支撑点'),prop+'复古深木色扶手椅，坐垫柔软'+propEnd);
  assert.equal(build('scene',' ，、木桌 <picture\t2>，人物居中构图；供 <Picture 3> 使用。蓝窗，\n 柔和   暖光，，。 '),scene+'木桌，蓝窗，柔和 暖光'+sceneEnd);
  assert.equal(build('prop','铜钥匙，供角色使用。'),prop+'铜钥匙'+propEnd);
  assert.equal(build('wardrobe','蓝色布衣，<Picture 1>适合人物居中构图。'),'纯服装/造型参考展示，无文字水印：蓝色布衣，适合人物居中构图。');
  assert.equal(build('other','  <Picture 4>铜钥匙。 '),'铜钥匙，无文字水印。');
  assert.equal(build(null,null),'无文字水印。');
  assert.doesNotMatch(build('scene','，背景虚化。'),/：。/);
});

test('all script contexts and systems forbid portrait language in scene and prop assets with Android parity',()=>{
  const rule='两类资产 prompt 严禁出现「人物」「角色」「背景虚化」「适合人物居中」或 <Picture k>';
  const systems=['DIRECTOR_SCRIPT_SYSTEM','KIDS_SCRIPT_SYSTEM','SCRIPT_OUTLINE_SYSTEM'];
  const prompts=[...systems.map(name=>run(name)),run('scriptPrompt("寻宝",[],10,2,"",false)'),run('scriptPrompt("寻宝",[],10,2,"",true)'),
    run('scriptOutlinePrompt("寻宝",[],10,2,"",false)'),run('scriptExpandFromOutlinePrompt("寻宝",[],10,2,"",false,parseScriptOutline("大纲"))')];
  for(const prompt of prompts){
    assert.ok(prompt.includes(rule));assert.ok(prompt.includes('scene 的 prompt 只描述空镜环境'));assert.ok(prompt.includes('prop 只描述独立静物'));
  }
  const javaPath=path.join(__dirname,'..','app','src','main','java','com','wayne','prismtask','WorkflowProtocol.java');
  if(fs.existsSync(javaPath)){
    const java=fs.readFileSync(javaPath,'utf8').replaceAll('\r\n','\n');
    for(const name of systems){
      const marker=name+' = """\n',start=java.indexOf(marker)+marker.length,end=java.indexOf('\n      """.stripTrailing();',start);
      assert.ok(start>marker.length&&end>start);
      assert.equal(java.slice(start,end).split('\n').map(line=>line.replace(/^      /,'')).join('\n'),run(name));
    }
    const assetRule=prompts[3].split('\n').find(line=>line.includes(rule)).split('assets 中 type 为 scene')[1];
    assert.ok(java.includes('assets 中 type 为 scene'+assetRule+'").toString()'));
  }
});

test('asset cards generate references with either image engine and bind the generated slot into h3md_ref',()=>withPhaseHarness(async({calls,configure,respond})=>{
  configure('script');
  run(`Object.assign(script,{title:'分镜',structured:true,bible:{setting:'木房间',lighting_palette:'暖光',wardrobe_arc:'蓝衣',continuity_rules:['不跨轴']},notes:'注意道具',
    assets:[{type:'scene',name:'房间',prompt:'暖光木房间，背景虚化，适合人物居中构图',shots:[2]},{type:'prop',name:'钥匙',prompt:'铜钥匙，供 <Picture 1> 使用',shots:[1]}],
    shots:[{prompt:'<Picture 1>找钥匙',frames:73,characterIds:['cat'],transition:'continue'},{prompt:'空镜',frames:73,characterIds:[],transition:'cut'}]})`);
  const pane=run('scriptView()');
  assert.match(pane.text(),/场景布局.*光影色调.*服装演变.*连续性约束/);
  assert.match(pane.text(),/注意道具/);assert.match(pane.text(),/连续.*切镜/);
  assert.equal(caption(pane,'复制提示词').length,2);
  assert.equal(caption(pane,'生成并加入参考槽位').length,2);
  respond(()=>({status:'completed',artifacts:[{kind:'image',url:'/media/artifacts/asset.png',filename:'asset.png'}]}));
  run("Object.assign(assetImageSettings,{engine:'media',profile:'flux'})");
  await run('generateScriptAsset(script.assets[0])');
  assert.equal(calls.at(-1).route,'media/submit');assert.equal(calls.at(-1).body.job.capability,'text_to_image');
  assert.equal(calls.at(-1).body.job.profile,'flux');
  assert.equal(calls.at(-1).body.job.prompt,run('buildScriptAssetImagePrompt(script.assets[0].type,script.assets[0].prompt)'));
  assert.equal(run('script.assets[0].prompt'),'暖光木房间，背景虚化，适合人物居中构图');
  assert.equal(run('script.cast.length'),2);assert.match(run('script.shots[1].prompt'),/<Picture 2>/);
  assert.doesNotMatch(run('script.shots[0].prompt'),/<Picture 2>/);
  run("Object.assign(assetImageSettings,{engine:'codex',model:'known',manual:true})");
  await run('generateScriptAsset(script.assets[1])');
  assert.equal(calls.at(-1).route,'codex/submit');assert.equal(calls.at(-1).body.mode,'image');
  assert.equal(calls.at(-1).body.prompt,run('buildScriptAssetImagePrompt(script.assets[1].type,script.assets[1].prompt)'));
  assert.equal(run('script.assets[1].prompt'),'铜钥匙，供 <Picture 1> 使用');
  assert.equal(run('script.cast.length'),3);assert.match(run('script.shots[0].prompt'),/<Picture 3>/);
  await assert.rejects(run('generateScriptAsset(script.assets[1])'),/已加入/);
  run('toDirector(script.cast,script.shots)');
  respond(()=>({status:'queued'}));
  await run('submitDirector(director,"导演模式")');
  const job=calls.at(-1).body.job;
  assert.equal(job.profile,'h3md_ref');assert.equal(job.characters.length,3);
  assert.deepEqual(job.shots[0].images,[job.characters[0].id,job.characters[2].id]);
  assert.deepEqual(job.shots[1].images,[job.characters[1].id]);
  assert.match(job.shots[0].prompt,/<Picture 2>/); // global 3 becomes shot-local 2
  assert.match(job.shots[1].prompt,/<Picture 1>/); // global 2 becomes shot-local 1
  assert.deepEqual(Object.keys(calls.at(-1).body.files),['ref0','ref1','ref2']);
  run("script.cast=Array.from({length:8},(_,i)=>({id:'slot'+i,name:'角色'+i}));script.assets.push({name:'多余',prompt:'多余',type:'prop'})");
  await assert.rejects(run('generateScriptAsset(script.assets[2])'),/最多八个/);
  assert.ok(caption(run('scriptView()'),'生成并加入参考槽位').every(b=>b.disabled));
}));

test('history replay restores Codex custom instructions and stage-two bible/assets without mistaking outline for shots',()=>withPhaseHarness(async()=>{
  context.phaseHistory={kind:'codex',engineTag:'workflow',taskLabel:'剧本生成',status:'completed',
    workflowDraft:{tab:'script',target:'director',premise:'题材',style:'风格',seconds:60,count:8,
      text:{engine:'codex',model:'known',system:'自定义',twoStage:false},cast:[{id:'cat',name:'猫',description:'橙毛',slot:'<Picture 1> 猫'}],
      outline:{bible:{setting:'木屋'},assets:[{name:'木屋',type:'scene',prompt:'木屋'}]}},
    references:[{name:'<Picture 1> 猫',url:'/media/references/cat.jpg',mime:'image/jpeg',filename:'cat.jpg'}],
    result:{text:'{"shots":[{"prompt":"<Picture 1>","frames":73,"transition":"continue"}]}'}};
  await run('continueJob(phaseHistory)');
  assert.equal(run('script.cast[0].description'),'橙毛');assert.ok(run('script.cast[0].image.blob'));
  assert.equal(run('script.text.system'),'自定义');assert.equal(run('script.text.twoStage'),false);
  assert.equal(run('script.bible.setting'),'木屋');assert.equal(run('script.assets[0].name'),'木屋');
  context.phaseHistory={...context.phaseHistory,taskLabel:'剧本规划',workflowDraft:{...context.phaseHistory.workflowDraft,tab:'kids',kidsTab:'story'},result:{text:'{"acts":[{"goal":"计划"}]}'}};
  await run('continueJob(phaseHistory)');
  assert.equal(run('workflowTab'),'kids');assert.equal(run('kids.shots.length'),0);
  await run('continueJob({kind:"codex",retry:{mode:"text",model:"known",prompt:"hello",instructions:"custom"}})');
  assert.equal(run('codex.instructions'),'custom');
}));

test('Codex create forwards trimmed instructions and omits blank overrides',()=>withPhaseHarness(async({calls})=>{
  for(const mode of ['text','image','vision']){
    context.phaseCreate={model:'known',manual:true,mode,prompt:'hello',instructions:'  规则  ',images:[]};
    await run('submitCodex(phaseCreate)');
    assert.equal(calls.at(-1).body.instructions,'规则');
  }
  await run("submitCodex({...phaseCreate,instructions:'  '})");
  assert.equal(Object.hasOwn(calls.at(-1).body,'instructions'),false);
}));

test('duration and shot-count controls raise max tokens immediately in the workflow draft',()=>withPhaseHarness(async({configure})=>{
  configure('script',{seconds:10,count:2});
  await caption(run('durationControls(script)'),'1 分钟')[0].listeners.click();
  assert.equal(run('script.text.maxTokens'),8192);
  await caption(run('shotCountControls(script)'),'20')[0].listeners.click();
  assert.equal(run('script.text.maxTokens'),16384);
  assert.match(run('twoStageControls(script).text()'),/将先规划全局圣经/);
  run('script.text.twoStage=false');
  assert.match(run('twoStageControls(script).text()'),/直接生成逐镜分镜/);
}));

test('Codex reference preparation retries oversize images at smaller dimensions and never sends them unbounded',()=>withPhaseHarness(async({configure,calls})=>{
  configure('script');
  const sizes=[];
  context.phaseOversize=async(blob,pixels,edge)=>{
    sizes.push([pixels,edge]);
    return new Blob([new Uint8Array(pixels===3000000?6*1048576:20)],{type:'image/jpeg'});
  };
  run('imagePrepared=phaseOversize');
  await run('generateScriptWorkflow(script)');
  assert.deepEqual(sizes,[[3000000,3072],[1000000,1536]]);
  assert.equal(Buffer.from(calls[0].body.images[0].dataBase64,'base64').length,20);
  context.phaseOversize=async()=>new Blob([new Uint8Array(6*1048576)],{type:'image/jpeg'});
  run('imagePrepared=phaseOversize');
  await assert.rejects(run('generateScriptWorkflow(script)'),/无法准备 <Picture 1>/);
  assert.equal(calls.length,1);assert.equal(run('scriptRuns.size'),0);
}));

test('failed reference image generation leaves cast and shots unchanged',()=>withPhaseHarness(async({configure,respond,calls})=>{
  configure('script');
  run("script.assets=[{name:'钥匙',prompt:'铜钥匙',type:'prop',shots:[1]}];script.shots=[{prompt:'<Picture 1>找钥匙',frames:73,characterIds:['cat']}];assetImageSettings.engine='media'");
  respond(()=>({status:'failed',errorMessage:'生图失败'}));
  await assert.rejects(run('generateScriptAsset(script.assets[0])'),/生图失败/);
  assert.equal(calls.length,1);assert.equal(run('script.cast.length'),1);
  assert.deepEqual(plain(run('script.shots[0].characterIds')),['cat']);
  assert.equal(run('assetRuns.size'),0);
}));

test('reference assets reserve slots synchronously and serialize only submissions while inference runs in parallel',()=>withPhaseHarness(async({configure,respond,calls})=>{
  configure('script');
  run("script.cast.push(...Array.from({length:5},(_,i)=>({id:'ref'+i,name:'角色'+i})));script.assets=[{name:'房间',type:'scene',prompt:'暖光木房间',shots:[1]},{name:'钥匙',type:'prop',prompt:'铜钥匙',shots:[2]},{name:'床',type:'prop',prompt:'木床',shots:[1]}];script.shots=[{prompt:'<Picture 1>走进房间',frames:73,characterIds:['cat']},{prompt:'<Picture 1>找钥匙',frames:73,characterIds:['cat']}];assetImageSettings.engine='media'");
  const until=async predicate=>{for(let i=0;i<50&&!predicate();i++)await new Promise(resolve=>setImmediate(resolve));assert.ok(predicate());};
  let releaseFirst;
  respond(()=>calls.length===1?new Promise(resolve=>{releaseFirst=resolve;}):{status:'queued'});
  const first=run('generateScriptAsset(script.assets[0])');
  assert.equal(run('assetRuns.size'),1);
  assert.equal(run('remainingAssetSlots()'),1);
  const activeView=run('scriptMetadata(script,true)');
  assert.equal(caption(activeView,'正在生成…').length,1);
  assert.equal(caption(activeView,'正在生成…')[0].disabled,true);
  assert.equal(caption(activeView,'生成并加入参考槽位').filter(b=>!b.disabled).length,2);
  assert.match(activeView.text(),/正在并行生成 1 张参考图/);
  const second=run('generateScriptAsset(script.assets[1])');
  assert.equal(run('assetRuns.size'),2);assert.equal(run('remainingAssetSlots()'),0);
  await assert.rejects(run('generateScriptAsset(script.assets[2])'),/最多八个/);
  await assert.rejects(run('generateScriptAsset(script.assets[1])'),/请等待/);
  assert.throws(()=>run("addCast(script,{id:'extra',name:'多余'})"),/最多八位/);
  await until(()=>calls.length===1&&typeof releaseFirst==='function');
  assert.equal(run('submitRunning'),true);
  releaseFirst({status:'queued'});
  await until(()=>calls.length===2&&run("waiting.has('phase-1')&&waiting.has('phase-2')"));
  assert.equal(run('submitRunning'),false);
  assert.equal(run('script.cast.length'),6); // Both accepted, neither inference completed.
  assert.equal(calls[0].body.job.prompt,run('buildScriptAssetImagePrompt("scene","暖光木房间")'));
  assert.equal(calls[1].body.job.prompt,run('buildScriptAssetImagePrompt("prop","铜钥匙")'));
  // Finish out of order; reservations and Picture tags must follow actual append order.
  context.assetCompleted={localId:'phase-2',status:'completed',artifacts:[{kind:'image',url:'/media/artifacts/second.png'}]};
  run("rememberJob(assetCompleted);{const cb=waiting.get(assetCompleted.localId);waiting.delete(assetCompleted.localId);cb(assetCompleted)}");
  await second;
  assert.equal(run('script.cast.length'),7);assert.equal(run('assetRuns.size'),1);
  assert.match(run('script.shots[1].prompt'),/<Picture 7>/);
  context.assetCompleted={localId:'phase-1',status:'completed',artifacts:[{kind:'image',url:'/media/artifacts/first.png'}]};
  run("rememberJob(assetCompleted);{const cb=waiting.get(assetCompleted.localId);waiting.delete(assetCompleted.localId);cb(assetCompleted)}");
  await first;
  assert.equal(run('script.cast.length'),8);assert.equal(run('assetRuns.size'),0);
  assert.match(run('script.shots[0].prompt'),/<Picture 8>/);
  assert.equal(run('script.shots[0].characterIds.includes(script.assets[0].castId)'),true);
  assert.equal(run('script.shots[1].characterIds.includes(script.assets[1].castId)'),true);
  assert.equal(run('script.assets[2].castId'),undefined);assert.equal(calls.length,2);
  delete context.assetCompleted;
}));

test('parallel generate-all caps at available slots and reports partial failure without losing successful wardrobe binding',()=>withPhaseHarness(async({configure,respond,calls})=>{
  configure('script');
  run("script.cast.push(...Array.from({length:5},(_,i)=>({id:'ref'+i,name:'角色'+i})));script.assets=[{name:'窗户',type:'scene',prompt:'木窗',shots:[1]},{name:'蓝衣',type:'wardrobe',prompt:'蓝色衬衣',shots:[2],baseCharacterId:'cat'},{name:'钥匙',type:'prop',prompt:'铜钥匙',shots:[1]}];script.shots=[{prompt:'<Picture 1>看窗户',frames:73,characterIds:['cat']},{prompt:'<Picture 1>站立',frames:73,characterIds:['cat']}];assetImageSettings.engine='media'");
  respond(()=>{if(calls.length===1)throw Error('提交失败');return {status:'completed',artifacts:[{kind:'image',url:'/media/artifacts/variant.png'}]};});
  const view=run('scriptMetadata(script,true)');
  const batch=caption(view,'一键并行生成全部（2 张）')[0];
  assert.ok(batch&&!batch.disabled);
  await batch.listeners.click();
  assert.equal(calls.length,2); // HTTP submission failure must release the next waiter.
  assert.equal(calls[1].body.job.capability,'image_to_image');
  assert.equal(run('script.cast.length'),7);
  assert.equal(run('assetRuns.size'),0);assert.equal(run('remainingAssetSlots()'),1);
  assert.equal(run('script.assets[0].castId'),undefined);
  assert.equal(run('script.assets[2].castId'),undefined);
  assert.equal(run('script.cast[6].baseCharacterId'),'cat');
  assert.deepEqual(plain(run('script.shots[1].characterIds')),[run('script.assets[1].castId')]);
  assert.match(run('script.shots[1].prompt'),/<Picture 7>/);
  assert.match(byId('toast').textContent,/并行生成完成：成功 1 张，失败 1 张/);
  assert.equal(caption(run('scriptMetadata(script,true)'),'一键并行生成全部（1 张）').length,1);
}));

test('fitDimensions matches common source ratios and stays within the dimension lattice',()=>{
  const fit=(w,h,video)=>plain(run(`fitDimensions(${w},${h},${video})`));
  assert.deepEqual(fit(1024,1536,true),[512,768]);
  assert.deepEqual(fit(1080,1920,true),[480,864]);
  assert.deepEqual(fit(1920,1080,true),[864,480]);
  assert.deepEqual(fit(1024,1024,true),[640,640]);
  assert.deepEqual(fit(1024,1536,false),[832,1248]);
  assert.deepEqual(fit(100,100,false),[1024,1024]);
  for(const [w,h] of [[0,100],[100,0],[-1,100],[100,-1],[NaN,100],[100,Infinity]])
    assert.equal(fit(w,h,true),null);
  assert.deepEqual(fit(1,2147483647,true),[320,1536]);
  assert.deepEqual(fit(2147483647,1,false),[1536,320]);
  for(const w of [1,320,720,1024,1920,4096,2147483647])for(const h of [1,320,720,1024,1920,4096,2147483647])
    for(const video of [true,false]){
      const fitted=fit(w,h,video);
      assert.equal(run(`validDimensions(${fitted})`),true);
      assert.deepEqual(fitted,fit(w,h,video));
    }
});

async function withDimensionDrafts(callback){
  const old=run('({drafts:{...drafts},page,engine,mediaTask})');
  const oldBitmap=context.createImageBitmap,oldScroll=context.window.scrollTo,oldPrepare=run('imagePrepared');
  context.window.scrollTo=()=>{};
  run("for(const t of Object.keys(drafts))delete drafts[t];page='create';engine='media';");
  try{await callback();}finally{
    context.oldDimensions=old;context.oldDimensionPrepare=oldPrepare;
    run('for(const t of Object.keys(drafts))delete drafts[t];Object.assign(drafts,oldDimensions.drafts);({page,engine,mediaTask}=oldDimensions);imagePrepared=oldDimensionPrepare;');
    delete context.oldDimensions;delete context.oldDimensionPrepare;
    context.createImageBitmap=oldBitmap;context.window.scrollTo=oldScroll;
  }
}

test('dimension match button is limited to eligible Media Studio tasks and defaults stay unchanged',()=>withDimensionDrafts(async()=>{
  const eligible=['image_to_image','multi_image','image_to_video','first_last','reference_video','extend_video','motion_transfer'];
  for(const task of run('Object.keys(taskNames).filter(t=>t!=="extract")')){
    const composer=run(`mediaTask=${JSON.stringify(task)};mediaView()`);
    const buttons=descendants(composer,'button').filter(b=>/按(原图|素材)比例自动填写/.test(b.textContent));
    assert.equal(buttons.length,eligible.includes(task)?1:0,task);
    assert.deepEqual(plain(run('[draft(mediaTask).width,draft(mediaTask).height]')),run('videos.has(mediaTask)')?[832,480]:[1024,1024]);
  }
  for(const profile of ['qwen','zimage']){
    assert.doesNotMatch(run(`mediaTask='image_to_image';draft(mediaTask).profile='${profile}';mediaView().text()`),/比例自动填写/);
  }
  assert.doesNotMatch(run('dimensions(director).text()'),/比例自动填写/);
  assert.doesNotMatch(run('dimensions(kids).text()'),/比例自动填写/);
  assert.equal(run("dimensionSourceSlot('motion_transfer',{profile:'wan',slots:{actor:{},video:{}}})"),'video');
  assert.equal(run("dimensionSourceSlot('first_last',{slots:{last:{}}})"),'last');
  assert.equal(run("dimensionSourceSlot('reference_video',{profile:'h3',slots:{actor:{},ref5:{}}})"),'ref5');
  assert.equal(run("dimensionSourceSlot('reference_video',{profile:'depth',slots:{actor:{},ref5:{}}})"),'actor');
}));

test('dimension matching is opt-in on upload and relay, with manual fields and presets still usable',()=>withDimensionDrafts(async()=>{
  let closed=0,probes=0;
  context.createImageBitmap=async(blob,opts)=>{
    probes++;assert.equal(opts.imageOrientation,'from-image');assert.equal(blob.type,'image/jpeg');
    return {width:1024,height:1536,close(){closed++;}};
  };
  run("imagePrepared=async blob=>blob;mediaTask='image_to_video';render()");
  const workspace=byId('workspace'),match=()=>findText(workspace,'按原图比例自动填写');
  await match().listeners.click();
  assert.match(byId('toast').textContent,/请先添加输入图片/);
  const picker=descendants(workspace,'input').find(n=>n.type==='file');
  picker.files=[new Blob(['source'],{type:'image/jpeg'})];await picker.onchange();
  assert.equal(probes,0);assert.deepEqual(plain(run('[draft(mediaTask).width,draft(mediaTask).height]')),[832,480]);
  await match().listeners.click();
  assert.equal(closed,1);assert.deepEqual(plain(run('[draft(mediaTask).width,draft(mediaTask).height]')),[512,768]);
  assert.match(byId('toast').textContent,/512 × 768（原尺寸 1024 × 1536）/);
  const width=descendants(workspace,'input').find(n=>n.type==='number'&&n.min===320);
  width.value='704';width.listeners.input();assert.equal(run('draft(mediaTask).width'),704);
  await findText(workspace,'1024×1024').listeners.click();
  assert.deepEqual(plain(run('[draft(mediaTask).width,draft(mediaTask).height]')),[1024,1024]);
  await run("relayAsset({blob:new Blob(['relay'],{type:'image/jpeg'})},'image_to_video','image')");
  assert.equal(probes,1);assert.deepEqual(plain(run('[draft(mediaTask).width,draft(mediaTask).height]')),[1024,1024]);
  await match().listeners.click();assert.equal(closed,2);
  assert.deepEqual(plain(run('[draft(mediaTask).width,draft(mediaTask).height]')),[512,768]);
}));

test('source metadata probes support video and image fallback and release their object URLs',async()=>{
  const oldURL=context.URL,oldCreate=context.document.createElement,oldBitmap=context.createImageBitmap,oldImage=context.Image;
  const created=[],revoked=[];let fail=false,loads=0;
  const media=(tag,width,height)=>{
    const node=new Element(tag);
    node.videoWidth=node.naturalWidth=width;node.videoHeight=node.naturalHeight=height;
    node.load=()=>{loads++;};
    Object.defineProperty(node,'src',{configurable:true,set(){if(fail)this.onerror();else (this.onloadedmetadata||this.onload)();}});
    return node;
  };
  context.URL={createObjectURL(blob){created.push(blob);return 'blob:probe-'+created.length;},revokeObjectURL:url=>revoked.push(url)};
  context.document.createElement=tag=>media(tag,1080,1920);
  context.createImageBitmap=undefined;context.Image=class{constructor(){return media('img',1024,1536);}};
  try{
    assert.deepEqual(plain(await run("probeSourceDimensions({blob:new Blob(['v'])},'video')")),[1080,1920]);
    assert.deepEqual(plain(await run("probeSourceDimensions({blob:new Blob(['i'])},'image')")),[1024,1536]);
    fail=true;await assert.rejects(run("probeSourceDimensions({blob:new Blob(['v'])},'video')"),/无法读取素材尺寸/);
    assert.equal(loads,2);assert.deepEqual(revoked,['blob:probe-1','blob:probe-2','blob:probe-3']);
  }finally{context.URL=oldURL;context.document.createElement=oldCreate;context.createImageBitmap=oldBitmap;context.Image=oldImage;}
});

test('motion transfer match button prefers loaded video metadata over the actor image',()=>withDimensionDrafts(async()=>{
  const oldCreate=context.document.createElement;
  let probes=0;
  context.document.createElement=tag=>{
    const element=oldCreate(tag);
    if(tag==='video'){
      Object.defineProperty(element,'src',{configurable:true,set(){
        if(element.onloadedmetadata){probes++;element.onloadedmetadata();}
      }});
      element.videoWidth=1080;element.videoHeight=1920;element.load=()=>{};
    }
    return element;
  };
  try{
    run("mediaTask='motion_transfer';render()");
    const match=()=>findText(byId('workspace'),'按素材比例自动填写');
    await match().listeners.click();assert.match(byId('toast').textContent,/请先添加参考图片或视频/);
    run("draft(mediaTask).slots={actor:fileAsset(new Blob(['actor'],{type:'image/jpeg'})),video:fileAsset(new Blob(['video'],{type:'video/mp4'}))};render()");
    await match().listeners.click();
    assert.equal(probes,1);assert.deepEqual(plain(run('[draft(mediaTask).width,draft(mediaTask).height]')),[480,864]);
  }finally{context.document.createElement=oldCreate;}
}));

test('dimension match ignores stale probes after a task switch, replacement, removal or manual edit',()=>withDimensionDrafts(async()=>{
  const workspace=byId('workspace');
  for(const change of ['switch','replace','remove','manual']){
    let finish;
    context.createImageBitmap=()=>new Promise(resolve=>{finish=resolve;});
    run("mediaTask='image_to_video';delete drafts[mediaTask];draft(mediaTask).slots.image=fileAsset(new Blob(['source'],{type:'image/jpeg'}));render()");
    const pending=findText(workspace,'按原图比例自动填写').listeners.click();
    await new Promise(resolve=>setImmediate(resolve));
    if(change==='switch'){
      await findText(workspace,run('taskNames.text_to_video')).listeners.click();
      await findText(workspace,run('taskNames.image_to_video')).listeners.click();
    }else if(change==='replace')run("draft(mediaTask).slots.image=fileAsset(new Blob(['new'],{type:'image/jpeg'}));render()");
    else if(change==='remove')await findText(workspace,'移除').listeners.click();
    else{
      const width=descendants(workspace,'input').find(n=>n.type==='number'&&n.min===320);
      width.value='704';width.listeners.input();
    }
    finish({width:1024,height:1536,close(){}});await pending;
    assert.deepEqual(plain(run('[draft(mediaTask).width,draft(mediaTask).height]')),[change==='manual'?704:832,480],change);
  }
}));

test('H3 catalog mounts, strength validation, Eros submission and history restore',()=>withPhaseHarness(async({calls,configure,respond})=>{
  const oldCatalog=run('state.mediaCatalog');
  try{
    run(`state.mediaCatalog={tasks:{},routes:{text_to_video:{h3:'h3',h3_eros:'eros'},director:{h3md:'base',h3md_eros:'eros',h3md_ref_eros:'ref'}},
      h3_loras:[{name:'motion.safetensors',label:'Motion Booster',default_strength:0.6},null,{name:'bad',default_strength:3}]}`);
    assert.deepEqual(plain(run('profiles("text_to_video")')),{h3:'H3',h3_eros:'H3 Eros Max'});
    assert.equal(run('profileName("director","h3md_ref_eros")'),'H3 Eros Max');
    assert.equal(run('catalogH3Loras().size'),1);
    run(`engine='media';page='create';mediaTask='text_to_video';Object.assign(draft(mediaTask),{profile:'h3_eros',prompt:'scene',width:832,height:480,frames:73,seed:'',loras:[]});render()`);
    const loraForm=()=>findClass(byId('workspace'),'h3-loras');
    assert.match(loraForm().text(),/Motion Booster/);
    const checkbox=()=>loraForm().querySelector('input');
    checkbox().checked=true;checkbox().listeners.change();
    assert.deepEqual(plain(run('draft(mediaTask).loras')),[{name:'motion.safetensors',strength:0.6}]);
    const strength=cls(loraForm(),'field')[0].querySelector('input');
    assert.equal(strength.type,'number');
    assert.equal(Number(strength.value),0.6);
    strength.value='0.8';strength.listeners.input();
    assert.equal(run('draft(mediaTask).loras[0].strength'),0.8);
    strength.value='0.6';strength.listeners.input();
    assert.match(loraForm().text(),/0.3.*0.5.*0.6.*0.8.*1.0/);
    respond(()=>({status:'queued'}));
    await run('submitMedia(mediaTask,draft(mediaTask))');
    const mediaJob=calls.at(-1).body.job;
    assert.equal(mediaJob.profile,'h3_eros');
    assert.deepEqual(mediaJob.loras,[{name:'motion.safetensors',strength:0.6}]);
    context.erosHistory={kind:'media',retry:{job:mediaJob}};
    await run('continueJob(erosHistory)');
    assert.deepEqual(plain(run('draft("text_to_video").loras')),mediaJob.loras);
    run('draft("text_to_video").loras[0].strength=NaN');
    await assert.rejects(run('submitMedia("text_to_video",draft("text_to_video"))'),/H3 LoRA/);
    run('draft("text_to_video").loras=[]');
    await run('submitMedia("text_to_video",draft("text_to_video"))');
    assert.equal(Object.hasOwn(calls.at(-1).body.job,'loras'),false);
    for(const code of ['validH3Loras([{name:"x",strength:Infinity}])','validH3Loras([{name:" ",strength:0}])',
      'validH3Loras([{name:"x",strength:0},{name:"x",strength:2}])','validH3Loras(Array.from({length:7},(_,i)=>({name:String(i),strength:1})))',
      'supportsH3Loras("motion_transfer","wan")','supportsH3Loras("video.studio","h3")'])assert.equal(run(code),false);
    assert.equal(run('supportsH3Loras("motion_transfer","tara")'),true);
    assert.equal(run('validH3Loras([{name:"x",strength:0},{name:"y",strength:2}])'),true);
    run(`Object.assign(director,videoDefaults(),{videoModel:'h3_eros',loras:[{name:'motion.safetensors',strength:0.8}],
      cast:[],shots:[{prompt:'first',frames:73,characterIds:[]},{prompt:'second',frames:73,characterIds:[]}]})`);
    await run('submitDirector(director,"导演模式")');
    const {job,workflowDraft}=calls.at(-1).body;
    assert.equal(job.profile,'h3md_eros');assert.equal(job.shots[1].transition,'continue');
    assert.equal(run('netDirectorFrames(director.shots)'),124);
    assert.equal(workflowDraft.videoModel,'h3_eros');assert.deepEqual(job.loras,workflowDraft.loras);
    context.erosHistory={kind:'media',engineTag:'workflow',taskLabel:'导演模式',retry:{job}};
    await run('continueJob(erosHistory)');
    assert.equal(run('director.videoModel'),'h3_eros');assert.deepEqual(plain(run('director.loras')),job.loras);
    assert.match(run('directorView()').text(),/H3 Eros Max/);
    run("director.cast=[{id:'cat',name:'猫',image:fileAsset(new Blob(['cat'],{type:'image/png'}),'cat.png')}];director.shots[0].characterIds=['cat']");
    await run('submitDirector(director,"导演模式")');
    const refJob=calls.at(-1).body.job;
    assert.equal(refJob.profile,'h3md_ref_eros');
    assert.deepEqual(refJob.loras,job.loras);
    assert.deepEqual(Object.keys(calls.at(-1).body.files),['ref0']);
    run('director.loras.push({name:"motion.safetensors",strength:1})');
    await assert.rejects(run('submitDirector(director,"导演模式")'),/H3 LoRA/);
  }finally{context.erosCatalog=oldCatalog;run('state.mediaCatalog=erosCatalog');delete context.erosHistory;delete context.erosCatalog;}
}));

test('H3 LoRA metadata, legacy inference, task contexts and catalog-only preset matching',()=>{
  const old=run('state.mediaCatalog');
  context.loraMetadataFixture={h3_loras:[
    {name:'h3/general/H3_MOTION_BOOSTERV2.SAFETENSORS',label:'Motion',default_strength:0.8},
    {name:'h3\\general\\hmnsfw_v4.safetensors',label:'Realism',default_strength:0.6},
    {name:'h3/ref2va/MysticXXX_MMH3-V5-ref2va.safetensors',label:'Ref',default_strength:0.7,
      group:'ref2va',group_label:'多图 / 导演推荐 (REF2VA)',recommended_for:['ref2va','director',null],note:'多图参考/导演模式适配'},
    {name:'legacy/FL2VA.safetensors',label:'Single',default_strength:0.3},
    {name:'legacy/ReF2V.safetensors',default_strength:0.3},
    {name:'ref2va/override.safetensors',default_strength:0.2,group:'general'},
    {name:'legacy/I2V.safetensors',default_strength:0.2,group:'bad'},
    {name:'H3_Motion_BoosterV2-other.safetensors',default_strength:0.5}
  ]};
  try{
    run('state.mediaCatalog=loraMetadataFixture');
    const entries=plain(run('[...catalogH3Loras().values()]'));
    assert.deepEqual(entries.map(l=>l.group),['general','general','ref2va','i2v','ref2va','general','i2v','general']);
    assert.deepEqual(entries[2].recommended_for,['ref2va','director']);
    assert.equal(entries[2].note,'多图参考/导演模式适配');
    assert.equal(entries[3].group_label,'单图 / 首尾帧推荐 (I2V)');
    assert.deepEqual(entries[3].recommended_for,[]);assert.equal(entries[3].note,'');
    for(const task of ['text_to_video','image_to_video','first_last','extend_video'])
      for(const profile of ['h3','h3_eros'])assert.equal(run(`loraTaskContext("${task}","${profile}")`),'fl2va');
    for(const profile of ['h3','h3_eros','depth'])assert.equal(run(`loraTaskContext("reference_video","${profile}")`),'ref2va');
    assert.equal(run('loraTaskContext("motion_transfer","tara")'),'ref2va');
    assert.equal(run('loraTaskContext("motion_transfer","wan")'),'');
    for(const profile of ['h3md_ref','h3md_ref_eros'])assert.equal(run(`loraTaskContext("director","${profile}")`),'director');
    for(const profile of ['h3md','h3md_eros'])assert.equal(run(`loraTaskContext("director","${profile}")`),'fl2va');
    const presets=plain(run('availableLoraPresets(catalogH3Loras().values(),"director")'));
    assert.deepEqual(presets.map(p=>p.label),['动态增强','综合写实','多图/导演推荐']);
    assert.deepEqual(presets.map(p=>p.selections),[
      [{name:entries[0].name,strength:0.6}],
      [{name:entries[0].name,strength:0.5},{name:entries[1].name,strength:0.6}],
      [{name:entries[0].name,strength:0.5},{name:entries[2].name,strength:0.7}]
    ]);
    assert.equal(run('availableLoraPresets(catalogH3Loras().values(),"fl2va").length'),2);
    assert.equal(run('availableLoraPresets([...catalogH3Loras().values()].slice(1),"director").length'),0);
    assert.equal(run('availableLoraPresets([...catalogH3Loras().values()].slice(0,1),"director").length'),1);
    assert.equal(run('highLoraWeight([0.1,1,1.3,0.1].map(strength=>({strength})))'),false);
    assert.equal(run('highLoraWeight([0.1,1,1.3,0.101].map(strength=>({strength})))'),true);
  }finally{context.loraOldCatalog=old;run('state.mediaCatalog=loraOldCatalog');delete context.loraOldCatalog;delete context.loraMetadataFixture;}
});

test('H3 LoRA grouped controls reorder with actual media and Director/Kids context, retain hybrid mounts',()=>withPhaseHarness(async({configure})=>{
  context.loraGroupOldDrafts=run('({reference_video:drafts.reference_video,first_last:drafts.first_last,task:mediaTask})');
  context.loraGroupFixture={tasks:{},routes:{},
    h3_loras:[{name:'i2v/single.safetensors',label:'Single',default_strength:0.4},
      {name:'ref2va/ref.safetensors',label:'Ref',default_strength:0.7,note:'多图参考'},
      {name:'motion.safetensors',label:'Motion',default_strength:0.6}]};
  try{
    run('state.mediaCatalog=loraGroupFixture;delete drafts.reference_video;delete drafts.first_last');
    const headers=pane=>cls(pane,'h3-lora-group-heading').map(n=>n.children[0].textContent);
    const referenceOrder=['通用（全 H3）','多图 / 导演推荐 (REF2VA)','单图 / 首尾帧推荐 (I2V) · Hybrid 可混搭'];
    const singleOrder=['通用（全 H3）','单图 / 首尾帧推荐 (I2V)','多图 / 导演推荐 (REF2VA) · Hybrid 可混搭'];
    run('Object.assign(draft("reference_video"),{profile:"depth",loras:[{name:"i2v/single.safetensors",strength:0.4}]});mediaTask="reference_video"');
    let pane=run('mediaView()');
    assert.deepEqual(headers(pane),referenceOrder);
    assert.equal(caption(cls(pane,'h3-lora-group-heading')[1],'推荐').length,1);
    assert.equal(cls(pane,'h3-lora-note')[0].textContent,'多图参考');
    assert.equal(cls(findClass(pane,'h3-loras'),'field').length,1);
    run('Object.assign(draft("first_last"),{profile:"h3_eros",loras:[]});mediaTask="first_last"');
    pane=run('mediaView()');
    assert.deepEqual(headers(pane),singleOrder);
    assert.equal(cls(findClass(pane,'h3-loras'),'field').length,0);
    for(const target of ['director','kids']){
      configure(target,{cast:[],videoModel:'h3_eros',loras:[]});
      assert.deepEqual(headers(run(`videoModelControls(${target})`)),singleOrder);
      run(`${target}.cast=[{id:'ref',name:'Reference'}]`);
      assert.deepEqual(headers(run(`videoModelControls(${target})`)),referenceOrder);
    }
    run('state.mediaCatalog.h3_loras=state.mediaCatalog.h3_loras.filter(l=>l.name==="motion.safetensors")');
    assert.deepEqual(headers(run('videoModelControls(director)')),['通用（全 H3）']);
  }finally{
    run('mediaTask=loraGroupOldDrafts.task;for(const task of ["reference_video","first_last"]){if(loraGroupOldDrafts[task])drafts[task]=loraGroupOldDrafts[task];else delete drafts[task]}');
    delete context.loraGroupOldDrafts;delete context.loraGroupFixture;
  }
}));

test('H3 LoRA preset replacement, clear, live warning, hybrid selection and six-mount limit',()=>withPhaseHarness(async({calls,respond})=>{
  const oldEngine=run('engine'),oldMediaTask=run('mediaTask'),oldDraft=run('drafts.text_to_video');
  context.loraUXFixture={tasks:{},routes:{},h3_loras:[
    {name:'h3/general/H3_Motion_BoosterV2.safetensors',label:'Motion',default_strength:0.6},
    {name:'h3/general/HMNSFW_V4.safetensors',label:'Realism',default_strength:0.6},
    {name:'h3/ref2va/MysticXXX_MMH3-V5-ref2va.safetensors',label:'Ref',default_strength:0.7},
    {name:'h3/i2v/single.safetensors',label:'Single',default_strength:0.1},
    ...Array.from({length:3},(_,i)=>({name:'extra'+i,label:'Extra '+i,default_strength:0.1}))
  ]};
  try{
    run('state.mediaCatalog=loraUXFixture;delete drafts.text_to_video;engine="media";page="create";mediaTask="text_to_video";Object.assign(draft(mediaTask),{profile:"h3",prompt:"scene",frames:73,loras:[{name:"missing.safetensors",strength:0.2}]});render()');
    const form=()=>findClass(byId('workspace'),'h3-loras');
    const summary=()=>findClass(form(),'h3-lora-summary-text').textContent;
    const warning=()=>findClass(form(),'h3-lora-warning');
    const click=async text=>{const matches=caption(form(),text).filter(n=>n.tagName==='button');assert.equal(matches.length,1,text);await matches[0].listeners.click();};
    assert.equal(summary(),'已挂 1 / 6 · 总权重 0.2');
    assert.equal(caption(form(),'多图/导演推荐').length,0);
    await click('综合写实');
    const expected=context.loraUXFixture.h3_loras.slice(0,2).map((l,i)=>({name:l.name,strength:i?0.6:0.5}));
    assert.deepEqual(plain(run('draft(mediaTask).loras')),expected);
    assert.equal(summary(),'已挂 2 / 6 · 总权重 1.1');
    assert.equal(warning().hidden,true);
    const weight=cls(form(),'field')[0].querySelector('input');
    weight.value='2';weight.listeners.input();
    assert.equal(summary(),'已挂 2 / 6 · 总权重 2.6');assert.equal(warning().hidden,false);
    weight.value='1.9';weight.listeners.input();
    assert.equal(summary(),'已挂 2 / 6 · 总权重 2.5');assert.equal(warning().hidden,true);
    weight.value='';weight.listeners.input();
    assert.equal(summary(),'已挂 2 / 6 · 总权重 —');
    await click('动态增强');assert.equal(summary(),'已挂 1 / 6 · 总权重 0.6');
    const toggle=label=>{const item=cls(form(),'h3-lora-item').find(n=>caption(n,label).length);const input=item.querySelector('input');input.checked=true;input.listeners.change();};
    for(const name of ['Ref','Single','Extra 0','Extra 1','Extra 2'])toggle(name);
    assert.equal(run('draft(mediaTask).loras.length'),6);
    assert.equal(warning().hidden,false); // count alone, total under 2.5
    toggle('Realism');assert.equal(run('draft(mediaTask).loras.length'),6);
    respond(()=>({status:'queued'}));
    await run('submitMedia(mediaTask,draft(mediaTask))'); // high mount count is advisory only
    assert.equal(calls.at(-1).body.job.loras.length,6);
    await click('清空');assert.equal(summary(),'已挂 0 / 6');assert.equal(warning().hidden,true);
    assert.equal(caption(form(),'清空').length,0);
    const stalePreset=caption(form(),'综合写实').find(n=>n.tagName==='button');
    run('state.mediaCatalog.h3_loras=state.mediaCatalog.h3_loras.filter(l=>!l.name.includes("HMNSFW"));draft(mediaTask).loras=[{name:"h3/general/HMNSFW_V4.safetensors",strength:0.6}]');
    await stalePreset.listeners.click();
    assert.deepEqual(plain(run('draft(mediaTask).loras')),[{name:'h3/general/HMNSFW_V4.safetensors',strength:0.6}]);
    assert.equal(caption(form(),'综合写实').length,0); // historical mount is not in the live catalog
    run('page="workflows";workflowTab="director";Object.assign(director,videoDefaults(),{cast:[{id:"ref",name:"Ref",image:fileAsset(new Blob(["ref"],{type:"image/png"}),"ref.png")}],shots:[{prompt:"scene",frames:73,characterIds:["ref"]}]});render()');
    await click('多图/导演推荐');
    assert.deepEqual(plain(run('director.loras')),[{name:context.loraUXFixture.h3_loras[0].name,strength:0.5},{name:context.loraUXFixture.h3_loras[1].name,strength:0.7}]);
  }finally{
    context.loraUXOldDraft=oldDraft;context.loraUXOldEngine=oldEngine;context.loraUXOldTask=oldMediaTask;
    run('engine=loraUXOldEngine;mediaTask=loraUXOldTask;if(loraUXOldDraft)drafts.text_to_video=loraUXOldDraft;else delete drafts.text_to_video');
    delete context.loraUXFixture;delete context.loraUXOldDraft;delete context.loraUXOldEngine;delete context.loraUXOldTask;
  }
}));

// Exercise library controls against the exact Phase 1 response envelope, not
// just static labels. All mutations return a fresh library snapshot.
async function withLibraryHarness(callback){
  const old={state:run('state'),api:run('api'),prepare:run('imagePrepared'),ui:run('({...libraryUI})'),page:run('page'),engine:run('engine'),task:run('mediaTask'),tab:run('workflowTab'),
    codex:run('({...codex})'),llm:run('({...llm})'),director:run('({...director})'),kids:run('({...kids})'),script:run('({...script})'),drafts:run('({...drafts})'),
    fetch:context.fetch,reader:context.FileReader,confirm:context.confirm,scroll:context.window.scrollTo};
  const file=(id,type,title,folderId=null,favorite=true)=>{const mime={image:'image/png',video:'video/mp4',audio:'audio/wav'}[type],filename=id+({image:'.png',video:'.mp4',audio:'.wav'}[type]);return {id,type,title,folderId,favorite,text:'备注 '+title,tags:['视觉'],source:{role:'import'},mime,filename,url:'/media/library/'+filename,size:3,available:true};};
  const assetLibrary={version:1,migratedLegacy:true,folders:[{id:'root',name:'角色 IP',parentId:null},{id:'child',name:'森林',parentId:'root'},{id:'other',name:'音色素材',parentId:null}],items:[
    {id:'note',type:'text',title:'故事',folderId:'root',favorite:true,text:'小鹿的故事',tags:['剧本'],source:{role:'output'},available:true},
    file('deer','image','小鹿','child'),file('cat','image','小猫',null,false),file('movie','video','电影','child'),file('sound','audio','声音','other'),{...file('lost','image','缺失','child'),available:false}]};
  let library=plain(assetLibrary),next=0;const calls=[],prepared=[];
  context.libraryFixture=plain(library);context.libOld=old;
  context.libApi=async(route,body,method='POST')=>{
    calls.push({route,body:plain(body),method});
    const [,kind,id]=route.split('/');const entries=library[kind];let updated;
    if(method==='POST'){
      updated={id:'new-'+(++next),...plain(body)};
      if(kind==='items'){updated.available=true;updated.title ||= updated.text?.slice(0,32)||updated.type;if(updated.type!=='text')Object.assign(updated,{filename:updated.id+'.png',url:'/media/library/'+updated.id+'.png',size:3});}
      entries.push(updated);
    }else if(method==='PUT'){updated=entries.find(i=>i.id===id);Object.assign(updated,plain(body));}
    else if(method==='DELETE'){
      if(kind==='folders'){const parent=entries.find(f=>f.id===id).parentId;for(const f of entries)if(f.parentId===id)f.parentId=parent;for(const i of library.items)if(i.folderId===id)i.folderId=parent;}
      library[kind]=entries.filter(i=>i.id!==id);
    }
    return {...(updated?{[kind==='items'?'item':'folder']:plain(updated)}:{ok:true}),library:plain(library)};
  };
  context.libPrepare=async(blob,limit)=>{prepared.push(limit);return new Blob([await blob.text()],{type:'image/jpeg'});};
  context.fetch=async url=>({ok:true,blob:async()=>new Blob([url],{type:url.endsWith('.mp4')?'video/mp4':url.endsWith('.wav')?'audio/wav':'image/png'})});
  context.FileReader=class{readAsDataURL(blob){blob.arrayBuffer().then(data=>{this.result='data:'+blob.type+';base64,'+Buffer.from(data).toString('base64');this.onload();});}};
  context.confirm=()=>true;context.window.scrollTo=()=>{};
  try{
    run(`while($('dialog').open)closeDialog();api=libApi;imagePrepared=libPrepare;state={...state,library:libraryFixture};Object.assign(libraryUI,{folderId:'__all__',type:'all',query:'',favoriteOnly:false,includeSubfolders:true,expanded:new Set(),lastFolderByType:{}});page='library';render()`);
    await callback({calls,prepared,dialog:byId('dialog'),workspace:byId('workspace')});
  }finally{
    run(`while($('dialog').open)closeDialog();state=libOld.state;api=libOld.api;imagePrepared=libOld.prepare;Object.assign(libraryUI,libOld.ui);page=libOld.page;engine=libOld.engine;mediaTask=libOld.task;workflowTab=libOld.tab;Object.assign(codex,libOld.codex);Object.assign(llm,libOld.llm);Object.assign(director,libOld.director);Object.assign(kids,libOld.kids);Object.assign(script,libOld.script);for(const k of Object.keys(drafts))delete drafts[k];Object.assign(drafts,libOld.drafts);`);
    context.fetch=old.fetch;context.FileReader=old.reader;context.confirm=old.confirm;context.window.scrollTo=old.scroll;context.document.activeElement=null;
    delete context.libraryFixture;delete context.libOld;delete context.libApi;delete context.libPrepare;
  }
}
const clickCaption=async(node,name)=>{const b=caption(node,name).find(n=>n.tagName==='button');assert.ok(b,'missing button '+name);await b.listeners.click();};
const libraryTitles=node=>cls(node,'library-asset').map(x=>descendants(x,'h3')[0].textContent);
const setInput=(input,value)=>{assert.ok(input);input.value=value;input.listeners.input?.();};

test('library page tree, recursive counts, breadcrumbs, type, star and live search filters',()=>withLibraryHarness(async({workspace,dialog})=>{
  assert.match(byId('nav').text(),/素材库/);assert.deepEqual(libraryTitles(workspace),['故事','小鹿','小猫','电影','声音','缺失']);
  assert.ok(caption(workspace,'★ 星标收藏').length);assert.ok(caption(workspace,'未分类').length);
  const root=cls(workspace,'library-tree-row').find(n=>n.text().includes('角色 IP'));
  assert.match(root.text(),/4/);assert.equal(caption(workspace,'森林').length,0);
  await cls(root,'library-tree-toggle')[0].listeners.click();await clickCaption(workspace,'森林');
  assert.deepEqual(libraryTitles(workspace),['小鹿','电影','缺失']);
  await clickCaption(workspace,'图片 (2)');assert.deepEqual(libraryTitles(workspace),['小鹿','缺失']);
  const search=descendants(workspace,'input').find(n=>n.placeholder==='标题、正文、标签、来源…');setInput(search,'小鹿');assert.deepEqual(libraryTitles(workspace),['小鹿']);
  setInput(search,'');await clickCaption(workspace,'全部 (3)');
  await clickCaption(cls(workspace,'library-breadcrumbs')[0],'角色 IP');assert.equal(libraryTitles(workspace).length,4);
  const nested=descendants(workspace,'label').find(n=>n.text().includes('含子目录')).querySelector('input');nested.checked=false;nested.listeners.change();assert.deepEqual(libraryTitles(workspace),['故事']);
  await clickCaption(workspace,'+ 新建文本');assert.equal(descendants(dialog,'select')[0].value,'root');run('closeDialog()');
  await clickCaption(workspace,'★ 星标收藏');assert.ok(!libraryTitles(workspace).includes('小猫'));
  await clickCaption(workspace,'未分类');assert.deepEqual(libraryTitles(workspace),['小猫']);
}));

test('library folder create, rename, move, drag-drop and delete send the correct API requests',()=>withLibraryHarness(async({workspace,dialog,calls})=>{
  await clickCaption(workspace,'+ 新建目录');setInput(descendants(dialog,'input')[0],'新目录');await clickCaption(dialog,'确认');
  const folder=run('libraryUI.folderId');assert.equal(calls.at(-1).route,'library/folders');assert.equal(calls.at(-1).body.parentId,null);
  let entry=cls(workspace,'library-tree-row').find(n=>n.text().includes('新目录'));
  await clickCaption(entry,'✎');setInput(descendants(dialog,'input')[0],'改名');setInput(descendants(dialog,'select')[0],'root');await clickCaption(dialog,'确认');
  assert.deepEqual(calls.at(-1),{route:'library/folders/'+folder,body:{name:'改名',parentId:'root'},method:'PUT'});
  await clickCaption(workspace,'全部素材');const tile=cls(workspace,'library-asset').find(n=>n.text().includes('小猫'));
  const data={};tile.listeners.dragstart({dataTransfer:{setData(k,v){data[k]=v;}}});assert.equal(data['text/x-prism-library-item'],'cat');
  entry=cls(workspace,'library-tree-row').find(n=>n.text().includes('改名'));assert.ok(entry);
  await entry.listeners.drop({dataTransfer:{getData:k=>data[k]},preventDefault(){}});assert.equal(run('state.library.items.find(i=>i.id==="cat").folderId'),folder);
  entry=cls(workspace,'library-tree-row').find(n=>n.text().includes('改名'));await clickCaption(entry,'×');setInput(descendants(dialog,'select')[0],'delete_all');await clickCaption(dialog,'确认删除');
  assert.deepEqual(calls.at(-1),{route:'library/folders/'+folder,body:{mode:'delete_all'},method:'DELETE'});
}));

test('save dialog creates a folder inline, remembers it, saves tags and edits/moves/deletes assets',()=>withLibraryHarness(async({workspace,dialog,calls})=>{
  run(`openSaveToLibraryDialog({type:'text',text:'正文',title:'新文本',source:{module:'codex',role:'input'}})`);
  assert.equal(descendants(dialog,'input').find(n=>n.type==='checkbox').checked,true);
  await clickCaption(dialog,'+ 新建目录');setInput(descendants(dialog,'input')[0],'收藏目录');await clickCaption(dialog,'确认');
  const folder=calls.at(-1).route==='library/folders'&&run('state.library.folders.at(-1).id');assert.equal(descendants(dialog,'select')[0].value,folder);
  const tags=descendants(dialog,'input').filter(n=>n.type==='text').at(-1);setInput(tags,'甲, 乙, 甲');await clickCaption(dialog,'收藏到素材库');
  assert.deepEqual(calls.at(-1).body,{type:'text',title:'新文本',folderId:folder,favorite:true,text:'正文',tags:['甲','乙'],source:{module:'codex',role:'input'}});
  run(`openSaveToLibraryDialog({type:'text',text:'另一个'})`);assert.equal(descendants(dialog,'select')[0].value,folder);run('closeDialog()');
  let tile=cls(workspace,'library-asset').find(n=>n.text().includes('新文本'));await clickCaption(tile,'★');assert.equal(calls.at(-1).body.favorite,false);
  tile=cls(workspace,'library-asset').find(n=>n.text().includes('新文本'));await clickCaption(tile,'编辑');setInput(descendants(dialog,'input').find(n=>n.type==='text'),'已改名');await clickCaption(dialog,'保存修改');
  tile=cls(workspace,'library-asset').find(n=>n.text().includes('已改名'));await clickCaption(tile,'移动');setInput(descendants(dialog,'select')[0],'other');await clickCaption(dialog,'确认移动');assert.equal(calls.at(-1).body.folderId,'other');
  tile=cls(workspace,'library-asset').find(n=>n.text().includes('已改名'));await clickCaption(tile,'删除');assert.equal(calls.at(-1).method,'DELETE');assert.ok(!libraryTitles(workspace).includes('已改名'));
}));

test('library page drop imports text and every media type into the currently selected folder',()=>withLibraryHarness(async({workspace,calls})=>{
  await clickCaption(workspace,'音色素材');
  const files=[['notes.md','text/markdown'],['a.png','image/png'],['v.mp4','video/mp4'],['s.wav','audio/wav']].map(([name,type])=>Object.assign(new Blob(['content'],{type}),{name}));
  await cls(workspace,'library-main')[0].listeners.drop({dataTransfer:{files},preventDefault(){}});
  assert.deepEqual(calls.map(c=>c.body.type),['text','image','video','audio']);assert.ok(calls.every(c=>c.body.folderId==='other'));
  assert.equal(calls[0].body.text,'content');assert.ok(calls.slice(1).every(c=>c.body.dataBase64==='Y29udGVudA=='));
}));

test('text picker appends/replaces prompt and system fields and returns to an open editor',()=>withLibraryHarness(async({dialog,calls})=>{
  run(`openDialog('原编辑器',promptField(codex));codex.prompt='前文';`);const parent=dialog.children[0];
  await clickCaption(dialog,'从素材库导入');assert.equal(dialog.className,'dialog-wide');await clickCaption(dialog,'追加');assert.equal(dialog.children[0],parent);assert.equal(run('codex.prompt'),'前文\n小鹿的故事');
  await clickCaption(dialog,'从素材库导入');await clickCaption(dialog,'替换');assert.equal(run('codex.prompt'),'小鹿的故事');
  await clickCaption(dialog,'☆ 收藏');await clickCaption(dialog,'收藏到素材库');assert.equal(calls.at(-1).body.text,'小鹿的故事');assert.equal(dialog.children[0],parent);run('closeDialog()');
  for(const [view,field] of [['codexView()','codex.instructions'],['llmView()','llm.system'],['textEngine(script.text)','script.text.system']]){
    run(`${field}=''`);const root=run(view),system=descendants(root,'details').find(n=>n.text().includes('系统提示词')&&caption(n,'从素材库导入').length);
    assert.ok(system,view);await clickCaption(system,'从素材库导入');await clickCaption(dialog,'替换');assert.equal(run(field),'小鹿的故事');assert.ok(caption(system,'☆ 收藏').length);
  }
}));

test('media picker enforces multi-selection capacity, preserves checked items across search and prepares batch files',()=>withLibraryHarness(async({dialog,prepared})=>{
  run(`var importedLibraryAssets=[];var librarySlot=fileInput('image',[],v=>{importedLibraryAssets=v;},{multiple:true,batch:true,prepare:3000000,capacity:()=>2})`);
  await clickCaption(run('librarySlot'),'从素材库导入');assert.match(dialog.text(),/已选 0 \/ 2/);
  const select=title=>cls(dialog,'library-asset').find(n=>n.text().includes(title)).querySelector('input');
  assert.equal(select('缺失').disabled,true);
  let box=select('小鹿');box.checked=true;box.listeners.change();assert.match(dialog.text(),/已选 1 \/ 2/);
  const search=descendants(dialog,'input').find(n=>n.placeholder==='标题、正文、标签、来源…');setInput(search,'小猫');box=select('小猫');box.checked=true;box.listeners.change();assert.match(dialog.text(),/已选 2 \/ 2/);
  await clickCaption(dialog,'确认导入');assert.deepEqual(Array.from(run('importedLibraryAssets.map(a=>a.name)')),['小鹿','小猫']);assert.deepEqual(prepared,[3000000,3000000]);
  assert.ok(run('importedLibraryAssets.every(a=>a.blob&&a.url.startsWith("blob:"))'));
}));

test('unified cast and voice import carry media metadata; Use sends assets to compatible drafts',()=>withLibraryHarness(async({dialog})=>{
  for(const target of ['director','kids','script']){
    run(`${target}.cast=[]`);const root=run(`castPicker(${target})`);await clickCaption(root,'从素材库选角色 / 图片');
    const tile=cls(dialog,'library-asset').find(n=>n.text().includes('小鹿')),box=tile.querySelector('input');box.checked=true;box.listeners.change();await clickCaption(dialog,'确认导入');
    assert.equal(run(`${target}.cast[0].name`),'小鹿');assert.equal(run(`${target}.cast[0].description`),'备注 小鹿');assert.ok(caption(run(`castPicker(${target})`),'☆ 收藏').length);
  }
  run(`drafts.tts={profile:'voxcpm2',ttsMode:'clone',slots:{},prompt:'',prompt_text:'',consent:true};`);
  await clickCaption(run('voiceLibrary(draft("tts"))'),'从素材库导入音频');await clickCaption(dialog,'选择');assert.equal(run('draft("tts").prompt_text'),'备注 声音');assert.equal(run('draft("tts").consent'),false);
  run(`drafts.extend_video={...draft('extend_video'),slots:{}};useLibraryItem(state.library.items.find(i=>i.id==='movie'))`);await clickCaption(dialog,'视频续写');assert.equal(run('mediaTask'),'extend_video');assert.ok(run('draft("extend_video").slots.video.blob'));
  run(`llm.prompt='';useLibraryItem(state.library.items.find(i=>i.id==='note'))`);await clickCaption(dialog,'本地模型提示词');assert.equal(run('llm.prompt'),'小鹿的故事');assert.equal(run('engine'),'llm');
}));

test('job result bookmarks preserve prompt/output provenance and use artifact/reference filenames',()=>withLibraryHarness(async({dialog,calls})=>{
  run(`showJob({localId:'job',engineTag:'media',taskLabel:'创作',prompt:'输入提示',status:'completed',result:{text:'输出文本'},artifacts:[{kind:'image',filename:'out.png',url:'/media/artifacts/out.png'},{kind:'video',filename:'out.mp4',url:'/media/artifacts/out.mp4'},{kind:'audio',filename:'out.wav',url:'/media/artifacts/out.wav'}],references:[{mime:'image/png',filename:'ref.png',url:'/media/references/ref.png'},{mime:'audio/wav',filename:'ref.wav',url:'/media/references/ref.wav'}]})`);
  assert.ok(caption(dialog,'复制输入').length);const original=dialog.children[0];
  for(const [name,text,role] of [['☆ 收藏输入提示词','输入提示','input'],['☆ 收藏输出文本','输出文本','output']]){await clickCaption(dialog,name);await clickCaption(dialog,'收藏到素材库');assert.equal(calls.at(-1).body.text,text);assert.equal(calls.at(-1).body.source.role,role);assert.equal(dialog.children[0],original);}
  for(let i=0;i<3;i++){
    await caption(dialog,'☆ 收藏到素材库')[i].listeners.click();await clickCaption(dialog,'收藏到素材库');assert.equal(calls.at(-1).body.fromArtifact,['out.png','out.mp4','out.wav'][i]);assert.equal(calls.at(-1).body.text,'输入提示');assert.equal(calls.at(-1).body.source.jobId,'job');
  }
  for(let i=0;i<2;i++){await caption(dialog,'☆ 收藏')[i].listeners.click();await clickCaption(dialog,'收藏到素材库');assert.equal(calls.at(-1).body.fromReference,['ref.png','ref.wav'][i]);assert.equal(calls.at(-1).body.source.role,'input');}
  assert.equal(run('viewedJob'),'job');run('closeDialog()');
}));

test('I2V tips and multi-reference picture chips use the current slots and preserve caret selection',()=>withLibraryHarness(async()=>{
  run(`drafts.reference_video={...draft('reference_video'),profile:'h3',prompt:'前后',slots:{ref0:{url:'/fixture/first.png',mime:'image/png'},ref1:{url:'/fixture/second.png',mime:'image/png'}}};mediaTask='reference_video'`);
  const pane=run('mediaView()'),bar=cls(pane,'cast-name-chips')[0];assert.match(pane.text(),/参考图顺序绑定/);
  assert.deepEqual(bar.children.map(b=>b.textContent),['+ 插入 <Picture 1>','+ 插入 <Picture 2>']);
  const input=descendants(pane,'textarea').find(n=>n.placeholder==='描述你想创作的内容');input.focus();input.setSelectionRange(1,1);
  let prevented=false;bar.children[0].listeners.pointerdown({preventDefault(){prevented=true;}});assert.equal(prevented,true);await bar.children[0].listeners.click();assert.equal(run('draft("reference_video").prompt'),'前<Picture 1>后');assert.equal(input.selectionStart,12);
  run(`draft('reference_video').profile='depth'`);assert.equal(cls(run('mediaView()'),'cast-name-chips').length,0);
  run(`mediaTask='image_to_video'`);assert.match(run('mediaView().text()'),/输入图片为首帧/);assert.equal(cls(run('mediaView()'),'cast-name-chips').length,0);
  run(`mediaTask='first_last'`);assert.match(run('mediaView().text()'),/首帧到尾帧之间/);
}));

test('media cards replace bytes on edit and single-preview inputs bookmark detached media',()=>withLibraryHarness(async({dialog,workspace,calls})=>{
  const tile=cls(workspace,'library-asset').find(n=>n.text().includes('电影'));
  await clickCaption(tile,'编辑');const pick=descendants(dialog,'input').find(n=>n.type==='file');
  pick.files=[Object.assign(new Blob(['replacement'],{type:'video/mp4'}),{name:'replacement.mp4'})];await pick.onchange();
  await clickCaption(dialog,'保存修改');assert.equal(calls.at(-1).method,'PUT');assert.equal(calls.at(-1).route,'library/items/movie');assert.equal(calls.at(-1).body.mime,'video/mp4');assert.equal(calls.at(-1).body.dataBase64,'cmVwbGFjZW1lbnQ=');
  run(`var singleLibraryAsset=null;var singleLibraryInput=fileInput('audio',[],a=>singleLibraryAsset=a)`);
  await clickCaption(run('singleLibraryInput'),'从素材库导入');await clickCaption(dialog,'选择');assert.ok(run('singleLibraryAsset.blob'));
  const input=run(`fileInput('audio',[singleLibraryAsset],()=>{})`);await clickCaption(input,'☆ 收藏');await clickCaption(dialog,'收藏到素材库');assert.equal(calls.at(-1).body.type,'audio');assert.equal(calls.at(-1).body.mime,'audio/wav');assert.ok(calls.at(-1).body.dataBase64);
}));

test('Kids link opens the IP directory; script and suggested asset outputs bookmark through the common dialog',()=>withLibraryHarness(async({dialog,calls})=>{
  run(`page='workflows';workflowTab='kids';kids.tab='library';render()`);const workspace=byId('workspace');assert.match(workspace.text(),/IP 角色工坊/);
  await clickCaption(workspace,'前往统一素材库 →');assert.equal(run('page'),'library');assert.equal(run('libraryUI.folderId'),'root');
  run(`script.cast=[];script.title='森林剧本';script.raw='剧本正文';script.shots=[{prompt:'走进森林',frames:73,characterIds:[]}];script.assets=[{name:'森林图',type:'scene',prompt:'森林全景'}];page='workflows';workflowTab='script';render()`);
  await clickCaption(workspace,'☆ 收藏提示词');await clickCaption(dialog,'收藏到素材库');assert.equal(calls.at(-1).body.text,run('buildScriptAssetImagePrompt("scene","森林全景")'));assert.equal(calls.at(-1).body.source.role,'output');
  await clickCaption(workspace,'☆ 收藏剧本');await clickCaption(dialog,'收藏到素材库');assert.equal(calls.at(-1).body.text,'剧本正文');assert.equal(calls.at(-1).body.title,'森林剧本');
}));
