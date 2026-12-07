"""Session isolation and safe pre-action recovery around native browser-use replay."""
import asyncio
import contextvars
import hashlib
import json
import re
from pathlib import Path
from urllib.parse import urlsplit

profile_directory = contextvars.ContextVar("browser_profile_directory", default=None)
register_focus = contextvars.ContextVar("browser_register_focus", default=None)
register_liveness = contextvars.ContextVar("browser_register_liveness", default=None)


class WindowDisconnected(RuntimeError):
    pass


def profile_path(root, owner, url, connection="default"):
    key = json.dumps([owner, urlsplit(url).hostname, connection])
    # SDK 0.13.14 copies Chrome profiles unless they use this managed-directory prefix.
    path = Path(root) / "profiles" / ("browser-use-user-data-dir-" + hashlib.sha256(key.encode()).hexdigest())
    path.mkdir(parents=True, exist_ok=True, mode=0o700)
    path.chmod(0o700)
    return path


def login_required(state):
    if not state:
        return False
    location = urlsplit(state.url)
    if re.search(r"(?:^|[/#._-])(login|signin|sign-in|passport|sso)(?:$|[/?.#_-])", (location.hostname or "") + location.path + "#" + location.fragment, re.I):
        return True
    elements = getattr(getattr(state, "dom_state", None), "selector_map", {}) or {}
    return any((getattr(e, "attributes", {}) or {}).get("type") == "password" for e in elements.values())


class RecoveryReplayMixin:
    """Split native batches into checkpoints; never retry a dispatched action."""
    replay_failure = None

    async def recovery_progress(self, event):
        pass

    async def recovery_boundary(self):
        """Optional platform handoff at a point with no action in flight."""
        pass

    async def _focus_extraction_page(self, expected):
        from .interaction import BrowserTaskFailure
        from .procedure import entry_url
        tabs = [tab for tab in await self.browser_session.get_tabs()
                if entry_url(tab.url) == entry_url(expected)]
        if len(tabs) != 1:
            raise BrowserTaskFailure('REPLAY_PAGE_MISMATCH',
                '读取数据前无法唯一定位原工作流页面，任务已停止；请检查目标标签页，后续步骤未执行。')
        from browser_use.browser.events import SwitchTabEvent
        event = self.browser_session.event_bus.dispatch(SwitchTabEvent(target_id=tabs[0].target_id))
        await event
        await event.event_result(raise_if_any=True, raise_if_none=False)

    async def _execute_history_step(self, history_item, delay, ai_step_llm=None, wait_for_elements=False):
        results = []
        for index, action in enumerate(history_item.model_output.action):
            item = history_item.model_copy(deep=True)
            item.model_output.action = [action.model_copy(deep=True)]
            element = history_item.state.interacted_element[index]
            item.state.interacted_element = [element]
            condition_skipped = False
            await self.recovery_progress("started")
            payload = action.model_dump(exclude_none=True) if hasattr(action, 'model_dump') else {}
            rematch_attempts = 0
            while True:
                state = await self.browser_session.get_browser_state_summary(include_screenshot=False)
                if login_required(state):
                    await self.recovery_human("登录已失效，任务已暂停，已完成的动作不会重跑。请在原窗口登录并返回业务页面，然后继续。")
                    continue
                # Extraction has no DOM element for native replay to match. Its recorded
                # page is therefore a required precondition, not merely history metadata.
                if 'workflow_extract' in payload:
                    from .interaction import BrowserTaskFailure
                    from .procedure import entry_url
                    expected = getattr(history_item.state, 'url', '')
                    try:
                        if not expected or urlsplit(expected).scheme not in {'http', 'https'}:
                            raise BrowserTaskFailure('REPLAY_PAGE_MISMATCH', '读取步骤缺少可靠的来源页面，任务已停止，后续步骤未执行。')
                        current = await self.browser_session.get_browser_state_summary(include_screenshot=False)
                        if entry_url(current.url) != entry_url(expected):
                            await self._focus_extraction_page(expected)
                        current = await self.browser_session.get_browser_state_summary(include_screenshot=False)
                        if entry_url(current.url) != entry_url(expected):
                            raise BrowserTaskFailure('REPLAY_PAGE_MISMATCH', '读取步骤的页面与原工作流不一致，任务已停止，后续步骤未执行。')
                    except Exception as error:
                        self.replay_failure = error if isinstance(error, BrowserTaskFailure) else BrowserTaskFailure(
                            'REPLAY_PAGE_MISMATCH', '读取步骤无法定位来源页面，任务已停止，后续步骤未执行。')
                        self.recovery_checkpoint('failed')
                        await self.recovery_progress("failed")
                        raise self.replay_failure from None
                # Conditions must run BEFORE matching the old element: a popup
                # closer may legitimately no longer exist on the next run.
                payload = action.model_dump(exclude_none=True) if hasattr(action, 'model_dump') else {}
                click = payload.get('workflow_click')
                if click:
                    from .conditions import skip_reason
                    reason = skip_reason(click, state)
                    if reason:
                        from browser_use.agent.views import ActionResult
                        results.append(ActionResult(extracted_content=reason, metadata={'conditionSkipped':True}))
                        self.recovery_checkpoint('skipped')
                        await self.recovery_progress("skipped")
                        condition_skipped = True
                        break
                if element is not None:
                    selectors = getattr(getattr(state, "dom_state", None), "selector_map", {}) or {}
                    matched = await self._update_action_indices(element, action.model_copy(deep=True), state) if selectors else None
                    if matched is None:
                        rematch_attempts += 1
                        if rematch_attempts <= 3:
                            # Recover a still-loading page or uniquely identifiable
                            # already-open tab. Do not navigate/submit or guess a new target.
                            expected=getattr(history_item.state,'url','')
                            from .procedure import entry_url
                            if expected and entry_url(state.url)!=entry_url(expected):
                                try: await self._focus_extraction_page(expected)
                                except Exception: pass
                            await asyncio.sleep(.5)
                            continue
                        from .interaction import BrowserTaskFailure
                        self.replay_failure=BrowserTaskFailure('REPLAY_ELEMENT_NOT_FOUND','系统已自动重新定位，但仍无法确认目标控件；本步骤未执行，已有成果保留。')
                        self.recovery_checkpoint('failed')
                        await self.recovery_progress('failed')
                        raise self.replay_failure
                break
            if condition_skipped:
                continue
            await self.recovery_boundary()
            self.recovery_checkpoint("dispatching")
            await self.recovery_progress("dispatching")
            # A dispatch error can mean the write succeeded. Never retry it automatically.
            try:
                batch = await super()._execute_history_step(item, delay, ai_step_llm, wait_for_elements)
                from .procedure import require_complete
                require_complete(batch, 1)
            except Exception:
                if 'workflow_extract' in payload or 'workflow_collect' in payload:
                    from .interaction import BrowserTaskFailure
                    self.replay_failure = BrowserTaskFailure('REPLAY_EXTRACTION_FAILED',
                        '网页数据读取或格式校验失败，任务已停止；本步骤没有对外提交，后续步骤未执行。')
                    self.recovery_checkpoint('failed')
                    await self.recovery_progress("failed")
                    raise self.replay_failure from None
                self.recovery_checkpoint("uncertain")
                await self.recovery_progress("uncertain")
                raise RuntimeError("当前动作结果不明确，不能自动重发。请核对网站实际结果后再决定后续操作。") from None
            results.extend(batch)
            self.recovery_checkpoint("completed")
            await self.recovery_progress("completed")
            await self.recovery_boundary()
        return results
