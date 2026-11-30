const {chromium}=require(process.env.FINFLOW_PLAYWRIGHT_MODULE || 'playwright');
const assert=require('node:assert/strict'),path=require('path');
const OUT=process.env.FINFLOW_UI_OUTPUT || path.resolve(__dirname,'../.run/internal-beta');require('node:fs').mkdirSync(OUT,{recursive:true});
const BASE=process.env.FINFLOW_UI_BASE || 'http://127.0.0.1:5174';
(async()=>{
 const browser=await chromium.launch({headless:true,...(process.env.FINFLOW_CHROMIUM_PATH ? {executablePath:process.env.FINFLOW_CHROMIUM_PATH} : {})});
 try{
  const page=await browser.newPage({viewport:{width:1200,height:900}});const errors=[],posts=[];page.on('pageerror',e=>errors.push(String(e)));
  const src=await (await page.request.get(BASE+'/src/components/AgentWorkOverview.vue')).text();const vue=src.match(/from "([^"]*\/vue.js[^\"]*)"/)[1];
  const store=await (await page.request.get(BASE+'/src/stores/assistant.ts')).text();const pinia=store.match(/from "([^"]*pinia[^\"]*)"/)[1];
  const work={id:'work',sessionId:'session',title:'内测：资料分析、长标题工作流与成果交付检查',goal:'验证完整路径',status:'SUCCEEDED',createdAt:'2026-11-01T00:00:00Z',stages:[{id:'report',title:'分析资料并生成结果',status:'SUCCEEDED',inputs:[],outputs:[]}]};
  const resource={id:'file',projectId:'project',name:'分析报告.pdf',currentVersion:2,resourceType:'KNOWLEDGE_FILE',group:'KNOWLEDGE',mediaType:'application/pdf',sizeBytes:1024,status:'READY'};
  const definition={id:'definition',version:1,verified:false,hash:'hash',createdAt:'2026-11-01T00:00:00Z',implementation:{title:'分析资料',steps:[{id:'report',title:'分析资料',kind:'PROMPT',code:'summarize',outputName:'分析报告.pdf',inputs:[]}],modelSnapshot:{},results:[{stepId:'report',title:'分析报告',scope:'PER_RUN'}]}};
  let state={definition,runs:[],artifacts:[]},ready=false,dropNext=true,repairReady=true,reviewRows=[],feedbackRows=[{id:'feedback',runId:'run',actor:'tester',note:'预览失败时应该能下载文件',createdAt:new Date().toISOString(),status:'OPEN',resolution:'',revision:0}];
  let component='AgentWorkOverview',props={project:{id:'project',name:'内测项目'},resources:[resource]};
  await page.route(BASE+'/api/**',async route=>{
   const req=route.request(),url=req.url();let result=[];
   if(req.method()!=='GET')posts.push({url,data:req.postDataJSON()});
   if(url.endsWith('/check-repair')){await new Promise(resolve=>setTimeout(resolve,100));result={ready:repairReady,definitionId:'definition',message:repairReady?'执行条件检查通过，历史执行结果保持不变。':'尚未找到可靠回执，将由 Agent 继续排查。',repaired:[],issues:repairReady?[]:[{stepId:'report',title:'执行记录',message:'提交结果缺少可靠回执'}]};}
   else if(url.endsWith('/messages')&&req.method()==='POST')result={assistantMessage:'已检查已有证据，仍缺少可确认的回执；没有重复发送。',plan:null,context:null};
   else if(url.endsWith('/preflight'))result={ready,definitionId:'definition',issues:ready?[]:[{title:'分析资料',message:'输入文件已删除，请补充资料'}]};
   else if(url.endsWith('/runs')&&req.method()==='POST'){
    if(dropNext){dropNext=false;return route.abort('connectionfailed')}
    result={id:'run',definitionId:'definition',requestId:req.postDataJSON().requestId,status:'QUEUED',queuePosition:1,createdAt:new Date().toISOString(),snapshot:{},stages:[{id:'report',title:'分析资料',status:'PENDING',inputs:[],output:null,error:''}],error:'',quality:{status:'NOT_CONFIGURED',checks:[]}};state.runs=[result];
   }else if(url.endsWith('/cancel')){state.runs[0].status='CANCEL_REQUESTED';result={}}
   else if(url.endsWith('/implementation'))result=state;
   else if(url.endsWith('/works'))result=[work];
   else if(url.endsWith('/assistant/sessions'))result=[{id:'session',projectId:'project',title:'此工作对话'}];
   else if(url.endsWith('/reviews')){if(req.method()==='POST'){result={id:'review',runId:state.runs[0].id,...req.postDataJSON(),actor:'tester',createdAt:new Date().toISOString()};reviewRows=[result]}else result=reviewRows;}
   else if(new URL(url).pathname.endsWith('/preview'))return route.fulfill({status:503,json:{message:'预览服务暂不可用'}});
   else if(url.endsWith('/support/metrics'))result={total:4,completed:2,terminal:3,counts:{SUCCEEDED:2,FAILED:1,RUNNING:1},medianSeconds:10,p95Seconds:25,sampleLimited:false,recentFailures:[],longRunning:[],usage:{observedRuns:1,inputTokens:100,outputTokens:20,cachedInputTokens:40,scope:'仅统计已返回用量，不等同于账单金额'}};
   else if(url.endsWith('/support/feedback'))result=feedbackRows;
   else if(url.includes('/support/feedback/')&&req.method()==='PATCH'){const data=req.postDataJSON();feedbackRows=[{...feedbackRows[0],...data,revision:feedbackRows[0].revision+1}];result={}}
   await route.fulfill({json:result});
  });
  await page.route('**/__beta-check',r=>r.fulfill({contentType:'text/html',body:`<html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><body style="margin:0;background:white"><div id="app"></div><script type="module">import {createApp,h} from '${vue}';import {createPinia} from '${pinia}';import Comp from '/src/components/${component}.vue';import {useAssistantStore} from '/src/stores/assistant.ts';import '/src/style.css';import '/src/styles/foundation.css';import '/src/styles/assistant.css';const pinia=createPinia();window.assistant=useAssistantStore(pinia);createApp({render:()=>h(Comp,${JSON.stringify(props)})}).use(pinia).mount('#app');</script></body></html>`}));
  async function mount(){await page.goto(BASE+'/__beta-check');}
  async function screenshots(name){for(const width of [1200,390]){await page.setViewportSize({width,height:900});await page.screenshot({path:path.join(OUT,`${name}-${width}.png`),fullPage:true});assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),`${name} overflow ${width}`)}}
  await mount();await page.getByRole('button',{name:'执行',exact:true}).waitFor();assert.equal(await page.locator('.work-application-input').count(),0);assert.equal(await page.locator('.execution-content').count(),0);
  await page.getByRole('button',{name:'执行',exact:true}).click();await page.getByText('这项工作需要处理',{exact:true}).waitFor();assert.equal(posts.length,0);
  state.definition={...definition,id:'updated-definition',version:2};await page.getByRole('button',{name:'执行',exact:true}).waitFor();assert.equal(await page.locator('.next-action').count(),0);state.definition=definition;
  // Draft persistence is verified in the composer component, which is no longer duplicated on a saved work page.
  component='WorkApplicationInput';props={projectId:'project',work,fixed:true};await mount();
  const input=page.locator('.work-application-input textarea');await input.fill('请保留这段没有提交的要求，刷新后继续编辑。');await page.reload();await input.waitFor();assert.equal(await input.inputValue(),'请保留这段没有提交的要求，刷新后继续编辑。');
  component='AgentWorkOverview';props={project:{id:'project',name:'内测项目'},resources:[resource]};await mount();
  ready=true;await page.getByRole('button',{name:'执行',exact:true}).click();await page.locator('.next-action').waitFor();assert.equal(posts.length,1);const firstId=posts[0].data.requestId;
  await page.reload();await page.getByRole('button',{name:'执行',exact:true}).waitFor();
  await page.getByRole('button',{name:'执行',exact:true}).evaluate(el=>{el.click();el.click()});
  await page.waitForFunction(()=>document.querySelector('.execution-health')?.textContent.includes('已接收'));
  assert.equal(posts.filter(p=>p.url.endsWith('/runs')).length,2);assert.equal(posts[1].data.requestId,firstId);
  await page.evaluate(()=>{window.dispatchEvent(new Event('offline'))}); // actual offline state is checked separately
  await page.context().setOffline(true);await page.getByText(/网络已断开/).waitFor();
  await page.context().setOffline(false);await page.waitForFunction(()=>document.querySelector('.execution-health')?.textContent.includes('已接收'));
  state.runs[0].status='RUNNING';state.runs[0].stages[0].status='RUNNING';await page.reload();await page.getByRole('button',{name:'中止',exact:true}).click();await page.getByText(/已请求停止/).waitFor();
  state.runs[0].status='FAILED';state.runs[0].error='服务重启中断执行；已保存成果保留';state.runs[0].canResume=true;state.runs[0].resumeBlockedReason='';state.runs[0].stages[0]={...state.runs[0].stages[0],status:'SUCCEEDED',output:{resourceId:'file',version:1,name:'分析报告.pdf',type:'FILE'}};
  await page.reload();await page.getByText('这项工作需要处理',{exact:true}).waitFor();await page.getByText(/中间成果 · 尚未通过完整执行验证/).waitFor();
  assert((await page.getByRole('link',{name:'下载成果',exact:true}).getAttribute('href')).endsWith('version=1'));
  await page.locator('.next-action-button').click();await page.getByRole('button',{name:'继续执行',exact:true}).waitFor();await screenshots('failed-result');
  state.runs[0].stages[0].error='已保存本次处理记录，检查后继续处理。';state.runs[0].stages[0].inputs=[{resourceId:'file',version:1}];
  repairReady=false;work.title='黄金实时报价查询与邮件通知';state.runs[0].canResume=false;state.runs[0].resumeBlockedReason='步骤可能已经写入或提交，请先核验结果，不能自动重放';
  await page.reload();await page.getByText('这项工作需要处理',{exact:true}).waitFor();
  assert.equal(await page.locator('.next-action').count(),1);assert.equal(await page.getByRole('button',{name:'执行',exact:true}).count(),0);assert.equal(await page.locator('.work-application-input').count(),0);
  assert.equal(await page.locator('.execution-receipt[open]').count(),0);assert.equal(await page.locator('.execution-receipt form').count(),0);assert.equal(await page.locator('.execution-content').count(),0);
  assert.equal(await page.getByRole('button',{name:'记录核对结果',exact:true}).count(),0);
  // The three secondary disclosures share geometry and typography in both layouts.
  for(const width of [1200,390]){
   await page.setViewportSize({width,height:900});
   const rows=page.locator('.work-disclosure > summary');assert.equal(await rows.count(),3);
   const styles=await rows.evaluateAll(els=>els.map(el=>{const css=getComputedStyle(el),r=el.getBoundingClientRect();return{font:css.fontFamily,size:css.fontSize,weight:css.fontWeight,line:css.lineHeight,color:css.color,height:r.height,left:r.left,top:r.top}}));
   for(const row of styles.slice(1)){for(const key of ['font','size','weight','line','color','height','left'])assert.equal(row[key],styles[0][key],`disclosure ${key} at ${width}`)}
   for(let i=1;i<styles.length;i++)assert.equal(styles[i].top,styles[i-1].top+styles[i-1].height,'consistent disclosure row spacing');
   const borders=await page.evaluate(()=>{const notice=document.querySelector('.next-action').getBoundingClientRect(),progress=document.querySelector('.work-progress-row').getBoundingClientRect();return [...document.querySelectorAll('.agent-work-overview *')].flatMap(el=>{const r=el.getBoundingClientRect(),c=getComputedStyle(el);return r.width>=notice.width-2 ? [[r.top,c.borderTopWidth],[r.bottom,c.borderBottomWidth]].filter(([y,w])=>parseFloat(w)>0 && y>=notice.bottom-2 && y<=progress.top+2).map(([y])=>y):[]})});
   assert.equal(new Set(borders).size,1,`one section divider at ${width}`);
   await page.screenshot({path:path.join(OUT,`disclosures-closed-${width}.png`),fullPage:true});assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'closed disclosures overflow');
   await page.setViewportSize({width,height:900});
   for(let i=0;i<3;i++){await rows.nth(i).focus();await page.keyboard.press('Enter');assert(await rows.nth(i).evaluate(el=>el.parentElement.open),'keyboard disclosure expansion')}
   await page.getByRole('button',{name:'反馈问题',exact:true}).waitFor();
   await page.screenshot({path:path.join(OUT,`disclosures-expanded-${width}.png`),fullPage:true});assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'expanded disclosures overflow');
   for(let i=0;i<3;i++){await rows.nth(i).focus();await page.keyboard.press('Enter')}
  }
  await screenshots('check-repair');const beforeRepair=posts.filter(p=>p.url.endsWith('/check-repair')).length;const beforeRuns=posts.filter(p=>p.url.endsWith('/runs')).length;
  await page.locator('.next-action-button').evaluate(el=>{el.click();el.click()});await page.waitForFunction(()=>window.assistant.currentRequest.includes('检查并修复这项工作') && !window.assistant.busy);
  assert.equal(posts.filter(p=>p.url.endsWith('/check-repair')).length,beforeRepair+1);assert.equal(posts.filter(p=>p.url.endsWith('/runs')).length,beforeRuns);assert.equal(posts.filter(p=>p.url.endsWith('/reviews')).length,0);
  const request=posts.find(p=>p.url.endsWith('/messages'));assert(request.url.includes('/sessions/session/'));assert.match(request.data.text,/不授权重新执行业务、发送邮件或再次提交/);assert.match(request.data.text,/不要让我填写核对表/);
  assert.equal(await page.locator('.execution-receipt[open]').count(),0);assert.equal(await page.locator('.execution-receipt form').count(),0);assert.equal(await page.evaluate(()=>window.assistant.input),'请保留这段没有提交的要求，刷新后继续编辑。');
  await screenshots('repair-result');
  await page.getByRole('button',{name:'运行详情',exact:true}).click();await page.locator('.execution-content').waitFor();await page.getByRole('button',{name:'运行详情',exact:true}).click();
  await page.getByText('执行记录与反馈',{exact:true}).click();await page.getByRole('button',{name:'反馈问题',exact:true}).click();await page.locator('.execution-receipt form textarea').fill('检查修复后仍需继续定位原因');await page.getByRole('button',{name:'保存记录',exact:true}).click();await page.waitForFunction(()=>!document.querySelector('.execution-receipt[open]'));assert.equal(posts.filter(p=>p.url.endsWith('/reviews')).at(-1).data.kind,'FEEDBACK');assert.equal(posts.some(p=>p.url.endsWith('/reviews')&&p.data.kind==='VERIFICATION'),false);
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
  component='AccountSettings';props={username:'admin',admin:true};await mount();await page.getByText('用户反馈（最近 100 条）',{exact:true}).click();await page.getByLabel('反馈处理状态').selectOption('RESOLVED');await page.getByLabel('反馈处理说明').fill('已修复下载入口并完成验证');await page.getByRole('button',{name:'保存处理结果'}).click();await page.waitForFunction(()=>document.querySelector('[aria-label="反馈处理状态"]')?.value==='RESOLVED');assert(posts.some(p=>p.url.endsWith('/support/feedback/feedback')&&p.data.expectedRevision===0));
  await page.getByText('内测运行概况 · 最近7天',{exact:true}).click();await page.getByText(/已观测 1 轮模型用量/).waitFor();await screenshots('feedback-metrics');
  assert.deepEqual(errors,[]);console.log('PASS consistent disclosure typography/spacing/keyboard controls; single divider; long titles and empty output; correct conversation and retained old draft; one next action; no duplicate composer; automatic check and repair; one Agent handoff; no manual verification or business replay; collapsed history/details; preflight/no mutation; draft reload; lost response stable request key; double-click; offline recovery; stop acknowledgement; failed intermediate output exact download; preview fallback; feedback resolution; metrics; desktop/mobile');
 }finally{await browser.close()}
})().catch(e=>{console.error(e);process.exitCode=1});
