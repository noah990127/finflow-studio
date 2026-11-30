"""Explicitly republish selected demo definitions with the locally configured model.

Never changes global settings or prints credentials. Old runs/definitions remain.
"""
import importlib.util
import json
import sys
from pathlib import Path
from dotenv import dotenv_values

root=Path(__file__).resolve().parents[1]
spec=importlib.util.spec_from_file_location('seed',root/'scripts/seed-native-work-sharing.py')
seed=importlib.util.module_from_spec(spec);spec.loader.exec_module(seed)
env={**dotenv_values(root/'worker-python/.env'),**dotenv_values(root/'.env')}
config={'mode':'CUSTOM','baseUrl':env.get('BROWSER_MODEL_BASE_URL') or 'https://api.deepseek.com',
        'model':env.get('BROWSER_MODEL_NAME') or 'deepseek-v4-flash',
        'apiKey':env.get('BROWSER_MODEL_API_KEY') or env.get('DEEPSEEK_API_KEY')}
if not config['apiKey']: raise SystemExit('Configure a model key locally before running')
data=json.loads(seed.OUTPUT.read_text());session=seed.client()
for name in (sys.argv[1:] or ('minutes','tasks')):
    flow=data['flows'][name];chat=flow['sessionId'];project=data['projectId']
    seed.api(session,'POST',f'/assistant/sessions/{chat}/model/test',json=config)
    seed.api(session,'PUT',f'/assistant/sessions/{chat}/model',json=config)
    state=seed.api(session,'GET',f'/projects/{project}/works/{chat}/implementation')
    definition=seed.api(session,'PUT',f'/projects/{project}/works/{chat}/implementation',json={'implementation':state['definition']['implementation'],'expected_version':state['definition']['version']})
    shared=seed.api(session,'GET',f'/work-shares/{flow["shareId"]}')
    seed.api(session,'PUT',f'/projects/{project}/works/{chat}/share',json={'definitionId':definition['id'],'inputResourceId':shared['inputResourceId'],'grants':shared['grants']})
    flow['definitionId']=definition['id']
    seed.OUTPUT.write_text(json.dumps(data,ensure_ascii=False,indent=2))
    print(name+': published native definition v'+str(definition['version'])+' with '+config['model'],flush=True)
