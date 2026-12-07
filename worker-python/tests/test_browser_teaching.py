from types import SimpleNamespace as NS
from unittest.mock import AsyncMock
import json
import pytest
from app.browser_agent.teaching import NavigationTeaching, safe_route
from app.browser_agent.finalization import evidence
from app.browser_agent.live_draft import LiveDraft
from app.browser_agent.runtime import BrowserGoal
from app.browser_agent.execution_progress import source_submission_state
from test_browser_dataflow import step

HOSTS={'example.org'}
A='https://example.org/'
B='https://example.org/catalog'
C='https://example.org/reports'

@pytest.mark.parametrize('url', [
    'https://example.org/login', 'https://example.org/send', 'https://example.org/catalog?q=secret',
    'https://other.org/catalog', 'https://example.org/12345678', 'https://user:pass@example.org/catalog',
    'https://example.org/catalog#secret',
])
def test_never_store_sensitive_or_unapproved_route(url):
    assert safe_route(url,HOSTS) is None

@pytest.mark.asyncio
async def test_opt_in_recording_preserves_only_verified_navigation():
    browser=NS(get_current_page_url=AsyncMock(return_value=C))
    recorder=NavigationTeaching(browser, HOSTS)
    recorder.start_url=A
    recorder.session=NS(session_id='session',cdp_client=NS(send=NS(Runtime=NS(removeBinding=AsyncMock()))))
    recorder.active=True
    def emit(before,after):
        recorder.accept({'name':recorder.binding,'payload':json.dumps({'kind':'link','before':before,'after':after})},'session')
    emit(A,B);emit(B,C)
    result=await recorder.stop()
    assert result=={'steps':[{'before':A,'after':B},{'before':B,'after':C}],'unsupported':False}
    emit(C,A)
    assert len(recorder.events)==2

@pytest.mark.asyncio
async def test_non_navigation_gesture_or_failed_link_is_not_replayed():
    browser=NS(get_current_page_url=AsyncMock(return_value=A))
    recorder=NavigationTeaching(browser,HOSTS)
    recorder.start_url=A
    recorder.session=NS(session_id='session',cdp_client=NS(send=NS(Runtime=NS(removeBinding=AsyncMock()))))
    recorder.active=True
    recorder.accept({'name':recorder.binding,'payload':'{"kind":"unsupported","value":"never stored"}'},'session')
    assert await recorder.stop()=={'steps':[],'unsupported':True}
    assert 'never stored' not in str(recorder.events)

def make_history():
    first=step('navigate',{'url':A,'new_tab':False})
    first['state']['url']=A
    read=step('workflow_extract',{'name':'report','instruction':'Read current report','output_schema_json':'{"type":"string"}'})
    read['state']['url']=B
    done=step('done',{'success':True})
    done['state']['url']=B
    done['result'][0]['success']=True
    return {'history':[first,read,done], 'humanTeaching':[{'afterStep':1,'steps':[{'before':A,'after':B}],'unsupported':False}]}

def test_teaching_receipt_is_compiled_between_agent_steps(tmp_path):
    history=make_history()
    records,writes=evidence(history)
    assert list(records)==['1:0','1:human0','2:0']
    assert not writes
    goal=BrowserGoal(url=A,goal='Read current report',approval_mode='AUTO',allowed_domains=['example.org'])
    draft=LiveDraft(tmp_path/'draft.json','alice',goal,tmp_path/'history.json')
    draft.observe(history)
    bundle=draft.seal(history)
    actions=[s['model_output']['action'][0] for s in bundle['history']['history']]
    assert {'navigate':{'url':B,'new_tab':False}} in actions
    assert bundle['validation']['replay']=='not_tested'

def test_unknown_human_action_blocks_publication_and_recovery():
    history=make_history()
    history['humanTeaching'][0]['unsupported']=True
    assert source_submission_state(history)=='UNKNOWN'
    with pytest.raises(ValueError,match='人工示教'):
        evidence(history)


def test_safe_spa_navigation_is_teachable_but_sensitive_fragments_are_not():
    assert safe_route('https://example.org/app#/catalog',HOSTS)=='https://example.org/app#/catalog'
    for route in ('#/login','#/send','#/catalog?token=secret','#/12345678','#callback'):
        assert safe_route('https://example.org/app'+route,HOSTS) is None
