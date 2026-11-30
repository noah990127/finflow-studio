"""Execute two changed inputs and inspect all seven artifacts; no fixture result stubs."""
import importlib.util,json,time,uuid,io,zipfile,xml.etree.ElementTree as ET
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
spec=importlib.util.spec_from_file_location('seed',ROOT/'scripts/seed-native-work-sharing.py');seed=importlib.util.module_from_spec(spec);spec.loader.exec_module(seed)
s=seed.client();meta=json.loads((ROOT/'.run/business-app-demos.json').read_text());share=meta['flows']['formats']['shareId'];result=[]
def download(ref):
 r=s.get(seed.BASE+f'/work-shares/{share}/resources/{ref["resourceId"]}/download',params={'version':ref['version']},timeout=90);r.raise_for_status();return r.content
for label,title,status,progress in [('A','批量导入问题复核','受阻',30),('B','批量导入问题修复','已完成',100)]:
 baseline=seed.api(s,'GET',f'/work-shares/{share}/resources/{meta["flows"]["formats"]["ledgerId"]}/spreadsheet')
 before={r[0]:dict(zip(baseline['columns'],r)) for r in baseline['rows']}
 text=f'将编号T22的任务名称改为“{title}”，状态改为“{status}”，进度设为{progress}%，负责人为陈工，其他任务、日期和层级不变。请据此更新全部成果。'
 turn=seed.api(s,'POST',f'/work-shares/{share}/messages',json={'requestId':str(uuid.uuid4()),'text':text})
 assert turn.get('runId'),turn
 print(label,'started',turn['runId'],flush=True)
 for _ in range(180):
  state=seed.api(s,'GET',f'/work-shares/{share}');run=next(r for r in state['fixed']['runs'] if r['id']==turn['runId'])
  if run['status'] in ('SUCCEEDED','FAILED','CANCELED'):break
  time.sleep(2)
 assert run['status']=='SUCCEEDED',run.get('error')
 artifacts={step['id']:step['output'] for step in run['stages']}
 chart=json.loads(download(artifacts['chart']));index=chart['chart']['labels'].index(title);assert chart['chart']['series'][0]['values'][index]==progress,chart
 for kind in ('markdown','mermaid','html'):
  view=json.loads(download(artifacts[kind]));assert title in view['content'] and status in view['content'],(kind,view)
 for kind in ('docx','pptx'):
  with zipfile.ZipFile(io.BytesIO(download(artifacts[kind]))) as archive:
   texts=' '.join(' '.join(ET.fromstring(archive.read(n)).itertext()) for n in archive.namelist() if (n=='word/document.xml' or n.startswith('ppt/slides/slide') and n.endswith('.xml')))
  assert title in texts and status in texts,(kind,texts[:300])
 excel=seed.api(s,'GET',f'/work-shares/{share}/resources/{artifacts["excel"]["resourceId"]}/spreadsheet?version={artifacts["excel"]["version"]}')
 rows=[dict(zip(excel['columns'],r)) for r in excel['rows']];task=next(r for r in rows if r['id']=='T22')
 assert task['title']==title and task['progress']==str(progress) and task['status']==status,task
 assert len(rows)==len(before) and task['end']=='2026-11-28'
 for row in rows:
  for key,value in before[row['id']].items():
   if row['id']=='T22' and key in ('title','status','progress','ownerName'):continue
   assert row[key]==value,('unrequested change',row['id'],key,value,row[key])
 result.append({'scenario':label,'runId':run['id'],'status':run['status'],'title':title,'progress':progress,'untouchedFieldsPreserved':True,'validatedFormats':['chart','markdown','mermaid','html','docx','pptx','excel'],'artifacts':artifacts})
 (ROOT/'.run/dynamic-demo-verification.json').write_text(json.dumps(result,ensure_ascii=False,indent=2))
 print(label,'all 7 outputs reflect new input',flush=True)
assert result[0]['runId']!=result[1]['runId']
print('PASS two different inputs, seven real artifacts each')
