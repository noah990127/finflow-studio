import copy
from types import SimpleNamespace as NS
import pytest
from app.browser_agent.recovery import profile_path, login_required, RecoveryReplayMixin


class Model(NS):
    def model_copy(self, deep=False):
        return copy.deepcopy(self)


def state(url="https://example.com/work", password=False):
    return NS(url=url, dom_state=NS(selector_map={1: NS(attributes={"type": "password" if password else "text"})}))


def test_profile_is_private_and_isolated(tmp_path):
    a = profile_path(tmp_path, "alice", "https://example.com/work?sid=secret")
    assert a == profile_path(tmp_path, "alice", "https://example.com/other")
    assert a != profile_path(tmp_path, "bob", "https://example.com/work")
    assert a != profile_path(tmp_path, "alice", "https://other.com/work")
    assert a != profile_path(tmp_path, "alice", "https://example.com/work", "second-account")
    assert a.stat().st_mode & 0o777 == 0o700
    assert "secret" not in str(a)


def test_login_detection_is_conservative():
    assert login_required(state("https://sso.example.com/login"))
    assert login_required(state(password=True))
    assert not login_required(state("about:blank"))
    assert not login_required(state())


class NativeExecutor:
    async def _execute_history_step(self, item, *args):
        self.calls.append(item.model_output.action[0].number)
        if self.fail:
            raise RuntimeError("connection lost after submission")
        self.ready = False
        return [NS(error=None)]


class Replay(RecoveryReplayMixin, NativeExecutor):
    def __init__(self):
        self.calls, self.prompts, self.checkpoints = [], [], []
        self.ready, self.fail = False, False
        self.browser_session = NS(get_browser_state_summary=self.snapshot)

    async def snapshot(self, **kwargs):
        return state() if self.ready else state("https://example.com/login")

    async def _update_action_indices(self, element, action, current):
        return action if self.ready else None

    async def recovery_human(self, message):
        self.prompts.append(message)
        # First click on Continue while still logged out must not execute anything.
        self.ready = len(self.prompts) > 1

    def recovery_checkpoint(self, status):
        self.checkpoints.append(status)


def item():
    return Model(model_output=Model(action=[Model(number=1), Model(number=2)]),
                 state=Model(interacted_element=[Model(), Model()]))


@pytest.mark.asyncio
async def test_relogin_keeps_same_run_and_does_not_repeat_completed_actions():
    replay = Replay()
    results = await replay._execute_history_step(item(), 0)
    assert len(results) == 2
    assert replay.calls == [1, 2]
    assert len(replay.prompts) == 3
    assert replay.checkpoints == ["dispatching", "completed", "dispatching", "completed"]


@pytest.mark.asyncio
async def test_uncertain_submission_is_never_retried():
    replay = Replay()
    replay.ready = replay.fail = True
    with pytest.raises(RuntimeError, match="不能自动重发"):
        await replay._execute_history_step(item(), 0)
    assert replay.calls == [1]
    assert replay.checkpoints == ["dispatching", "uncertain"]


@pytest.mark.asyncio
@pytest.mark.parametrize('visible,expected_calls', [(False, []), (True, [1])])
async def test_conditional_popup_replay_checks_page_before_old_element(visible, expected_calls):
    class Action(Model):
        def model_dump(self, **kwargs):
            return {'workflow_click': {'index': 1, 'effect': 'read', 'operation': 'close_popup', 'when_visible': '关闭公告'}}
    replay = Replay()
    replay.ready = True
    async def snapshot(**kwargs):
        nodes = {1: NS(attributes={'aria-label': '关闭公告'})} if visible else {}
        return NS(url='https://example.com/work', dom_state=NS(selector_map=nodes))
    replay.browser_session.get_browser_state_summary = snapshot
    history = Model(model_output=Model(action=[Action(number=1)]), state=Model(interacted_element=[Model()]))
    result = await replay._execute_history_step(history, 0)
    assert replay.calls == expected_calls
    assert not replay.prompts
    assert len(result) == 1
    assert replay.checkpoints == (['dispatching', 'completed'] if visible else ['skipped'])


def test_conditions_never_skip_writes_or_match_substrings():
    from app.browser_agent.conditions import skip_reason
    page = NS(dom_state=NS(selector_map={1: NS(attributes={'aria-label': '未打开写邮件'})}))
    assert skip_reason({'effect':'read', 'unless_visible':'写邮件'}, page) is None
    with pytest.raises(ValueError, match='不能跳过'):
        skip_reason({'effect':'write', 'unless_visible':'写邮件'}, page)
    with pytest.raises(ValueError, match='不可读取'):
        skip_reason({'effect':'read', 'when_visible':'关闭'}, NS())


class ExtractAction(Model):
    def model_dump(self, **kwargs):
        return {'workflow_extract': {'name': 'quote'}}


def extraction_item():
    return Model(model_output=Model(action=[ExtractAction(number=1)]),
                 state=Model(url='https://example.com/gold', interacted_element=[None]))


@pytest.mark.asyncio
async def test_extraction_restores_recorded_page_before_dispatch():
    replay = Replay()
    replay.ready = True
    current = ['https://example.com/fx']
    async def snapshot(**kwargs):
        return state(current[0])
    async def focus(expected):
        assert replay.calls == []
        current[0] = expected
    replay.browser_session.get_browser_state_summary = snapshot
    replay._focus_extraction_page = focus
    await replay._execute_history_step(extraction_item(), 0)
    assert current[0] == 'https://example.com/gold'
    assert replay.calls == [1]


@pytest.mark.asyncio
@pytest.mark.parametrize('tabs', [[], [NS(url='https://example.com/gold'), NS(url='https://example.com/gold')]])
async def test_missing_or_ambiguous_page_stops_before_reading(tabs):
    from unittest.mock import AsyncMock
    from app.browser_agent.interaction import BrowserTaskFailure
    replay = Replay()
    replay.ready = True
    replay.browser_session.get_tabs = AsyncMock(return_value=tabs)
    with pytest.raises(BrowserTaskFailure, match='唯一定位'):
        await replay._execute_history_step(extraction_item(), 0)
    assert replay.calls == []
    assert replay.replay_failure.code == 'REPLAY_PAGE_MISMATCH'


@pytest.mark.asyncio
async def test_read_failure_is_not_reported_as_uncertain_submission():
    from app.browser_agent.interaction import BrowserTaskFailure
    replay = Replay()
    replay.ready = replay.fail = True
    async def snapshot(**kwargs):
        return state('https://example.com/gold')
    replay.browser_session.get_browser_state_summary = snapshot
    with pytest.raises(BrowserTaskFailure, match='读取或格式校验失败'):
        await replay._execute_history_step(extraction_item(), 0)
    assert replay.calls == [1]
    assert replay.checkpoints == ['dispatching', 'failed']
    assert replay.replay_failure.code == 'REPLAY_EXTRACTION_FAILED'


@pytest.mark.asyncio
async def test_loading_element_is_rematched_without_user_technical_intervention(monkeypatch):
    from unittest.mock import AsyncMock
    monkeypatch.setattr('app.browser_agent.recovery.asyncio.sleep',AsyncMock())
    replay=Replay();replay.ready=True
    replay._update_action_indices=AsyncMock(side_effect=[None,None,Model(number=1)])
    history=Model(model_output=Model(action=[Model(number=1)]),state=Model(url='https://example.com/work',interacted_element=[Model()]))
    await replay._execute_history_step(history,0)
    assert replay.calls==[1] and replay.prompts==[]


@pytest.mark.asyncio
async def test_replay_pause_before_dispatch_never_executes_stale_action():
    from app.browser_agent.interaction import BrowserTaskFailure
    replay=Replay();replay.ready=True
    async def boundary():
        raise BrowserTaskFailure('HUMAN_REVIEW_REQUIRED','人工核对')
    replay.recovery_boundary=boundary
    with pytest.raises(BrowserTaskFailure,match='人工核对'):
        await replay._execute_history_step(item(),0)
    assert replay.calls==[] and replay.checkpoints==[]


@pytest.mark.asyncio
async def test_replay_pause_after_completed_action_does_not_repeat_or_continue():
    from app.browser_agent.interaction import BrowserTaskFailure
    replay=Replay();replay.ready=True
    points=[]
    async def boundary():
        points.append(True)
        if len(points)==2:raise BrowserTaskFailure('HUMAN_REVIEW_REQUIRED','人工核对')
    replay.recovery_boundary=boundary
    with pytest.raises(BrowserTaskFailure,match='人工核对'):
        await replay._execute_history_step(item(),0)
    assert replay.calls==[1] and replay.checkpoints==['dispatching','completed']


@pytest.mark.asyncio
async def test_replay_never_matches_control_on_a_different_spa_route(monkeypatch):
    from unittest.mock import AsyncMock
    from app.browser_agent.interaction import BrowserTaskFailure
    class Action(Model):
        def model_dump(self, **kwargs):return {'workflow_click':{'effect':'write','index':1,'operation':'submit'}}
    replay=Replay();replay.ready=True
    replay.browser_session.get_browser_state_summary=AsyncMock(return_value=state('https://example.com/app#/history'))
    replay.browser_session.get_tabs=AsyncMock(return_value=[])
    monkeypatch.setattr('app.browser_agent.recovery.asyncio.sleep',AsyncMock())
    h=Model(model_output=Model(action=[Action(number=1)]),state=Model(url='https://example.com/app#/form',interacted_element=[Model()]))
    with pytest.raises(BrowserTaskFailure,match='前置条件'):await replay._execute_history_step(h,0)
    assert replay.calls==[] and replay.checkpoints==['failed']


@pytest.mark.asyncio
async def test_assistance_rechecks_current_target_and_resumes_only_pending_step(monkeypatch):
    from unittest.mock import AsyncMock
    monkeypatch.setattr('app.browser_agent.recovery.asyncio.sleep',AsyncMock())
    replay=Replay();replay.ready=True
    calls=[];matches=[]
    async def match(*_):
        matches.append(True)
        return Model(number=1) if calls else None
    async def assist(failure):
        calls.append(failure.code)
        return True
    replay._update_action_indices=match;replay.recovery_assist=assist
    h=Model(model_output=Model(action=[Model(number=1)]),state=Model(url='https://example.com/work',interacted_element=[Model()]))
    await replay._execute_history_step(h,0)
    assert calls==['REPLAY_ELEMENT_NOT_FOUND'] and len(matches)==5
    assert replay.calls==[1] and replay.checkpoints==['dispatching','completed']


@pytest.mark.asyncio
async def test_assistance_does_not_retry_an_unresolved_target(monkeypatch):
    from unittest.mock import AsyncMock
    from app.browser_agent.interaction import BrowserTaskFailure
    monkeypatch.setattr('app.browser_agent.recovery.asyncio.sleep',AsyncMock())
    replay=Replay();replay.ready=True;replay._update_action_indices=AsyncMock(return_value=None)
    replay.recovery_assist=AsyncMock(return_value=True)
    h=Model(model_output=Model(action=[Model(number=1)]),state=Model(url='https://example.com/work',interacted_element=[Model()]))
    with pytest.raises(BrowserTaskFailure):await replay._execute_history_step(h,0)
    replay.recovery_assist.assert_awaited_once();assert replay.calls==[]
