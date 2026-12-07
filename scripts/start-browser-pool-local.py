"""Start the same noVNC slot architecture for the local development web app.

Containers/volumes are dedicated to this local installation. Archive migration
copies only immutable task/history files, not Mac Chrome profiles or cookies.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
from urllib.request import build_opener,ProxyHandler
from dotenv import dotenv_values

ROOT=Path(__file__).resolve().parents[1]
NETWORK='finflow-local-browser-network'
SLOTS=('finflow-local-browser-a','finflow-local-browser-b')
POOL='finflow-local-browser-pool'
VOLUMES=('finflow-local-browser-a-data','finflow-local-browser-b-data','finflow-local-browser-pool-data')
SLOT_IMAGE='finflow-local/browser-agent:component-delivery-v1'
POOL_IMAGE='finflow-local/browser-pool:component-delivery-v1'


def run(*args,env=None,capture=False,check=True):
    return subprocess.run(['docker',*args],env=env,check=check,stdout=subprocess.PIPE if capture else subprocess.DEVNULL,stderr=subprocess.PIPE if capture else None,text=True)


def exists(kind,name):return run(kind,'inspect',name,capture=True,check=False).returncode==0


def ensure_image(image,verified,recipe,build=False):
    if exists('image',image) and not build:return
    if not build and exists('image',verified):run('tag',verified,image);return
    subprocess.run(['docker','build','-f',str(ROOT/recipe),'-t',image,str(ROOT)],check=True)


def wait_health():
    opener=build_opener(ProxyHandler({}))
    for _ in range(60):
        try:
            with opener.open('http://127.0.0.1:8004/health',timeout=3) as response:
                health=json.load(response)
                if health.get('onlineSlots')==2 and {'remote-view-v1','project-attachments-v1','attachment-evidence-v2','read-only-verification-v1','component-delivery-v1'}<=set(health.get('capabilities',[])):return health
        except (OSError,ValueError):pass
        time.sleep(1)
    raise RuntimeError('浏览器资源池未达到两个在线执行槽，请检查本地容器日志')


def start_container(name,args,env):
    if exists('container',name):
        # An application upgrade changes the immutable image, not named data volumes.
        current=run('inspect','--format','{{.Image}}',name,capture=True).stdout.strip()
        desired=run('image','inspect','--format','{{.Id}}',args[-1],capture=True).stdout.strip()
        if current!=desired:
            run('stop',name)
            run('rm',name)
    if exists('container',name):
        running=run('inspect','--format','{{.State.Running}}',name,capture=True).stdout.strip()
        if running!='true':run('start',name)
    else:run('run','-d','--name',name,'--restart','unless-stopped',*args,env=env)


def main():
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('action',choices=['start','stop'],default='start',nargs='?');parser.add_argument('--build',action='store_true');args=parser.parse_args()
    if args.action=='stop':
        for name in (POOL,*SLOTS):
            if exists('container',name):run('stop',name,check=False)
        print('本地浏览器资源池已停止，数据卷保留。');return
    cfg={**dotenv_values(ROOT/'worker-python/.env'),**{k:v for k,v in dotenv_values(ROOT/'.env').items() if v}}
    env=os.environ.copy()
    for key in ('BROWSER_AGENT_TOKEN','BROWSER_MODEL_API_KEY','DEEPSEEK_API_KEY','BROWSER_MODEL_BASE_URL','BROWSER_MODEL_NAME'):
        value=cfg.get(key) or env.get(key)
        if value:env[key]=value
    if len(env.get('BROWSER_AGENT_TOKEN',''))<32 or not (env.get('BROWSER_MODEL_API_KEY') or env.get('DEEPSEEK_API_KEY')):raise ValueError('本地浏览器服务缺少令牌或模型配置')
    proxy=cfg.get('FINFLOW_OUTBOUND_PROXY') or run('info','--format','{{.HTTPProxy}}',capture=True).stdout.strip()
    proxy_args=[]
    if proxy and proxy!='<no value>':
        proxy=proxy.replace('host.lima.internal','host.docker.internal')
        for key in ('HTTP_PROXY','HTTPS_PROXY','http_proxy','https_proxy'):env[key]=proxy;proxy_args+=['-e',key]
        env['NO_PROXY']=env['no_proxy']='localhost,127.0.0.1,::1';proxy_args+=['-e','NO_PROXY','-e','no_proxy','--add-host','host.docker.internal:host-gateway']
    slot_image=os.getenv('FINFLOW_LOCAL_BROWSER_SLOT_IMAGE',SLOT_IMAGE);pool_image=os.getenv('FINFLOW_LOCAL_BROWSER_POOL_IMAGE',POOL_IMAGE)
    ensure_image(slot_image,'finflow-browser-slot-verify:component-delivery-v1','deploy/internal/Dockerfile.browser-agent',args.build)
    ensure_image(pool_image,'finflow-browser-pool-verify:component-delivery-v1','deploy/internal/Dockerfile.browser-pool',args.build)
    if not exists('network',NETWORK):run('network','create',NETWORK)
    new_a=not exists('volume',VOLUMES[0]);new_pool=not exists('volume',VOLUMES[2])
    for volume in VOLUMES:
        if not exists('volume',volume):run('volume','create',volume)
    legacy=ROOT/'.local-runtime/browser-agent'
    # Import only into newly initialized volumes. A restart never overwrites data.
    if new_a and legacy.is_dir():
        run('run','--rm','--network','none','--user','0','--entrypoint','/bin/sh','-v',VOLUMES[0]+':/data','-v',str(legacy)+':/legacy:ro',slot_image,'-c','find /legacy -maxdepth 1 -type f -name "*.json" -exec cp -p {} /data/ \\; ; if [ -d /legacy/tasks ]; then cp -a /legacy/tasks /data/; fi; chown -R 10001:10001 /data')
    if new_pool and legacy.is_dir():
        # Workspace-local temporary file is shared by Colima; only owner routes.
        with tempfile.TemporaryDirectory(prefix='browser-pool-seed-',dir=ROOT/'.local-runtime') as temp:
            seed=Path(temp)/'routes.sqlite3';subprocess.run([sys.executable,str(ROOT/'scripts/prepare-browser-pool-migration.py'),str(legacy),str(seed),'--slot','slot-a','--apply'],check=True)
            run('run','--rm','--network','none','--user','0','--entrypoint','/bin/sh','-v',VOLUMES[2]+':/data','-v',str(temp)+':/seed:ro',pool_image,'-c','cp /seed/routes.sqlite3 /data/routes.sqlite3 && chown 10001:10001 /data/routes.sqlite3 && chmod 600 /data/routes.sqlite3')
    model_env=[x for key in ('BROWSER_AGENT_TOKEN','BROWSER_MODEL_API_KEY','DEEPSEEK_API_KEY','BROWSER_MODEL_BASE_URL','BROWSER_MODEL_NAME') if env.get(key) for x in ('-e',key)]
    for name,volume in zip(SLOTS,VOLUMES):
        start_container(name,['--network',NETWORK,'--memory','2g','--cpus','2','--shm-size','512m','--cap-drop','ALL','--security-opt','no-new-privileges:true','-v',volume+':/data',*model_env,*proxy_args,slot_image],env)
    origins=cfg.get('BROWSER_VIEW_ALLOWED_ORIGINS') or 'http://127.0.0.1:5174,http://localhost:5174,http://127.0.0.1:5173,http://localhost:5173'
    start_container(POOL,['--network',NETWORK,'-p','127.0.0.1:8004:8004','-v',VOLUMES[2]+':/data','-e','BROWSER_AGENT_TOKEN','-e','BROWSER_POOL_SLOTS=slot-a=http://'+SLOTS[0]+':8003,slot-b=http://'+SLOTS[1]+':8003','-e','BROWSER_VIEW_ALLOWED_ORIGINS='+origins,pool_image],env)
    print('本地 noVNC 资源池已启动：',wait_health())

if __name__=='__main__':main()
