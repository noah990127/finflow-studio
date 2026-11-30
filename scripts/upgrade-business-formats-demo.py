"""Upgrade the existing isolated demo to input-driven definitions; preserve grants/history."""
import importlib.util,json,sys
from pathlib import Path
from dotenv import dotenv_values
ROOT=Path(__file__).resolve().parents[1]
def module(name,file):
 spec=importlib.util.spec_from_file_location(name,ROOT/'scripts'/file);m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m);return m
seed=module('seed','seed-native-work-sharing.py');factory=module('factory','business-demo-definition.py')
s=seed.client();meta=json.loads((ROOT/'.run/business-app-demos.json').read_text())
project=meta['projectId'];flow=meta['flows']['formats'];source=meta['flows']['project']
state=seed.api(s,'GET',f'/projects/{project}/works/{source["sessionId"]}/implementation')
if not flow.get('ledgerId'):
 response=s.get(seed.BASE+f'/files/{meta["ledgerId"]}/download',timeout=30);response.raise_for_status()
 flow['ledgerId']=seed.upload(s,project,'成果演示任务底稿.xlsx',response.content,'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet')
 (ROOT/'.run/business-app-demos.json').write_text(json.dumps(meta,ensure_ascii=False,indent=2))
implementation=factory.formats_definition(state['definition']['implementation'],flow['ledgerId'])
# Keep the explicit model already selected for the demo's task workflow.
source_model=seed.api(s,'GET',f'/assistant/sessions/{source["sessionId"]}/model')
if source_model.get('mode')=='CUSTOM' or '--configured-demo-model' in sys.argv:
 env={**dotenv_values(ROOT/'worker-python/.env'),**dotenv_values(ROOT/'.env')}
 config={'mode':'CUSTOM','baseUrl':source_model.get('baseUrl') or env.get('BROWSER_MODEL_BASE_URL') or 'https://api.deepseek.com','model':source_model.get('model') or env.get('BROWSER_MODEL_NAME') or 'deepseek-v4-flash','apiKey':env.get('BROWSER_MODEL_API_KEY') or env.get('DEEPSEEK_API_KEY')}
 seed.api(s,'PUT',f'/assistant/sessions/{flow["sessionId"]}/model',json=config)
current=seed.api(s,'GET',f'/projects/{project}/works/{flow["sessionId"]}/implementation')
d=seed.api(s,'PUT',f'/projects/{project}/works/{flow["sessionId"]}/implementation',json={'implementation':implementation,'expected_version':current['definition']['version']})
share=seed.api(s,'GET',f'/work-shares/{flow["shareId"]}')
seed.api(s,'PUT',f'/projects/{project}/works/{flow["sessionId"]}/share',json={'definitionId':d['id'],'inputResourceId':share['inputResourceId'],'grants':share['grants']})
flow['definitionId']=d['id'];(ROOT/'.run/business-app-demos.json').write_text(json.dumps(meta,ensure_ascii=False,indent=2))
print('Upgraded seven formats: all outputs bound to current input and workbook; preserved sharing and history')
