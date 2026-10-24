const parameters = new URLSearchParams(location.search);
const variant = parameters.get('variant') || '1';
const firstRun = parameters.get('scenario') === 'first-run';
const providers = [
  {id:'openai',name:'OpenAI',mark:'O',plan:'ChatGPT subscription',oauthLabel:'Sign in with ChatGPT',flows:['browser'],key:'OpenAI API key',host:'auth.openai.com',default:'gpt-5.5',models:[['gpt-5.5','GPT-5.5'],['gpt-5.4','GPT-5.4']]},
  {id:'anthropic',name:'Anthropic',mark:'A',plan:'Claude Pro / Max',flows:['browser','code'],key:'Anthropic API key',host:'claude.ai',default:'claude-opus-4-8',models:[['claude-opus-4-8','Claude Opus 4.8'],['claude-sonnet-4-6','Claude Sonnet 4.6']]},
  {id:'github-copilot',name:'GitHub Copilot',mark:'G',plan:'Copilot subscription',flows:['device'],key:'GitHub Copilot token',host:'github.com',default:'gpt-6.1-sol',models:[['gpt-6.1-sol','GPT-6.1 Sol'],['claude-sonnet-4-6','Claude Sonnet 4.6']]},
  {id:'deepseek',name:'DeepSeek',mark:'D',plan:'API account',key:'DeepSeek API key',default:'deepseek-v4-pro',models:[['deepseek-flash','DeepSeek V4.1 Flash'],['deepseek-v4-pro','DeepSeek V4 Pro']]},
  {id:'xai',name:'xAI',oauthLabel:'Sign in with SuperGrok or X Premium',mark:'x',plan:'SuperGrok / X Premium',flows:['device'],key:'xAI API key',host:'auth.x.ai',default:'grok-4.7',models:[['grok-4.7','Grok 4.7']]},
  {id:'kimi-coding',name:'Kimi For Coding',oauthLabel:'Sign in with Kimi Code',mark:'K',plan:'Kimi Code subscription',flows:['device'],key:'Kimi API key',host:'auth.kimi.com',default:'kimi-for-coding',models:[['kimi-for-coding','Kimi For Coding']]},
  {id:'meta',name:'Meta',oauthLabel:'Sign in with Meta',mark:'M',plan:'Muse subscription',flows:['device'],key:'Meta Model API key',host:'auth.meta.com',default:'muse-spark-1.3',models:[['muse-spark-1.3','Muse Spark 1.3']]},
  {id:'openrouter',name:'OpenRouter',oauthLabel:'Sign in with OpenRouter',mark:'R',plan:'Account credits',subscription:false,flows:['browser'],key:'OpenRouter API key',host:'openrouter.ai',default:'moonshotai/kimi-k2.6',models:[['moonshotai/kimi-k2.6','Kimi K2.6']]},
  {id:'radius',name:'Radius',mark:'R',plan:'Radius account',subscription:false,flows:['browser','device'],key:'Radius API key',host:'radius.pi.dev',default:'balanced',models:[['balanced','Balanced']]},
  {id:'openai-codex',name:'OpenAI Codex (legacy)',mark:'O',plan:'ChatGPT Plus / Pro',flows:['browser','device'],host:'auth.openai.com',default:'gpt-6.1-sol',models:[['gpt-6.1-sol','GPT-6.1 Sol']]}
].sort((left,right)=>left.name.localeCompare(right.name));
const initialModel = () => firstRun ? null : {provider:'deepseek',model:'deepseek-flash'};
const initialConnections = () => firstRun ? {} : {deepseek:'api_key'};
const state = {query:'',current:initialModel(),default:initialModel(),highlight:initialModel(),connections:initialConnections(),expanded:'openai',dialog:null,notice:'',error:false,catalogStatus:'Model catalogs refreshed.'};
const app = document.querySelector('#app');
const overlay = document.querySelector('#overlay');
const escapeHtml = value => String(value).replace(/[&<>"']/g,character=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[character]));
const icon = name => ({search:'<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="10" cy="10" r="6"/><path d="m15 15 5 5"/></svg>',browser:'<svg width="28" height="28" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"><rect x="2" y="3" width="20" height="18" rx="3"/><path d="M2 8h20m-15-3h1m2 0h1"/></svg>'})[name];
const providerById = id => providers.find(provider=>provider.id===id);
const sameModel = (left,right) => Boolean(left && right && left.provider===right.provider && left.model===right.model);
const modelName = ref => ref ? providerById(ref.provider).models.find(model=>model[0]===ref.model)[1] : 'No model selected';
const avatar = provider => `<span class="avatar ${provider.id}" aria-hidden="true">${provider.mark}</span>`;
const search = (id,label,value) => `<div class="search">${icon('search')}<input id="${id}" type="search" aria-label="${label}" placeholder="${label}" value="${escapeHtml(value)}" autocomplete="off"></div>`;
const header = title => `<div class="bar"><span class="icon" aria-hidden="true">&larr;</span><h1>${title}</h1><button class="text" data-action="reset">Reset</button></div>`;
const notice = () => state.notice ? `<div class="notice ${state.error?'error-notice':''}" role="status">${escapeHtml(state.notice)}</div>` : '';
const current = () => `<div class="summary"><div class="body"><div class="detail">Current model</div><div class="name">${escapeHtml(modelName(state.current))}</div><div class="detail">Default: ${escapeHtml(modelName(state.default))}</div></div></div>`;
function matches(query,text) {
  return query.toLowerCase().trim().split(/\s+/).every(word=>{
    let position=0;
    for(const character of text.toLowerCase())if(character===word[position])position++;
    return position===word.length;
  });
}
function availableModels() {
  return providers.filter(provider=>state.connections[provider.id]).flatMap(provider=>provider.models.map(([model,name])=>({provider:provider.id,model,name}))).sort((left,right)=>{
    const defaultSearch=state.query.trim() && 'default'.startsWith(state.query.trim().toLowerCase());
    const priority=ref=>defaultSearch&&sameModel(ref,state.default)?-1:sameModel(ref,state.current)?0:sameModel(ref,state.default)?1:2;
    return priority(left)-priority(right) || left.provider.localeCompare(right.provider) || left.model.localeCompare(right.model);
  }).filter(ref=>matches(state.query,`${ref.name} ${ref.provider} ${ref.model}${sameModel(ref,state.default)?' default':''}`));
}
function modelList() {
  return availableModels().map(ref=>`<button class="model ${sameModel(ref,state.highlight)?'selected':''}" data-action="highlight" data-provider="${ref.provider}" data-model="${ref.model}" role="radio" aria-checked="${sameModel(ref,state.highlight)}" aria-label="${escapeHtml(ref.name)}, ${providerById(ref.provider).name}"><span class="radio" aria-hidden="true"></span><span class="body"><span class="name">${escapeHtml(ref.name)}</span><div class="detail">${ref.provider} / ${escapeHtml(ref.model)}</div><span class="badges">${sameModel(ref,state.current)?'<span class="pill connected">Current</span>':''}${sameModel(ref,state.default)?'<span class="pill">Default</span>':''}</span></span></button>`).join('') || `<p class="empty">${Object.keys(state.connections).length?'No matching models':'No models available. Sign in to configure a provider.'}</p>`;
}
const modelActions = () => `<div class="model-actions"><button class="outline" data-action="save-default" ${availableModels().some(ref=>sameModel(ref,state.highlight))?'':'disabled'}>Set as default</button><button class="primary" data-action="select" ${availableModels().some(ref=>sameModel(ref,state.highlight))?'':'disabled'}>Select</button></div>`;
const configuredHint = '<p class="auth-note">Only showing models from configured providers.</p>';
const refreshStatus = () => `<p class="detail refresh-status" role="status">${state.catalogStatus}</p>`;
function combined() {
  return `${header('Providers and models')}<main>${current()}${notice()}<h3>Providers</h3><div class="group">${providers.filter(provider=>state.connections[provider.id]).map(provider=>`<button class="row" data-action="provider-login" data-provider="${provider.id}">${avatar(provider)}<span class="body"><span class="name">${provider.name}</span><div class="detail">${state.connections[provider.id]==='oauth'?'Account configured':'API key configured'}</div></span><span class="pill connected">Configured</span></button>`).join('')}<button class="row" data-action="login"><span class="avatar" aria-hidden="true">+</span><span class="body"><span class="name">Sign in</span><div class="detail">Configure a provider</div></span><span class="chevron" aria-hidden="true">&rsaquo;</span></button></div><h3>Models</h3><div class="group"><button class="row" data-action="picker"><span class="body"><span class="name">Choose model</span><div class="detail">Select for this conversation or set a default</div></span><span class="chevron" aria-hidden="true">&rsaquo;</span></button></div></main>`;
}
function providerFirst() {
  const shown=providers.filter(provider=>matches(state.query,`${provider.name} ${provider.plan}`));
  return `${header('Providers and models')}<main><h2>Your accounts</h2><p class="sub">Configure a provider, then choose a model.</p><button class="primary wide" data-action="login">Sign in</button>${notice()}${search('provider-home-search','Search providers',state.query)}${shown.map(provider=>`<section class="provider-card"><button class="row" data-action="expand" data-provider="${provider.id}" aria-expanded="${state.expanded===provider.id}">${avatar(provider)}<span class="body"><span class="name">${provider.name}</span><div class="detail">${provider.plan}</div></span>${state.connections[provider.id]?'<span class="pill connected">Configured</span>':'<span class="chevron" aria-hidden="true">'+(state.expanded===provider.id?'&minus;':'+')+'</span>'}</button>${state.expanded===provider.id?`<div class="provider-models"><p>${state.connections[provider.id]?'This provider is configured.':provider.plan}</p><button class="${state.connections[provider.id]?'text':'primary'}" data-action="provider-login" data-provider="${provider.id}">Configure provider</button>${state.connections[provider.id]?`<button class="primary" data-action="picker" data-provider="${provider.id}">Choose model</button>`:''}</div>`:''}</section>`).join('') || '<p class="empty">No matching providers</p>'}${current()}</main>`;
}
function modelFirst() {
  return `${header('Choose model')}<main>${current()}${notice()}<div class="section-line"><h3>Models</h3><button class="text" data-action="login">Sign in</button></div>${configuredHint}${search('model-search','Search models',state.query)}<div class="model-results" role="radiogroup" aria-label="Available models">${modelList()}</div>${refreshStatus()}${modelActions()}</main>`;
}
function render() {
  const focus=document.activeElement;
  const focusedId=focus?.id;
  const position=focus?.selectionStart;
  app.innerHTML=variant==='1'?combined():variant==='2'?providerFirst():modelFirst();
  if(focusedId){const replacement=app.querySelector(`#${focusedId}`);if(replacement){replacement.focus();replacement.setSelectionRange(position,position)}}
}
function showDialog(flow) {
  state.dialog=flow;
  drawDialog();
  if(!overlay.open)overlay.showModal();
}
function closeDialog() {state.dialog=null;overlay.close()}
function cancelDialog() {
  const back=state.dialog?.back;
  if(back)showDialog({...back});else closeDialog();
}
function methodOption(label,description,action,attributes='') {
  return `<button class="method" data-action="${action}" ${attributes}><span><strong>${label}</strong>${description?`<small>${description}</small>`:''}</span><span class="chevron" aria-hidden="true">&rsaquo;</span></button>`;
}
function providerStatus(provider,authType) {
  const configured=state.connections[provider.id];
  if(!configured)return 'Not configured';
  if(configured===authType)return 'Configured';
  return configured==='oauth'?(provider.subscription===false?'Account configured':'Subscription configured'):'API key configured';
}
function flowChoice(provider,flow) {
  if(flow==='browser')return provider.id==='radius'?'Sign in with browser (recommended)':'Browser login (default)';
  if(flow==='device')return provider.id==='radius'?'Sign in with device code (when signing in from another device)':'Device code login (headless)';
  return 'Copy code login (headless)';
}
function manualPrompt(provider,stage) {
  if(stage==='code')return 'Paste the code Anthropic shows after you sign in:';
  if(provider.id==='openai')return 'Complete login in your browser, or paste the final redirect URL here:';
  if(provider.id==='openrouter')return 'Complete sign-in in your browser, or paste the authorization code / redirect URL here:';
  return 'Complete login in your browser, or paste the authorization code / redirect URL here:';
}
function drawDialog() {
  const flow=state.dialog;
  if(!flow)return;
  const provider=providerById(flow.provider);
  const cancel='<button class="text" data-action="cancel">Cancel</button>';
  const footer=`<div class="bottom">${cancel}</div>`;
  if(flow.stage==='auth-type'||flow.stage==='provider-method') {
    const direct=flow.stage==='provider-method';
    overlay.innerHTML=`<h2>${direct?`Select authentication method for ${provider.name}:`:'Select authentication method:'}</h2>${!direct||provider.flows?methodOption(direct&&provider.oauthLabel?provider.oauthLabel:'Sign in with an account',direct?provider.plan:'Use an account or subscription','auth-type','data-method="oauth"'):''}${!direct||provider.key?methodOption('Sign in with an API key',direct?'Use your API credentials':'Use an API provider','auth-type','data-method="api_key"'):''}${footer}`;
  } else if(flow.stage==='providers') {
    const shown=providers.filter(item=>flow.authType==='oauth'?item.flows:item.key).filter(item=>matches(flow.query,`${item.name} ${item.id} ${item.plan} ${flow.authType}`));
    overlay.innerHTML=`<h2>Select provider to configure:</h2><p class="sub">${flow.authType==='oauth'?'Sign in with an account':'Sign in with an API key'}</p>${search('auth-search','Search providers',flow.query)}<div class="scroll-list">${shown.map(item=>`<button class="row" data-action="configure" data-provider="${item.id}">${avatar(item)}<span class="body"><span class="name">${item.name}</span><div class="detail">${providerStatus(item,flow.authType)}</div></span><span class="chevron" aria-hidden="true">&rsaquo;</span></button>`).join('') || '<p class="empty">No matching providers</p>'}</div>${footer}`;
  } else if(flow.stage==='picker') {
    overlay.innerHTML=`<h2>Choose model</h2>${configuredHint}<button class="text" data-action="login">Sign in</button>${search('model-search','Search models',state.query)}<div class="scroll-list model-results" role="radiogroup" aria-label="Available models">${modelList()}</div>${refreshStatus()}${modelActions()}${footer}`;
  } else {
    const title=`<div class="dialog-top">${avatar(provider)}<div><h2>${flow.authType==='api_key'?'Configure':'Login to'} ${provider.name}</h2><p>${provider.plan}</p></div></div>`;
    if(flow.stage==='flow-choice') {
      overlay.innerHTML=`${title}<p class="sub">${provider.id==='radius'?'Sign in to Radius:':`Select ${provider.id==='openai-codex'?'OpenAI Codex':provider.name} login method:`}</p>${provider.flows.map(method=>methodOption(flowChoice(provider,method),'','start',`data-flow="${method}"`)).join('')}${footer}`;
    } else if(flow.stage==='enterprise') {
      overlay.innerHTML=`${title}<label class="field" for="auth-value">GitHub Enterprise URL/domain (blank for github.com)</label><input class="input" id="auth-value" placeholder="github.com" autocomplete="off"><div class="bottom">${cancel}<button class="primary" data-action="enterprise-submit">Continue</button></div>`;
    } else if(flow.stage==='key') {
      overlay.innerHTML=`${title}<label class="field" for="auth-value">Enter ${provider.key}</label><input class="input" id="auth-value" type="password" placeholder="demo-key" autocomplete="off"><div class="bottom">${cancel}<button class="primary" data-action="submit-key">Continue</button></div><p class="demo">Use a demo value. No credential is stored.</p>`;
    } else {
      const device=flow.stage==='device';
      const host=flow.enterprise || provider.host;
      overlay.innerHTML=`${title}<div class="step-icon">${icon('browser')}</div><p class="auth-url">https://${escapeHtml(host)}/${device?'device':'authorize'}</p>${device?`<div class="code">MYBT-2048</div><button class="primary wide" data-action="device-confirm">Open browser and copy code</button><p class="auth-note" role="status">${flow.opened?'Code copied. Browser open requested.':'Confirm to open the browser and copy the code.'}</p><p class="sub">Waiting for authentication...</p>`:`<p class="notice" role="status">Browser open requested.</p><div class="auth-link-actions"><button class="text" data-action="open-browser">Open browser</button><button class="text" data-action="copy-url">Copy URL</button></div><p class="detail" role="status">${flow.copied?'Copied URL to clipboard':flow.opened?'Browser open requested.':''}</p>${provider.id==='radius'?'<p class="sub">Continue in your browser.</p><p class="detail">Waiting for authentication...</p>':`<label class="field" for="auth-value">${manualPrompt(provider,flow.stage)}</label><input class="input" id="auth-value" placeholder="${flow.stage==='code'?'demo-code':'demo-redirect'}" autocomplete="off"><button class="outline wide" data-action="submit-code">Continue</button>`}`}<div class="demo-controls"><span>Prototype controls</span><button class="outline wide" data-action="approve">Simulate approval</button><button class="text wide" data-action="fail">Simulate failure</button></div>${footer}`;
    }
  }
}
function openModelPicker(providerId) {
  state.query=providerId || '';
  state.highlight=availableModels().find(ref=>sameModel(ref,state.current)) || availableModels()[0] || null;
  showDialog({stage:'picker'});
  refreshModels();
}
function refreshModels() {
  state.catalogStatus='Refreshing model catalogs...';
  document.querySelectorAll('.refresh-status').forEach(item=>item.textContent=state.catalogStatus);
  setTimeout(()=>{
    state.catalogStatus='Model catalogs refreshed.';
    document.querySelectorAll('.refresh-status').forEach(item=>item.textContent=state.catalogStatus);
  },450);
}
function startProvider(flow) {
  const provider=providerById(flow.provider);
  const stage=flow.authType==='api_key'?'key':provider.flows.length>1?'flow-choice':provider.id==='github-copilot'?'enterprise':provider.flows[0];
  showDialog({...flow,stage});
}
function completeLogin() {
  const flow=state.dialog;
  const provider=providerById(flow.provider);
  state.connections[provider.id]=flow.authType;
  state.expanded=provider.id;
  state.query='';
  state.error=false;
  state.notice=flow.authType==='oauth'?`Logged in to ${provider.name}.`:`Saved API key for ${provider.name}.`;
  if(!state.current){
    state.current={provider:provider.id,model:provider.default};
    state.default={...state.current};
    state.highlight={...state.current};
    state.notice+=` Selected ${provider.default}.`;
  }
  state.catalogStatus='Model catalogs refreshed.';
  closeDialog();
  render();
  refreshModels();
}
function chooseModel(persist) {
  if(!availableModels().some(ref=>sameModel(ref,state.highlight)))return;
  state.current={provider:state.highlight.provider,model:state.highlight.model};
  if(persist)state.default={...state.current};
  state.notice=persist?`Default model: ${state.current.provider}/${state.current.model}`:`Model: ${state.current.model}`;
  state.error=false;
  closeDialog();
  render();
}
function redrawPreservingInput(id,position) {
  if(state.dialog)drawDialog();else render();
  const replacement=document.getElementById(id);
  replacement?.focus();
  replacement?.setSelectionRange(position,position);
}
document.addEventListener('input',event=>{
  const input=event.target;
  if(input.id==='auth-search')state.dialog.query=input.value;
  else if(input.id==='model-search'){
    state.query=input.value;
    state.highlight=availableModels()[0] || null;
  } else if(input.id==='provider-home-search')state.query=input.value;
  else return;
  redrawPreservingInput(input.id,input.selectionStart);
});
document.addEventListener('click',async event=>{
  const target=event.target.closest('[data-action]');
  if(!target)return;
  const action=target.dataset.action;
  const providerId=target.dataset.provider;
  if(action==='reset'){
    Object.assign(state,{query:'',current:initialModel(),default:initialModel(),highlight:initialModel(),connections:initialConnections(),expanded:'openai',notice:'',error:false});
    closeDialog();render();
  }
  if(action==='login')showDialog({stage:'auth-type'});
  if(action==='provider-login'){
    const provider=providerById(providerId);
    if(provider.flows&&provider.key)showDialog({stage:'provider-method',provider:providerId});
    else startProvider({provider:providerId,authType:provider.flows?'oauth':'api_key'});
  }
  if(action==='auth-type'){
    const previous=state.dialog;
    if(previous.stage==='provider-method')startProvider({provider:previous.provider,authType:target.dataset.method,back:{...previous}});
    else showDialog({stage:'providers',authType:target.dataset.method,query:'',back:{stage:'auth-type'}});
  }
  if(action==='configure')startProvider({provider:providerId,authType:state.dialog.authType,back:{...state.dialog}});
  if(action==='start')showDialog({...state.dialog,stage:target.dataset.flow});
  if(action==='enterprise-submit'){
    const input=overlay.querySelector('#auth-value').value.trim();
    let domain='github.com';
    try {
      if(input)domain=new URL(input.includes('://')?input:`https://${input}`).hostname;
      if(!domain)throw new Error('Invalid domain');
    } catch {
      state.notice='Failed to login to GitHub Copilot: Invalid GitHub Enterprise URL/domain';
      state.error=true;
      closeDialog();render();return;
    }
    showDialog({...state.dialog,stage:'device',enterprise:domain});
  }
  if(action==='picker')openModelPicker(providerId);
  if(action==='expand'){state.expanded=state.expanded===providerId?null:providerId;render()}
  if(action==='highlight'){
    state.highlight={provider:providerId,model:target.dataset.model};
    if(state.dialog)drawDialog();else render();
  }
  if(action==='select')chooseModel(false);
  if(action==='save-default')chooseModel(true);
  if(action==='cancel')cancelDialog();
  if(action==='open-browser')showDialog({...state.dialog,opened:true});
  if(action==='copy-url'||action==='device-confirm'){
    const flow=state.dialog;
    const text=action==='device-confirm'?'MYBT-2048':`https://${providerById(flow.provider).host}/authorize`;
    await navigator.clipboard.writeText(text);
    if(state.dialog===flow)showDialog({...flow,copied:true,opened:action==='device-confirm'||flow.opened});
  }
  if(action==='approve')completeLogin();
  if(action==='submit-key'||action==='submit-code'){
    if(overlay.querySelector('#auth-value').value.trim())completeLogin();
  }
  if(action==='fail'){
    const flow=state.dialog;
    state.notice=flow.authType==='oauth'?`Failed to login to ${providerById(flow.provider).name}: Authorization was denied.`:`Failed to save API key for ${providerById(flow.provider).name}.`;
    state.error=true;
    closeDialog();render();
  }
});
document.addEventListener('keydown',event=>{
  if(event.key==='Escape'&&state.dialog){event.preventDefault();cancelDialog();return}
  if(event.key==='Enter'&&state.dialog&&event.target.tagName==='INPUT'){
    const stage=state.dialog.stage;
    const action=stage==='key'?'submit-key':stage==='enterprise'?'enterprise-submit':stage==='providers'?'configure':stage==='picker'?null:'submit-code';
    if(action){event.preventDefault();overlay.querySelector(`[data-action="${action}"]`)?.click();return}
  }
  const picking=state.dialog?.stage==='picker'||!state.dialog&&variant==='3';
  if(!picking)return;
  if(event.key==='ArrowDown'||event.key==='ArrowUp'){
    event.preventDefault();
    const rows=availableModels();
    if(!rows.length)return;
    const index=rows.findIndex(ref=>sameModel(ref,state.highlight));
    state.highlight=rows[(index+(event.key==='ArrowDown'?1:rows.length-1))%rows.length];
    if(state.dialog)drawDialog();else render();
  }
  if(event.key==='Enter'){event.preventDefault();chooseModel(false)}
  if(event.ctrlKey&&event.key.toLowerCase()==='s'){event.preventDefault();chooseModel(true)}
});
overlay.addEventListener('cancel',event=>{event.preventDefault();cancelDialog()});
overlay.addEventListener('click',event=>{
  if(event.target!==overlay)return;
  const rect=overlay.getBoundingClientRect();
  if(event.clientX<rect.left||event.clientX>rect.right||event.clientY<rect.top||event.clientY>rect.bottom)cancelDialog();
});
render();
if(variant==='1')openModelPicker();
if(variant==='3')refreshModels();
