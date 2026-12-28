const {chromium}=require(process.env.FINFLOW_PLAYWRIGHT_MODULE || 'playwright');
const assert=require('node:assert/strict'),path=require('path');
const OUT=process.env.FINFLOW_UI_OUTPUT || path.resolve(__dirname,'../.run/internal-beta');require('node:fs').mkdirSync(OUT,{recursive:true});
const BASE=process.env.FINFLOW_UI_BASE || 'http://127.0.0.1:5174';
(async()=>{
 const browser=await chromium.launch({headless:true,...(process.env.FINFLOW_CHROMIUM_PATH ? {executablePath:process.env.FINFLOW_CHROMIUM_PATH} : {})});
 try{
  const page=await browser.newPage({viewport:{width:1200,height:900}});page.setDefaultTimeout(6500);const errors=[],posts=[],requests=[];page.on('pageerror',e=>errors.push(String(e)));
  const src=await (await page.request.get(BASE+'/src/components/AgentWorkOverview.vue')).text();const vue=src.match(/from "([^"]*\/vue.js[^\"]*)"/)[1];
  const store=await (await page.request.get(BASE+'/src/stores/assistant.ts')).text();const pinia=store.match(/from "([^"]*pinia[^\"]*)"/)[1];
  const work={id:'work',sessionId:'session',title:'内测：资料分析、长标题工作流与成果交付检查',goal:'验证完整路径',status:'SUCCEEDED',createdAt:'2026-11-01T00:00:00Z',stages:[{id:'report',title:'分析资料并生成结果',status:'SUCCEEDED',inputs:[],outputs:[]}]};
  const resource={id:'file',projectId:'project',name:'分析报告.pdf',currentVersion:2,resourceType:'KNOWLEDGE_FILE',group:'KNOWLEDGE',mediaType:'application/pdf',sizeBytes:1024,status:'READY'};
  const definition={id:'definition',version:1,verified:false,hash:'hash',createdAt:'2026-11-01T00:00:00Z',implementation:{title:'分析资料',steps:[{id:'report',title:'分析资料',kind:'PROMPT',code:'summarize',outputName:'分析报告.pdf',inputs:[]}],modelSnapshot:{},results:[{stepId:'report',title:'分析报告',scope:'PER_RUN'}]}};
  let state={definition,runs:[],artifacts:[]},ready=false,dropNext=true,repairReady=false;
  let component='AgentWorkOverview',props={project:{id:'project',name:'内测项目'},resources:[resource]};
  let demo=true;
  const taskId='browser-test', hash='test-hash';
  await page.route('**/guided?*',route=>route.fulfill({contentType:'text/html',body:`<script>
    const params=new URLSearchParams(location.search),nonce=params.get('nonce'),origin=params.get('parent')
    const notify=data=>parent.postMessage({nonce,...data},origin)
    let status=${JSON.stringify(demo?'DRAFT':'REVIEW')}
    addEventListener('message',e=>{
      if(e.source!==parent || e.origin!==origin || e.data.nonce!==nonce)return
      const {action,seq,data}=e.data
      if(action==='review')status=data.accepted?'ACCEPTED':'REJECTED'
      notify({type:'result',seq,value:{id:'rec',status,python:'test',program:{parameters:[]},last:{id:'browser-test',programHash:'test-hash',accepted:status==='ACCEPTED'}}})
    })
    notify({type:'ready'})
  </script>`}))
  await page.route(BASE+'/api/**',async route=>{
   const req=route.request(),url=req.url();requests.push(url);let result=[];
   if(req.method()!=='GET')posts.push({url,data:req.postDataJSON()});
   if(url.endsWith('/guided-browser/'+taskId))result={taskId,sessionId:'session',files:[],title:'网页示范',goal:'本地模拟',url:'https://example.invalid/',saved:demo?null:{version:{programHash:hash},program:{parameters:[]}}};
   else if(url.endsWith('/check-repair')){await new Promise(resolve=>setTimeout(resolve,100));result={ready:repairReady,definitionId:'definition',message:repairReady?'执行条件检查通过，历史执行结果保持不变。':'尚未找到可靠回执，将由 Agent 继续排查。',repaired:[],issues:repairReady?[]:[{stepId:'report',title:'执行记录',message:'提交结果缺少可靠回执'}]};}
   else if(url.endsWith('/messages')&&req.method()==='POST')result={assistantMessage:'已检查已有证据，仍缺少可确认的回执；没有重复发送。',plan:null,context:null};
   else if(url.endsWith('/preflight'))result={ready,definitionId:'definition',issues:ready?[]:[{title:'分析资料',message:'输入文件已删除，请补充资料'}]};
   else if(url.endsWith('/runs')&&req.method()==='POST'){
    if(dropNext){dropNext=false;return route.abort('connectionfailed')}
    result={id:'run',definitionId:'definition',requestId:req.postDataJSON().requestId,status:'QUEUED',queuePosition:1,createdAt:new Date().toISOString(),snapshot:{},stages:[{id:'report',title:'分析资料',status:'PENDING',inputs:[],output:null,error:''}],error:'',quality:{status:'NOT_CONFIGURED',checks:[]}};state.runs=[result];
   }else if(url.endsWith('/cancel')){state.runs[0].status='CANCEL_REQUESTED';result={}}
   else if(url.endsWith('/implementation'))result=state;
   else if(url.endsWith('/works'))result=[work];
   else if(url.endsWith('/assistant/sessions'))result=[{id:'session',projectId:'project',title:'此工作对话'}];
   else if(new URL(url).pathname.endsWith('/preview'))return route.fulfill({status:503,json:{message:'预览服务暂不可用'}});
   else if(url.endsWith('/support/metrics'))result={total:4,completed:2,terminal:3,counts:{SUCCEEDED:2,FAILED:1,RUNNING:1},medianSeconds:10,p95Seconds:25,sampleLimited:false,recentFailures:[],longRunning:[],usage:{observedRuns:1,inputTokens:100,outputTokens:20,cachedInputTokens:40,scope:'仅统计已返回用量，不等同于账单金额'}};
   await route.fulfill({json:result});
  });
  await page.route('**/__beta-check',r=>r.fulfill({contentType:'text/html',body:`<html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><body style="margin:0;background:white"><div id="app"></div><script type="module">import {createApp,h} from '${vue}';import {createPinia} from '${pinia}';import Comp from '/src/components/${component}.vue';import {useAssistantStore} from '/src/stores/assistant.ts';import '/src/style.css';import '/src/styles/foundation.css';import '/src/styles/assistant.css';const pinia=createPinia();window.assistant=useAssistantStore(pinia);createApp({render:()=>h(Comp,${JSON.stringify(props)})}).use(pinia).mount('#app');</script></body></html>`}));
  async function mount(){await page.goto(BASE+'/__beta-check');}
  async function screenshots(name){for(const width of [1200,390]){await page.setViewportSize({width,height:900});await page.screenshot({path:path.join(OUT,`${name}-${width}.png`),fullPage:true});assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),`${name} overflow ${width}`)}}
  definition.implementation.usage={mode:'LINK',instructions:'每次只发新会议链接',placeholder:'粘贴本周会议链接',example:'这是本周的会议',inheritance:'沿用以往资料'};
  await mount();await page.getByRole('button',{name:'输入新链接'}).waitFor();
  assert.match(await page.locator('.workflow-usage').innerText(),/每次只发新会议链接/);
  const runCount=()=>posts.filter(x=>String(x.url||x).endsWith('/runs')).length;
  const prior=runCount();
  await page.getByRole('button',{name:'输入新链接'}).click();
  await page.waitForTimeout(150);assert.equal(runCount(),prior);
  delete definition.implementation.usage;
  await mount();await page.getByRole('button',{name:'执行',exact:true}).waitFor();assert.equal(await page.locator('.work-application-input').count(),0);assert.equal(await page.locator('.execution-content').count(),0);
  await page.getByRole('button',{name:'执行',exact:true}).click();
  await page.getByRole('alert').filter({hasText:'尚未找到可靠回执'}).waitFor();
  assert.deepEqual(posts.map(p=>p.url.split('/').at(-1)),['check-repair']);
  await page.getByRole('button',{name:'工序与版本'}).click();
  await page.getByRole('button',{name:'在 Agent 中修改要求'}).waitFor();
  assert.equal(await page.locator('.workflow-settings textarea').count(),0);
  await page.getByRole('button',{name:'在 Agent 中修改要求'}).click();
  await page.waitForFunction(()=>window.assistant.open && window.assistant.input.includes('分析资料'));
  assert.equal(await page.locator('dialog[open]').count(),0);
  // No inline composer even without a saved definition.
  state.definition=null;await page.reload();await page.locator('.next-action').waitFor();
  assert.equal(await page.locator('.agent-work-overview textarea').count(),0);
  state.definition=definition;ready=true;repairReady=true;posts.length=0;await page.reload();
  await page.getByRole('button',{name:'执行',exact:true}).click();await page.getByRole('alert').waitFor();
  assert.equal(posts.length,1);const firstId=posts[0].data.requestId;
  await page.reload();await page.getByRole('button',{name:'执行',exact:true}).waitFor();
  await page.getByRole('button',{name:'执行',exact:true}).evaluate(el=>{el.click();el.click()});
  await page.waitForFunction(()=>document.querySelector('.execution-health')?.textContent.includes('已接收'));
  assert.equal(posts.filter(p=>p.url.endsWith('/runs')).length,2);assert.equal(posts[1].data.requestId,firstId);
  await page.evaluate(()=>{window.dispatchEvent(new Event('offline'))}); // actual offline state is checked separately
  await page.context().setOffline(true);await page.getByText(/网络已断开/).waitFor();
  await page.context().setOffline(false);await page.waitForFunction(()=>document.querySelector('.execution-health')?.textContent.includes('已接收'));
  state.runs[0].status='RUNNING';state.runs[0].stages[0].status='RUNNING';await page.reload();await page.getByRole('button',{name:'中止',exact:true}).click();await page.getByText(/已请求停止/).waitFor();
  state.runs[0].status='FAILED';state.runs[0].error='服务重启中断执行；已保存成果保留';state.runs[0].canResume=true;state.runs[0].resumeBlockedReason='';state.runs[0].stages[0]={...state.runs[0].stages[0],status:'SUCCEEDED',output:{resourceId:'file',version:1,name:'分析报告.pdf',type:'FILE'}};
  await page.reload();await page.getByText(/中间成果 · 尚未通过完整执行验证/).waitFor();
  assert((await page.getByRole('link',{name:'下载成果',exact:true}).getAttribute('href')).endsWith('version=1'));
  await page.getByRole('button',{name:'继续执行',exact:true}).waitFor();await screenshots('failed-result');
  state.runs[0].stages[0].error='已保存本次处理记录，检查后继续处理。';state.runs[0].stages[0].inputs=[{resourceId:'file',version:1}];
  state.submissionBlocked=true;repairReady=false;work.title='黄金实时报价查询与邮件通知';state.runs[0].canResume=false;state.runs[0].resumeBlockedReason='步骤可能已经写入或提交，不能自动重放';
  await page.reload();await page.getByText('上次提交状态未知',{exact:true}).waitFor();
  assert.equal(await page.locator('.next-action').count(),1);assert.equal(await page.getByRole('button',{name:'执行',exact:true}).count(),0);assert.equal(await page.locator('.work-application-input').count(),0);
  assert.equal(await page.locator('.execution-receipt[open]').count(),0);assert.equal(await page.locator('.execution-receipt form').count(),0);assert.equal(await page.locator('.execution-content').count(),0);
  assert.equal(await page.getByText(/核对结果|登记已核对的结果/).count(),0);
  // The three secondary disclosures share geometry and typography in both layouts.
  for(const width of [1200,390]){
   await page.setViewportSize({width,height:900});
   const rows=page.locator('.work-disclosure:not(.work-progress-disclosure) > summary');assert.equal(await rows.count(),3);
   const styles=await rows.evaluateAll(els=>els.map(el=>{const css=getComputedStyle(el),r=el.getBoundingClientRect();return{font:css.fontFamily,size:css.fontSize,weight:css.fontWeight,line:css.lineHeight,color:css.color,height:r.height,left:r.left,top:r.top}}));
   for(const row of styles.slice(1)){for(const key of ['font','size','weight','line','color','height','left'])assert.equal(row[key],styles[0][key],`disclosure ${key} at ${width}`)}
   for(let i=1;i<styles.length;i++)assert.equal(styles[i].top,styles[i-1].top+styles[i-1].height,'consistent disclosure row spacing');
   const borders=await page.evaluate(()=>{const notice=document.querySelector('.next-action').getBoundingClientRect(),progress=document.querySelector('.work-progress-row').getBoundingClientRect();return [...document.querySelectorAll('.agent-work-overview *')].flatMap(el=>{const r=el.getBoundingClientRect(),c=getComputedStyle(el);return r.width>=notice.width-2 ? [[r.top,c.borderTopWidth],[r.bottom,c.borderBottomWidth]].filter(([y,w])=>parseFloat(w)>0 && y>=notice.bottom-2 && y<=progress.top+2).map(([y])=>y):[]})});
   assert.equal(new Set(borders).size,1,`one section divider at ${width}`);
   await page.screenshot({path:path.join(OUT,`disclosures-closed-${width}.png`),fullPage:true});assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'closed disclosures overflow');
   await page.setViewportSize({width,height:900});
   for(let i=0;i<3;i++){await rows.nth(i).focus();await page.keyboard.press('Enter');assert(await rows.nth(i).evaluate(el=>el.parentElement.open),'keyboard disclosure expansion')}
   await page.locator('.execution-receipt .receipt-line').waitFor();
   assert.equal(await page.getByRole('button',{name:'反馈问题',exact:true}).count(),0);
   await page.screenshot({path:path.join(OUT,`disclosures-expanded-${width}.png`),fullPage:true});assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'expanded disclosures overflow');
   for(let i=0;i<3;i++){await rows.nth(i).focus();await page.keyboard.press('Enter')}
  }
  await screenshots('agent-handoff');
  const before=posts.length;
  await page.evaluate(()=>{window.assistant.open=false});
  await page.getByRole('button',{name:'打开 Agent',exact:true}).click();
  await page.waitForFunction(()=>window.assistant.sessionId==='session' && window.assistant.open);
  assert.equal(posts.length,before,'Opening Agent must not submit or replay anything');
  assert.equal(await page.locator('.execution-receipt form').count(),0);
  await page.getByRole('button',{name:'运行详情',exact:true}).click();await page.locator('.execution-content').waitFor();await page.getByRole('button',{name:'运行详情',exact:true}).click();
  await page.locator('.execution-receipt > summary').click();
  assert.equal(await page.locator('.execution-receipt form').count(),0);
  assert.equal(requests.some(url=>url.endsWith('/reviews')),false);
  await page.locator('.execution-receipt > summary').click();
  await page.evaluate(()=>{window.assistant.sessionId='another-session';window.assistant.sessionProjectId='project';window.assistant.historySessionId='another-session';window.assistant.input='';window.assistant.open=false;sessionStorage.setItem('finflow.draft.work:project:session:owner',JSON.stringify({text:'请保留这段没有提交的要求，刷新后继续编辑。',at:Date.now()}));});
  await page.getByRole('button',{name:'打开对话',exact:true}).click();await page.waitForFunction(()=>window.assistant.sessionId==='session' && window.assistant.open);
  assert.equal(await page.evaluate(()=>window.assistant.input),'请保留这段没有提交的要求，刷新后继续编辑。');assert.equal(await page.evaluate(()=>sessionStorage.getItem('finflow.draft.work:project:session:owner')),null);
  // Long titles and the no-output state must retain readable wrapping and reachable controls.
  work.title='黄金实时报价查询与邮件通知：多来源行情查询、资料整理及执行结果记录';
  definition.implementation.results[0].title='黄金报价与邮件发送核验记录：本轮处理结果和后续修复说明';
  state.runs[0].stages[0].output=null;await page.reload();await page.getByText('还没有已完成的成果',{exact:true}).waitFor();
  await screenshots('long-title-empty');
  const titleBox=await page.locator('.work-results-toolbar > strong').evaluate(el=>({scroll:el.scrollWidth,client:el.clientWidth,whiteSpace:getComputedStyle(el).whiteSpace}));assert(titleBox.scroll<=titleBox.client+1);assert.equal(titleBox.whiteSpace,'normal');
  await page.locator('.work-progress-disclosure > summary').click();await screenshots('progress-expanded');
  // A current-version preview failure has a download fallback independent of preview availability.
  component='ResourceWorkbench';props={resource:{...resource,name:'分析记录.log',mediaType:'text/plain',currentVersion:1},compact:true};await mount();await page.getByText('预览暂时无法显示',{exact:true}).waitFor();assert((await page.getByRole('link',{name:'下载原文件',exact:true}).getAttribute('href')).endsWith('version=1'));await screenshots('preview-fallback');
  component='ResourceWorkbench';props={resource:{...resource,resourceType:'DATASET',name:'分析.csv',mediaType:'text/csv'},compact:true};await mount();await page.getByText('预览暂时无法显示',{exact:true}).waitFor();assert.equal(await page.getByRole('link',{name:'下载原文件',exact:true}).getAttribute('href'),'/api/extract-jobs/file/download?version=2');
  component='AccountSettings';props={username:'admin',admin:true};await mount();assert.equal(await page.getByText(/用户反馈/).count(),0);
  await page.getByText('内测运行概况 · 最近7天',{exact:true}).click();await page.getByText(/已观测 1 轮模型用量/).waitFor();await screenshots('account-metrics');
  // A sandboxed page stands in for the recorder. Only an explicit Agent click can complete a task.
  const testBody=`<div id="app"></div><script type="module">
    import {createApp,h} from '${vue}';import {createPinia} from '${pinia}';
    import Guide from '/src/components/ManualBrowserComponent.vue';
    import Panel from '/src/components/AssistantPanel.vue';
    import {useAssistantStore} from '/src/stores/assistant.ts';
    const pinia=createPinia(),agent=window.assistant=useAssistantStore(pinia);
    agent.sessionId='session';agent.open=false;
    createApp({render:()=>[h(Guide,{taskId:'browser-test'}),h(Panel,{project:null})]}).use(pinia).mount('#app')
  </script>`;
  await page.route('**/__agent-browser',r=>r.fulfill({contentType:'text/html;charset=utf-8',body:testBody}));
  for (const accept of [true,false]) {
    demo=accept;
    const decisions=()=>posts.filter(p=>p.url.endsWith('/guided-browser/'+taskId));
    const before=decisions().length;
    await page.goto(BASE+'/__agent-browser');
    const dock=page.locator('aside.assistant-drawer #agent-browser-controls');
    const button=dock.getByRole('button',{name:accept?'通过并保存示范':'不通过，停止'});
    await button.waitFor();
    assert.equal(decisions().length,before);
    assert.equal(await page.locator('#app > .web-assist textarea').count(),0);
    await page.evaluate(()=>window.assistant.sessionId='other');
    await button.waitFor({state:'detached'});
    await page.evaluate(()=>window.assistant.sessionId='session');
    await button.click();
    await page.getByText(/已收到确认/).waitFor();
    assert.equal(decisions().length,before+1);
    assert.equal(decisions().at(-1).data.accepted,accept);
  }
  assert.deepEqual(errors,[]);console.log('PASS consistent disclosure typography/spacing/keyboard controls; single divider; long titles and empty output; correct conversation and retained old draft; one next action; no duplicate composer; automatic check and repair; one Agent handoff; no manual verification or business replay; collapsed history/details; preflight/no mutation; Agent draft migration; lost response stable request key; double-click; offline recovery; stop acknowledgement; failed intermediate output exact download; preview fallback; no support tickets; metrics; desktop/mobile');
 }finally{await browser.close()}
})().catch(e=>{console.error(e);process.exitCode=1});
