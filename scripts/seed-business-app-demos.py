"""Create isolated, explicitly simulated business-application demos through real APIs.
No SQL fixture injection, email or browser submissions. Reuses existing demo helper.
"""
import json,time,uuid,io
from pathlib import Path
from openpyxl import Workbook
from openpyxl.styles import Font,PatternFill
import importlib.util
ROOT=Path(__file__).resolve().parents[1]
spec=importlib.util.spec_from_file_location('seed',ROOT/'scripts/seed-native-work-sharing.py')
seed=importlib.util.module_from_spec(spec);spec.loader.exec_module(seed)
api,upload,inp=seed.api,seed.upload,seed.inp
OUT=ROOT/'.run/business-app-demos.json'
TASKS=[
 {'id':'P1','title':'客户服务平台上线','owner':'林悦','status':'进行中','start':'2026-11-23','end':'2026-12-04','progress':55},
 {'id':'T1','parentId':'P1','title':'需求与范围确认','owner':'王敏','status':'已完成','start':'2026-11-23','end':'2026-11-24','progress':100},
 {'id':'T2','parentId':'P1','title':'开发与联调','owner':'张工','status':'进行中','start':'2026-11-24','end':'2026-11-30','progress':65},
 {'id':'T21','parentId':'T2','title':'12个业务接口联调','owner':'张工','status':'已完成','start':'2026-11-24','end':'2026-11-26','progress':100},
 {'id':'T22','parentId':'T2','title':'批量导入问题修复','owner':'陈工','status':'受阻','start':'2026-11-25','end':'2026-11-28','progress':40},
 {'id':'T3','parentId':'P1','title':'灰度发布与回滚预案','owner':'张工','status':'待开始','start':'2026-11-30','end':'2026-12-02','progress':0},
 {'id':'T4','parentId':'P1','title':'客服培训与验收','owner':'待明确','status':'待明确','start':'2026-12-02','end':'2026-12-04','progress':0}]

def tool(id,title,name,document):
 return {'id':id,'title':title,'kind':'TOOL','code':json.dumps({'tool':'presentation.render','version':1,'arguments':{'document':document}},ensure_ascii=False),'outputName':name+'.view.json','inputs':[]}
def stage(id,title,steps,primary):
 return {'id':id,'title':title,'goal':title,'acceptance':'查看本轮真实生成的成果；所有数据均为模拟示例。','stepIds':[s['id'] for s in steps],'outcomes':[{'stepId':s['id'],'role':'PRIMARY' if s['id']==primary else 'SUPPORTING'} for s in steps]}
def save(s,project,key,title,steps,stages,request):
 chat=api(s,'POST',f'/projects/{project}/assistant/sessions',json={'title':title})['id']
 implementation={'title':title,'inputGuide':('描述项目目标，或直接说要调整哪项任务。例如：把批量导入问题标为已完成，进度改为100%，其余任务保持不变。成果会同步更新Excel底稿和任务视图。' if key=='project' else '描述需要新增或调整的任务，执行后七种成果会按本轮数据重新生成。'),'steps':steps,'businessStages':stages,'results':[{'stepId':o['stepId'],'title':next(t['title'] for t in steps if t['id']==o['stepId']),'scope':'PER_RUN'} for st in stages for o in st['outcomes'] if o['role']=='PRIMARY']}
 d=api(s,'PUT',f'/projects/{project}/works/{chat}/implementation',json={'implementation':implementation,'expected_version':0})
 share=api(s,'PUT',f'/projects/{project}/works/{chat}/share',json={'definitionId':d['id'],'inputResourceId':request,'grants':[{'username':f'test{i}','permission':'RUN'} for i in range(2,6)]})
 result={'sessionId':chat,'definitionId':d['id'],'shareId':share['id'],'url':'http://127.0.0.1:5174/#/work-share/'+share['id']}
 run=api(s,'POST',f'/projects/{project}/works/{chat}/implementation/runs',json={'definitionId':d['id'],'requestId':str(uuid.uuid4())})
 result['runId']=run['id'];return result

def main():
 s=seed.client()
 if OUT.exists(): print(OUT.read_text());return
 project=api(s,'POST','/projects',json={'name':'业务应用呈现 · 项目管理示范','description':'模拟演示：一句话更新任务，WBS/看板/甘特图及Excel底稿；另含图表、Word、PPT、Markdown、Mermaid、HTML工序。'})['id']
 request=upload(s,project,'本次需求.md','请展示现有项目计划，保留未明确事项。'.encode())
 book=Workbook();ws=book.active;ws.title='任务';columns=['parentId','title','ownerName','status','start','end','progress']
 ws.append(['id','owner']+columns)
 for t in TASKS: ws.append([t['id'],'test1',t.get('parentId',''),t['title'],t['owner'],t['status'],t['start'],t['end'],str(t['progress'])])
 for cell in ws[1]: cell.font=Font(bold=True,color='FFFFFF');cell.fill=PatternFill('solid',fgColor='305C96')
 for col in ws.columns:ws.column_dimensions[col[0].column_letter].width=22
 ws.freeze_panes='C2';stream=io.BytesIO();book.save(stream)
 ledger=upload(s,project,'项目任务底稿.xlsx',stream.getvalue(),'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet')
 prepare={'id':'prepare','title':'理解本轮任务调整','kind':'PROMPT','code':'根据request本轮自然语言和ledger当前Excel任务表，只整理明确要求的修改。返回严格JSON {"changes":[{"id":"原任务id或新增用空字符串","values":{"列名":"字符串值"}}]}。列只允许parentId,title,ownerName,status,start,end,progress。ownerName是业务负责人；owner和id由系统管理，不允许写。日期YYYY-MM-DD，progress为0到100的整数字符串。仅查看、展示或整理现有任务时changes为空数组。新增任务不得虚构负责人日期。保留未修改字段，不更改目标或权限。','outputName':'本轮变更.json','inputs':[inp('request',request),inp('ledger',ledger)]}
 write={'id':'ledger','title':'保存Excel底稿','kind':'TOOL','code':json.dumps({'tool':'table.update','version':1,'arguments':{'input':'ledger','sheet':'任务','keyColumn':'id','ownerColumn':'owner','columns':columns,'scope':'ALL','changes':{'$input':'changes','as':'json','path':'/changes'}}}),'outputName':'项目任务底稿.xlsx','inputs':[inp('ledger',ledger),inp('changes',step='prepare')]}
 view={'id':'view_data','title':'整理任务视图数据','kind':'PROMPT','code':'只依据ledger本轮保存后的Excel任务表输出严格JSON，不加Markdown：{"version":1,"type":"tasks","title":"依据根任务名称生成的项目标题","tasks":[{"id":"原id","parentId":"父任务id，无则省略","title":"任务名","owner":"ownerName列","status":"原状态","start":"YYYY-MM-DD","end":"YYYY-MM-DD","progress":数字}]}。包括全部任务。无明确日期时省略start/end，无明确进度时省略progress。不要把系统owner列当负责人，不虚构或改变记录。','outputName':'任务视图数据.json','inputs':[inp('ledger',step='ledger')]}
 render=tool('wbs','项目管理视图','项目计划',{'$input':'view','as':'json'});render['inputs']=[inp('view',step='view_data')]
 steps=[prepare,write,view,render];st=stage('manage','项目计划与跟踪',steps,'wbs');st['outcomes'][0]['role']='INTERNAL';st['outcomes'][2]['role']='INTERNAL'
 result={'projectId':project,'ledgerId':ledger,'inputId':request,'flows':{}}
 result['flows']['project']=save(s,project,'project','项目管理 · 一句话更新任务',steps,[st],request)
 OUT.write_text(json.dumps(result,ensure_ascii=False,indent=2))
 factory_spec=importlib.util.spec_from_file_location('business_definition',ROOT/'scripts/business-demo-definition.py')
 factory=importlib.util.module_from_spec(factory_spec);factory_spec.loader.exec_module(factory)
 format_ledger=upload(s,project,'成果演示任务底稿.xlsx',stream.getvalue(),'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet')
 implementation=factory.formats_definition({'steps':steps},format_ledger)
 result['flows']['formats']=save(s,project,'formats',implementation['title'],implementation['steps'],implementation['businessStages'],request)
 result['flows']['formats']['ledgerId']=format_ledger
 OUT.write_text(json.dumps(result,ensure_ascii=False,indent=2));print(json.dumps(result,ensure_ascii=False,indent=2))
if __name__=='__main__':main()
