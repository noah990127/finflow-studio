"""Executable demo definitions. Sample business data lives only in input files."""
import copy,json
def formats_definition(project_impl, ledger_id=None):
 steps=copy.deepcopy(project_impl['steps'][:3])
 if ledger_id:
  for step in steps:
   for binding in step['inputs']:
    if binding.get('resourceId') and binding['alias']=='ledger':binding['resourceId']=ledger_id
 # Existing ids prepare / ledger / view_data form the actual editable task pipeline.
 bundle={
  'id':'presentations','title':'根据本轮任务生成业务成果','kind':'PROMPT',
  'code':'''只依据tasks中的本轮任务数据和request的展示要求，输出严格JSON，禁止Markdown包裹。
输出对象字段：
chart: {"version":1,"type":"chart","title":"项目任务进度","chart":{"kind":"bar","labels":["每项任务完整名称"],"series":[{"name":"完成百分比","values":[与labels对应的实际progress，无值按0]}]}}
markdown: {"version":1,"type":"markdown","title":"项目周报","content":"Markdown正文，逐项列出全部任务名称、负责人、状态、日期、进度，并据实总结风险"}
mermaid: {"version":1,"type":"mermaid","title":"任务交付结构","content":"flowchart TD\\n n0[\\\"任务名称：状态\\\"] --> n1[\\\"子任务名称：状态\\\"]..."}
html: {"version":1,"type":"html","title":"项目概览","content":"完整HTML片段，内联CSS，无脚本、外链或表单。显示由实际tasks计算的总数/完成/受阻，并用表格逐项展示全部任务名称、负责人、状态、日期和进度。"}
document: {"title":"项目交付说明","subtitle":"依据本轮任务数据生成","includeCitations":false,"sections":[{"heading":"任务名称","paragraphs":["负责人、状态、起止日期、进度的完整说明"],"bullets":[],"refIds":[],"citations":[]}]}
文档每个任务独立section，包括全部任务。Mermaid节点使用安全的n0等ID，标签双引号包裹并转义，保留父子关系，所有任务都出现。没有依赖不虚构连线。
所有数字、状态和业务内容只能来自tasks，不得复用任何上次成果。未明确的事项写待明确。不要虚构完成情况。''',
  'outputName':'本轮呈现数据.json','inputs':[{'alias':'tasks','stepId':'view_data'},{'alias':'request','resourceId':next(i['resourceId'] for i in steps[0]['inputs'] if i['alias']=='request')}]
 }
 template=copy.deepcopy(next(i for i in steps[2]['inputs']))
 def previous(alias,step):
  value=copy.deepcopy(template);value['alias']=alias;value['stepId']=step
  return value
 bundle['inputs']=[previous('tasks','view_data'),copy.deepcopy(next(i for i in steps[0]['inputs'] if i['alias']=='request'))]
 steps.append(bundle);stages=[]
 for kind,title in [('chart','项目进度图表'),('markdown','项目周报'),('mermaid','交付流程'),('html','项目概览页面'),('docx','项目交付说明'),('pptx','项目进展汇报')]:
  office=kind in ('docx','pptx')
  args={'document':{'$input':'bundle','as':'json','path':'/document' if office else '/'+kind}}
  if office:args['format']=kind
  step={'id':kind,'title':title,'kind':'TOOL','code':json.dumps({'tool':'document.render' if office else 'presentation.render','version':1,'arguments':args},ensure_ascii=False),'outputName':title+('.'+kind if office else '.view.json'),'inputs':[previous('bundle','presentations')]}
  steps.append(step)
  ids=['prepare','ledger','view_data','presentations',kind] if kind=='chart' else [kind]
  stages.append({'id':kind,'title':title,'goal':'根据当前输入生成'+title,'acceptance':'内容与本轮任务底稿一致，更新输入后可重新生成。','stepIds':ids,'outcomes':[{'stepId':i,'role':'PRIMARY' if i==kind else 'INTERNAL'} for i in ids]})
 # The final stage exposes the workbook produced this run, preserving native Excel access.
 excel=copy.deepcopy(steps[1]);excel['id']='excel';excel['title']='Excel任务底稿'
 call=json.loads(excel['code']);call['arguments']['changes']=[]
 excel['code']=json.dumps(call,ensure_ascii=False);excel['inputs']=[previous('ledger','ledger')]
 steps.append(excel)
 stages.append({'id':'excel','title':'Excel任务底稿','goal':'查看本轮更新的任务底稿','acceptance':'与本轮各类成果使用相同数据。','stepIds':['excel'],'outcomes':[{'stepId':'excel','role':'PRIMARY'}]})
 return {'title':'业务成果展示 · 七种呈现工序','inputGuide':'直接描述需要新增或调整的任务、负责人、状态和日期。执行后，Excel底稿及图表、周报、流程图、概览、Word和PPT都会按本轮数据生成。','steps':steps,'businessStages':stages,'results':[{'stepId':i,'title':title,'scope':'PER_RUN'} for i,title in [('chart','项目进度图表'),('markdown','项目周报'),('mermaid','交付流程'),('html','项目概览页面'),('docx','项目交付说明'),('pptx','项目进展汇报'),('excel','Excel任务底稿')]]}
