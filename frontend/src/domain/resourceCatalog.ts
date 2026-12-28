import type { WorkspaceResource, FixedWorkState, AgentWork } from '../api/client'
import type { BusinessObject, SourceCollection } from '../api/business'
export type Category = string
export type CatalogCategory = {id:string;title:string}
export const unfiled:CatalogCategory = {id:'UNFILED',title:'未分类'}
export type CatalogRule = {resourceId?:string|null;sessionId?:string|null;stepId?:string|null;groupKey:string;title:string;category:Category;viewLabel:string;hidden:boolean}
export type CatalogOutput = {resourceId:string;sessionId:string;stepId:string;runId:string;runStatus:string;date:string;title:string;category:Category;visible:boolean}
export type Catalog = {version:number;rules:CatalogRule[];categories:CatalogCategory[]}
export type CatalogMember = {resource:WorkspaceResource;viewLabel:string;runId:string;date:string;runStatus?:string;anchor:Pick<CatalogRule,'resourceId'|'sessionId'|'stepId'>}
export type CatalogEntry = {key:string;title:string;category:Category;members:CatalogMember[];object?:BusinessObject;collection?:SourceCollection;workTitle?:string;technical?:boolean}
export function readableName(name:string){return name.replace(/(?:\.view\.json|\.json\.md|\.(?:xlsx?|csv|tsv|json|md|txt|pptx?|docx?|pdf))$/i,'')}
export function ruleIdentity(rule:Pick<CatalogRule,'resourceId'|'sessionId'|'stepId'> & {groupKey?:string}){return rule.resourceId?`resource:${rule.resourceId}`:rule.sessionId?`step:${rule.sessionId}:${rule.stepId}`:rule.groupKey??''}
// BusinessService.mergeFile keeps an evidence archive per ledger. Show it from
// that ledger, keeping independently filed or orphaned archives accessible.
export function fileHistoryKey(object: BusinessObject) { return `files_${object.id}` }
export function buildCatalog(resources:WorkspaceResource[],works:AgentWork[],states:Record<string,FixedWorkState>,catalog:Catalog,internal:Set<string>,objects:BusinessObject[]=[],collections:SourceCollection[]=[],outputs?:CatalogOutput[]){
 const rules=new Map(catalog.rules.map(r=>[ruleIdentity(r),r])),byId=new Map(resources.map(r=>[r.id,r]));
 const candidates=new Map<string,CatalogMember>();const hidden=new Set(internal);const defaults=new Map<string,{title:string;category:Category;workTitle:string}>();
 if(outputs===undefined)for(const work of works){const state=states[work.sessionId];if(!state)continue;const implementation=state.definition?.implementation;
  const visible=new Set([...(implementation?.results??[]).map(r=>r.stepId),...(implementation?.businessStages??[]).flatMap(s=>s.outcomes.filter(o=>o.role!=='INTERNAL').map(o=>o.stepId))]);
  for(const a of state.artifacts??[])hidden.add(a.resourceId);
  for(const run of [...state.runs].sort((a,b)=>a.createdAt.localeCompare(b.createdAt)))for(const stage of run.stages){
   if(!stage.output)continue;const resource=byId.get(stage.output.resourceId);if(!resource)continue;
   const anchor={sessionId:work.sessionId,stepId:stage.id};const rule=rules.get(ruleIdentity(anchor));
   if(!visible.has(stage.id)&&!rule){hidden.add(resource.id);continue}
   const contract=implementation?.results?.find(r=>r.stepId===stage.id);
   const title=readableName(contract?.title||resource.name);
   const category:Category='UNFILED';
   defaults.set(ruleIdentity(anchor),{title,category,workTitle:work.title||'工作成果'});
   candidates.set(resource.id,{resource,viewLabel:title,runId:run.id,date:run.createdAt,runStatus:run.status,anchor});
  }
 }
 if(outputs)for(const o of [...outputs].sort((a,b)=>a.date.localeCompare(b.date))){
  const resource=byId.get(o.resourceId);if(!resource)continue;
  const anchor={sessionId:o.sessionId,stepId:o.stepId};const rule=rules.get(ruleIdentity(anchor));
  if(!o.visible&&!rule){hidden.add(resource.id);continue}
  const title=readableName(o.title);defaults.set(ruleIdentity(anchor),{title,category:'UNFILED',workTitle:works.find(w=>w.sessionId===o.sessionId)?.title||'工作成果'});
  candidates.set(resource.id,{resource,viewLabel:title,runId:o.runId,date:o.date,runStatus:o.runStatus,anchor});
 }
 const groups=new Map<string,CatalogEntry>(),technical:WorkspaceResource[]=[],connections:WorkspaceResource[]=[];
 const groupRules=new Map(catalog.rules.map(r=>[r.groupKey,r]));
 for(const object of objects){const key=`object:${object.key}`,rule=groupRules.get(key);groups.set(key,{key,title:rule?.title??object.title,category:rule?.category??'UNFILED',members:[],object});}
 const fileHistories = new Set(objects.filter(o => o.id).map(fileHistoryKey))
 for (const collection of collections) {
  const key = `collection:${collection.key}`, rule = groupRules.get(key)
  if (!rule && fileHistories.has(collection.key)) continue
  groups.set(key, {key, title: rule?.title ?? collection.title, category: rule?.category ?? 'UNFILED', members: [], collection})
 }
 for(const resource of resources){
  if(['DATABASE_CONNECTION','API_CONNECTION'].includes(resource.resourceType)){connections.push(resource);continue}
  const member=candidates.get(resource.id)??{resource,viewLabel:readableName(resource.name),runId:'',date:resource.updatedAt,anchor:{resourceId:resource.id}};
  const rule=rules.get(`resource:${resource.id}`)??rules.get(ruleIdentity(member.anchor));
  if(rule?.hidden||!rule&&hidden.has(resource.id)){technical.push(resource);continue}
  const fallback=defaults.get(ruleIdentity(member.anchor));
  const key=rule?.groupKey??ruleIdentity(member.anchor);
  const category=rule?.category??fallback?.category??'UNFILED';
  let entry=groups.get(key);
  if(!entry){entry={key,title:rule?.title??fallback?.title??readableName(resource.name),category,members:[],workTitle:fallback?.workTitle};groups.set(key,entry)}
  entry.members.push({...member,viewLabel:rule?.viewLabel??member.viewLabel,anchor:rule?.resourceId?{resourceId:resource.id}:member.anchor});
 }
 for(const entry of groups.values())entry.members.sort((a,b)=>b.date.localeCompare(a.date)||a.viewLabel.localeCompare(b.viewLabel));
 return {entries:[...groups.values()],technical,connections};
}
export function catalogSubtitle(entry:CatalogEntry){
 const labels=new Set(entry.members.map(m=>m.viewLabel)),runs=new Set(entry.members.map(m=>m.runId||m.resource.id));
 if(entry.object)return `${entry.object.rows.length} 条记录 · ${entry.object.schema.views.length} 种视图`;
 if(entry.collection)return `${entry.collection.count} 份记录 · 保留历次修订`;
 const pieces=[];if(entry.members.every(m=>!m.runId)){if(entry.members.length>1)pieces.push(`${entry.members.length} 份资料`)}else{if(labels.size>1)pieces.push(`${labels.size} 种视图`);if(runs.size>1)pieces.push(`${runs.size} 次记录`)}
 const date=entry.members[0]?.date;if(date)pieces.push(new Date(date).toLocaleDateString('zh-CN',{month:'numeric',day:'numeric'})+' 更新');
 return pieces.join(' · ');
}
