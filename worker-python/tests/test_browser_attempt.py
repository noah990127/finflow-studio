from app.browser_agent.attempt import AttemptContract, compare_files, recovery_action, submission_state
from app.browser_agent.attachments import AttachmentInfo

def manifest():
    return [AttachmentInfo(alias=a,name=n,size=s,sha256='a'*64) for a,n,s in [
        ('flow','采购业务流程图.md',11678),('gaps','采购业务缺口报告.md',22654),('report','采购业务梳理报告.md',25432)]]

def test_actual_procurement_historical_collision():
    previous=[{'name':x.name,'size':s} for x,s in zip(manifest(),['11K','35K','19K'])]
    assert compare_files(manifest(),previous)=='DIFFERENT'
    current=[{'name':x.name,'size':str(x.size)} for x in manifest()]
    assert compare_files(manifest(),current)=='INDETERMINATE'
    for x in current: x['sha256']='a'*64
    assert compare_files(manifest(),current)=='EXACT_CONTENT'
    current[1]['sha256']='b'*64
    assert compare_files(manifest(),current)=='DIFFERENT'

def test_same_goal_has_distinct_attempts_and_current_exact_sizes():
    first=AttemptContract('deliver',manifest(),started_at='2026-12-04T08:05:00Z')
    next_run=AttemptContract('deliver',manifest(),started_at='2026-12-04T08:10:00Z')
    assert first.identity!=next_run.identity
    assert '22654' in first.context() and '25432' in first.context()
    assert '35K' not in first.context()

def test_recovery_decision_uses_final_dispatch_not_attachments():
    cp={'submissionState':'NOT_DISPATCHED','files':[{'state':'SELECTED'}]}
    assert submission_state(cp)=='NOT_STARTED'
    assert recovery_action(cp)=='CONTINUE_PREPARATION'
    cp['files'][0]['state']='SELECTION_UNCERTAIN'
    assert recovery_action(cp)=='RECHECK_DRAFT'
    for state in ['DISPATCHING','DISPATCHED','UNCERTAIN']:
        cp['submissionState']=state
        assert recovery_action(cp)=='VERIFY_ONLY'
    cp['submissionState']='BUSINESS_VERIFIED'
    assert recovery_action(cp)=='FINALIZE_ONLY'
