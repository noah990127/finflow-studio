from datetime import timezone
from zoneinfo import ZoneInfo
import pytest
from app.browser_agent.receipt_time import visible_receipt_times, resolve_time
from app.browser_agent.verification import Outcome

@pytest.mark.parametrize('text,zone,expected',[
    ('Dec 5, 2026 11:47',timezone.utc,'2026-12-05T11:47:00+00:00'),
    ('Dec 5, 2026 19:47',ZoneInfo('Asia/Shanghai'),'2026-12-05T11:47:00+00:00'),
    ('Dec 5, 2026 11:47 UTC+8',timezone.utc,'2026-12-05T03:47:00+00:00'),
    ('Dec 5, 2026 11:47 (UTC+8)',timezone.utc,'2026-12-05T03:47:00+00:00'),
    ('2026-12-05T19:47:15+08:00',timezone.utc,'2026-12-05T11:47:15+00:00'),
    ('2026年12月5日 19:47',ZoneInfo('Asia/Shanghai'),'2026-12-05T11:47:00+00:00'),
    ('Dec 5, 2026 7:47 PM',ZoneInfo('Asia/Shanghai'),'2026-12-05T11:47:00+00:00'),
])
def test_actual_timestamp_format_and_explicit_zone(text,zone,expected):
    times=visible_receipt_times(text,zone)
    assert len(times)==1 and times[0].utc.isoformat()==expected

def test_ambiguous_local_dst_and_missing_date_do_not_prove_delivery():
    assert not visible_receipt_times('Nov 1, 2026 01:30',ZoneInfo('America/New_York'))
    assert not visible_receipt_times('Delivered at 11:47',timezone.utc)

def test_receipt_binding_requires_real_timestamp_ref_and_original_window():
    page='Previous: Dec 5, 2026 03:47 UTC\\nCurrent: Dec 5, 2026 11:47 UTC'
    times=visible_receipt_times(page,timezone.utc)
    params={'original_attempt_started_at':'2026-12-05T11:45:33Z','original_attempt_ended_at':'2026-12-05T11:53:00Z'}
    result=Outcome(verified=True,evidence='matches',receipt_kind='record',record_time_ref='RT001',record_timestamp_utc='2026-12-05T11:47:00Z')
    assert resolve_time(result,times,params)=='RECEIPT_OUTSIDE_ATTEMPT_WINDOW'
    assert resolve_time(result.model_copy(update={'record_time_ref':'RT002'}),times,params)==''
    assert resolve_time(result.model_copy(update={'record_time_ref':'RT003'}),times,params)=='RECEIPT_TIME_REFERENCE_MISSING_OR_AMBIGUOUS'
