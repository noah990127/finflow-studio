import asyncio
from .._desktop_boundary import enforce as _server_boundary
_server_boundary()
import tempfile
import shutil
import subprocess
import logging
import httpx
from pathlib import Path
from typing import Optional

from fastapi import FastAPI, File, Form, HTTPException, UploadFile, Request
from ..runtime.interruptions import ClientDisconnected, until_disconnected
from ..agent.model_config import AgentModelConfig, test_model
from fastapi.responses import FileResponse, Response, StreamingResponse
from starlette.background import BackgroundTask
from starlette.concurrency import run_in_threadpool

from .. import workspace_text
from ..config import settings
from ..deepseek import deepseek
from ..integrations.search_provider import provider_info
from ..llm import llm
from ..models import (
    DatasetProfileRequest,
    DatasetProfileResponse,
    DeepSeekStatus,
    DocumentPreview,
    LlmStatus,
    ParsedDocument,
    DeliverableRequest,
    GenerateContentRequest,
    GenerateContentResponse,
    SpreadsheetProfile,
    SpreadsheetTransformRequest,
    SearchHit,
    SearchRequest,
    ResearchRequest,
    ResearchResponse,
    ResearchFetchRequest,
    SummarizeRequest,
    SummarizeResponse,
    TransformGenerateRequest,
    TransformGenerateResponse,
)
from ..services import generate_content, generate_content_stream, profile_dataset, search, summarize
from ..document_parser import MEDIA_SUFFIXES, parse_document
from ..document_preview import preview_document
from ..office_preview import render_office_html
from ..artifacts import generate_artifact
from ..ppt_skills import catalog as ppt_skill_catalog
from ..spreadsheet_files import profile_spreadsheet, transform_spreadsheet
from ..data_transform import generate_transform, profile_tabular, run_transform, sample_transform
from ..agent import (
    AgentPlanRequest,
    AgentPlanResponse,
    ContinuousAgentRequest,
    OpenTaskRequest,
    load_skills,
    plan_with_agent,
    run_continuous_agent_stream,
    run_open_task_stream,
)
from ..research import fetch_web
from .uploads import temporary_upload
import json


logger = logging.getLogger(__name__)

from ..tacit.api import router as tacit_router
from ..tacit.ontology_transport import router as ontology_router
from ..tacit.intent_api import router as tacit_intent_router
from ..fixed_work import FixedModelRequest, model_snapshot, execute_model


app = FastAPI(
    title="Nexus studio Worker",
    version="0.1.0",
    description="Document, knowledge Ref and file analysis worker",
)


app.include_router(tacit_router)
app.include_router(tacit_intent_router)
app.include_router(ontology_router)


@app.post("/v1/fixed-work/model-snapshot")
async def fixed_model_snapshot(body: FixedModelRequest):
    try:
        return model_snapshot(body.configuration)
    except ValueError as exc:
        raise HTTPException(400, str(exc)) from exc


@app.post("/v1/fixed-work/model-execute")
async def fixed_model_execute(body: FixedModelRequest, request: Request):
    try:
        return await until_disconnected(execute_model(body), request.is_disconnected)
    except ValueError as exc:
        raise HTTPException(400, str(exc)) from exc

    except RuntimeError as exc:
        from ..fixed_text_api import fixed_failure
        _, message=fixed_failure(exc)
        raise HTTPException(503, message) from exc


@app.post("/v1/fixed-work/model-execute-stream")
async def fixed_model_execute_stream(body: FixedModelRequest):
    """NDJSON: safe progress metadata and exactly one final result or error.
    Transport heartbeat keeps the connection alive but cannot reset model idle time.
    """
    async def stream():
        import asyncio
        import logging
        from ..fixed_text_api import fixed_failure
        queue = asyncio.Queue()
        last_phase = None
        last_time = -10.0

        def progress(event):
            nonlocal last_phase, last_time
            phase = (event.get("phase"), event.get("attempt"))
            now = asyncio.get_running_loop().time()
            if phase != last_phase or now - last_time >= 5:
                last_phase, last_time = phase, now
                queue.put_nowait(event)

        async def execute():
            try:
                result = await execute_model(body, progress)
                queue.put_nowait({"type": "complete", **result})
            except Exception as exc:
                category,message=fixed_failure(exc)
                logging.getLogger(__name__).warning("Fixed API request failed category=%s exception=%s",category,type(exc).__name__)
                queue.put_nowait({"type":"error","message":message,"category":category})
        task = asyncio.create_task(execute())
        try:
            while True:
                try:
                    event = await asyncio.wait_for(queue.get(), 10)
                except asyncio.TimeoutError:
                    event = {"type": "heartbeat"}
                yield json.dumps(event, ensure_ascii=False) + "\n"
                if event["type"] in {"complete", "error"}:
                    break
        finally:
            if not task.done():
                task.cancel()
            await asyncio.gather(task, return_exceptions=True)
    return StreamingResponse(stream(), media_type="application/x-ndjson")


@app.post("/v1/files/render-office-pdf")
async def render_office_preview(file: UploadFile = File(...), original_name: str = Form(...)) -> FileResponse:
    directory = Path(tempfile.mkdtemp(prefix="finflow-office-preview-"))
    try:
        source = directory / "upload"
        with source.open("wb") as output:
            while chunk := await file.read(1024 * 1024):
                output.write(chunk)
        preview = render_office_html(source, original_name, directory)
        return FileResponse(preview, media_type="text/html; charset=utf-8", filename="preview.html",
                            background=BackgroundTask(shutil.rmtree, directory, ignore_errors=True))
    except ValueError as exception:
        shutil.rmtree(directory, ignore_errors=True)
        raise HTTPException(status_code=422, detail=str(exception)) from exception
    except (RuntimeError, subprocess.SubprocessError) as exception:
        shutil.rmtree(directory, ignore_errors=True)
        raise HTTPException(status_code=503, detail=str(exception)) from exception


@app.get("/health")
async def health() -> dict:
    from ..agent.opencode_runtime import scoped_runtime_ready
    site_selected = workspace_text.selected()
    profile = workspace_text.available() if site_selected else None
    skills = load_skills(settings.agent_skills_dir)
    runtime_mode = settings.agent_runtime
    return {
        "status": "online",
        "service": settings.service_name,
        "llmConfigured": (profile is not None) if site_selected else llm.configured,
        "llmProvider": llm.provider,
        "llmModel": (profile.model if profile else "unavailable") if site_selected else llm.model,
        "workspaceTextSelected": site_selected,
        "workspaceText": profile is not None,
        "agentEnabled": settings.agent_enabled,
        "agentFramework": settings.agent_runtime,
        "agentRuntimeMode": runtime_mode,
        "continuousAgent": settings.agent_enabled,
        "scopedAgent": settings.agent_enabled and (not site_selected or profile is not None) and scoped_runtime_ready(),
        "agentSkillCount": len(skills),
        "agentMcpConfigured": True,
        "agentGateway": "studio-mcp",
        "searchProvider": provider_info(settings.research_search_provider, settings.research_searxng_url),
    }


@app.get("/v1/deepseek/status", response_model=DeepSeekStatus)
async def deepseek_status() -> DeepSeekStatus:
    return DeepSeekStatus(
        configured=deepseek.configured,
        model=settings.deepseek_chat_model,
        message=None if deepseek.configured else "API Key 尚未配置，当前使用本地处理",
    )


@app.get("/v1/llm/status", response_model=LlmStatus)
async def llm_status() -> LlmStatus:
    return LlmStatus(
        configured=llm.configured,
        provider=llm.provider,
        model=llm.model,
        message=None if llm.configured else "工作台模型尚不可用，当前使用本地提取式分析",
    )


@app.get("/v1/agent/status")
async def agent_status() -> dict:
    skills = load_skills(settings.agent_skills_dir)
    runtime_mode = settings.agent_runtime
    return {
        "enabled": settings.agent_enabled,
        "modelConfigured": llm.configured,
        "framework": settings.agent_runtime,
        "runtimeMode": runtime_mode,
        "skills": [{"name": item.name, "description": item.description} for item in skills],
        "mcpConfigured": True,
        "gateway": "studio-mcp",
    }


@app.post("/v1/agent/plan", response_model=AgentPlanResponse)
async def plan_agent_task(request: AgentPlanRequest, http_request: Request) -> AgentPlanResponse:
    try:
        result = await until_disconnected(plan_with_agent(request), http_request.is_disconnected)
    except ClientDisconnected as exception:
        raise HTTPException(status_code=499, detail="Agent request interrupted") from exception
    except Exception as exception:
        if request.model_config_override is not None:
            raise HTTPException(status_code=503, detail="自定义模型请求失败，请检查连接与工具调用支持") from None
        logger.exception("Agent planning failed for session %s", request.session_id)
        raise HTTPException(status_code=503, detail=str(exception)) from exception
    if result is None:
        raise HTTPException(status_code=503, detail="Agent 模型尚未配置")
    return result


@app.post("/v1/agent/model/test")
async def test_agent_model(config: AgentModelConfig):
    return await test_model(config)


@app.post("/v1/agent/tasks/stream")
async def run_agent_task(request: OpenTaskRequest) -> StreamingResponse:
    async def stream():
        try:
            async for event in run_open_task_stream(request):
                yield json.dumps(event, ensure_ascii=False) + "\n"
        except Exception as exception:
            yield json.dumps({"type": "error", "message": str(exception), "progress": 100}, ensure_ascii=False) + "\n"

    return StreamingResponse(stream(), media_type="application/x-ndjson")


def verify_team_reply(content):
    """A raw function request is neither an MCP receipt nor a completed answer. Never execute reply text."""
    text = str(content or "").strip()
    if text.startswith("<tool_call>"):
        raise ValueError("模型未完成工具调用")
    try:
        value = json.loads(text)
    except ValueError:
        return
    if isinstance(value, dict) and ("tool_calls" in value or
            ("name" in value or "tool" in value) and ("arguments" in value or "parameters" in value)):
        raise ValueError("模型未完成工具调用")


@app.post("/v1/agent/runs/stream")
async def run_continuous_agent(request: ContinuousAgentRequest) -> StreamingResponse:
    async def stream():
        try:
            from ..agent.opencode_runtime import run_opencode_stream
            from ..agent.codex_runtime import run_codex_stream
            if not settings.agent_enabled:
                raise ValueError("工作台 Agent 已由管理员关闭")
            if request.workspace == "TEAM":
                from ..agent.opencode_bridge import allowed_team_tool
                if (request.runtime != settings.agent_runtime or request.runtime not in {"codex-cli", "opencode"}
                        or not request.run_id.startswith("team-") or request.session_id != request.run_id
                        or request.page != "team" or request.execution_mode != "APPROVAL" or request.continuation
                        or request.project_id or request.resources or not 1 <= request.max_tool_calls <= 16
                        or request.model_config_override or request.selection or request.resume or request.approval_count
                        or any(not allowed_team_tool(c.id, c.mode, c.risk) for c in request.capabilities)):
                    raise ValueError("Invalid team agent context")
            elif request.run_id.startswith("team-"):
                raise ValueError("Invalid personal agent context")
            elif workspace_text.selected() and request.model_config_override:
                raise ValueError("工作台模型不接受个人配置")
            runtime = {"opencode": run_opencode_stream, "codex-cli": run_codex_stream,
                       "deep-agents": run_continuous_agent_stream}[request.runtime or settings.agent_runtime]
            async for event in runtime(request):
                if request.workspace == "TEAM" and event.get("type") == "completed":
                    verify_team_reply(event.get("content"))
                yield json.dumps(event, ensure_ascii=False) + "\n"
        except Exception as exception:
            logger.exception("Continuous Agent failed for run %s", request.run_id)
            yield json.dumps({"type": "error", "message": str(exception), "progress": 100}, ensure_ascii=False) + "\n"

    return StreamingResponse(stream(), media_type="application/x-ndjson")


@app.post("/v1/knowledge/summarize", response_model=SummarizeResponse)
async def summarize_knowledge(request: SummarizeRequest) -> SummarizeResponse:
    return await summarize(request)


@app.post("/v1/knowledge/generate", response_model=GenerateContentResponse)
async def generate_knowledge_content(request: GenerateContentRequest) -> GenerateContentResponse:
    try:
        return await generate_content(request)
    except RuntimeError as exception:
        raise HTTPException(status_code=503, detail=str(exception)) from exception


@app.post("/v1/knowledge/generate/stream")
async def stream_knowledge_content(request: GenerateContentRequest) -> StreamingResponse:
    async def stream():
        async for event in generate_content_stream(request):
            yield json.dumps(event, ensure_ascii=False) + "\n"

    return StreamingResponse(stream(), media_type="application/x-ndjson")


@app.post("/v1/knowledge/search", response_model=list[SearchHit])
async def search_knowledge(request: SearchRequest) -> list[SearchHit]:
    return search(request)


@app.post("/v1/research/discover", response_model=ResearchResponse)
async def discover_research_sources(request: ResearchRequest) -> ResearchResponse:
    try:
        result = await asyncio.wait_for(
            llm.discover_sources(request.topic, request.max_sources),
            timeout=settings.research_discover_timeout_seconds,
        )
    except asyncio.TimeoutError as exception:
        raise HTTPException(status_code=504, detail="联网搜索等待超时，请稍后重试或关闭联网搜索") from exception
    return ResearchResponse.model_validate(result)


@app.post("/v1/research/fetch")
async def fetch_research_source(request: ResearchFetchRequest) -> dict[str, object]:
    try:
        return await fetch_web(request.url, request.domain_allowlist)
    except (ValueError, OSError, httpx.HTTPError) as exception:
        raise HTTPException(status_code=422, detail=str(exception)) from exception


@app.post("/v1/datasets/profile", response_model=DatasetProfileResponse)
async def dataset_profile(request: DatasetProfileRequest) -> DatasetProfileResponse:
    return profile_dataset(request)


# Loading Whisper and decoding long recordings must not block the Agent event loop.
# Keep one model in flight per Worker, with waiting requests outside the thread pool.
_media_slot = asyncio.Semaphore(1)


@app.post("/v1/meetings/transcribe")
async def transcribe_meeting(
    request: Request, file: UploadFile = File(...), original_name: str = Form(...),
    offset: int = Form(0, ge=0),
) -> StreamingResponse:
    from ..meeting_transcription import transcribe

    formats = {".wav": "wav", ".mp3": "mp3", ".m4a": "mov", ".mov": "mov",
               ".mp4": "mov", ".mkv": "matroska"}
    media_format = formats.get(Path(original_name).suffix.lower())
    if not media_format:
        raise HTTPException(status_code=422, detail="录音类型无效")
    if not file.size or file.size > min(settings.max_upload_bytes, 100 * 1024 * 1024):
        raise HTTPException(status_code=413, detail="录音为空或过大")

    async def stream():
        # Read Starlette's anonymous spool directly. Never leave named copies behind on a hard kill.
        try:
            async with _media_slot:
                iterator = transcribe(file.file, offset, media_format)
                try:
                    while not await request.is_disconnected():
                        block = await run_in_threadpool(next, iterator, None)
                        if block is None:
                            break
                        yield json.dumps(block, ensure_ascii=False) + "\n"
                finally:
                    iterator.close()
        except Exception:
            # No transcript, filename, credentials or model exception on the wire.
            yield '{"error":"TRANSCRIPTION_FAILED"}\n'
        finally:
            await file.close()

    return StreamingResponse(stream(), media_type="application/x-ndjson")


@app.post("/v1/files/parse", response_model=ParsedDocument)
async def parse_file(
    file: UploadFile = File(...),
    original_name: str = Form(...),
) -> ParsedDocument:
    try:
        async with temporary_upload(
            file, original_name, prefix="finflow-", max_bytes=settings.max_upload_bytes
        ) as temp_path:
            media_type = file.content_type or "application/octet-stream"
            if temp_path.suffix.lower() in MEDIA_SUFFIXES:
                async with _media_slot:
                    return await run_in_threadpool(parse_document, temp_path, original_name, media_type)
            return parse_document(temp_path, original_name, media_type)
    except HTTPException:
        raise
    except ValueError as exception:
        raise HTTPException(status_code=422, detail=str(exception)) from exception
    except Exception as exception:
        raise HTTPException(status_code=500, detail="文件解析失败") from exception


@app.post("/v1/files/preview", response_model=DocumentPreview)
async def preview_file(file: UploadFile = File(...), original_name: str = Form(...)) -> DocumentPreview:
    try:
        async with temporary_upload(
            file, original_name, prefix="finflow-preview-", max_bytes=settings.max_upload_bytes
        ) as temp_path:
            return preview_document(temp_path, original_name)
    except HTTPException:
        raise
    except ValueError as exception:
        raise HTTPException(status_code=422, detail=str(exception)) from exception
    except Exception as exception:
        raise HTTPException(status_code=500, detail="文件预览生成失败") from exception


@app.post("/v1/spreadsheets/profile", response_model=SpreadsheetProfile)
async def spreadsheet_profile(file: UploadFile = File(...), original_name: str = Form(...)) -> SpreadsheetProfile:
    try:
        async with temporary_upload(
            file, original_name, prefix="finflow-sheet-", max_bytes=settings.max_upload_bytes
        ) as temp_path:
            return profile_spreadsheet(temp_path, original_name)
    except HTTPException:
        raise
    except ValueError as exception:
        raise HTTPException(status_code=422, detail=str(exception)) from exception


@app.post("/v1/spreadsheets/transform")
async def spreadsheet_transform(file: UploadFile = File(...), original_name: str = Form(...),
    operations: str = Form(...)) -> Response:
    try:
        async with temporary_upload(
            file, original_name, prefix="finflow-transform-", max_bytes=settings.max_upload_bytes
        ) as temp_path:
            request = SpreadsheetTransformRequest.model_validate(json.loads(operations))
            content = transform_spreadsheet(temp_path, original_name, request)
            suffix = Path(original_name).suffix.lower()
            media_type = "application/vnd.ms-excel.sheet.macroEnabled.12" if suffix == ".xlsm" else (
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" if suffix == ".xlsx"
                else "text/tab-separated-values" if suffix == ".tsv" else "text/csv")
            return Response(content, media_type=media_type)
    except HTTPException:
        raise
    except (ValueError, json.JSONDecodeError) as exception:
        raise HTTPException(status_code=422, detail=str(exception)) from exception


async def _save_transform_files(files: list[UploadFile], metadata: list[dict]) -> tuple[Path, list[dict]]:
    directory = Path(tempfile.mkdtemp(prefix="finflow-transform-inputs-"))
    if len(files) != len(metadata):
        shutil.rmtree(directory, ignore_errors=True)
        raise HTTPException(status_code=422, detail="输入文件与配置数量不一致")
    resolved: list[dict] = []
    try:
        for index, (upload, item) in enumerate(zip(files, metadata)):
            name = str(item.get("name") or upload.filename or f"input-{index}.csv")
            target = directory / f"{index}{Path(name).suffix.lower()}"
            total = 0
            with target.open("wb") as stream:
                while chunk := await upload.read(1024 * 1024):
                    total += len(chunk)
                    if total > settings.max_transform_input_bytes:
                        raise HTTPException(status_code=413, detail=f"输入文件超过允许大小：{name}")
                    stream.write(chunk)
            resolved.append({**item, "name": name, "path": str(target)})
        return directory, resolved
    except Exception:
        shutil.rmtree(directory, ignore_errors=True)
        raise
    finally:
        for upload in files:
            await upload.close()


@app.post("/v1/data-transforms/profile")
async def data_transform_profile(file: UploadFile = File(...), original_name: str = Form(...),
                                 sheet_name: str = Form(default="")) -> dict:
    directory, inputs = await _save_transform_files(
        [file], [{"name": original_name, "alias": "input_data", "sheet_name": sheet_name or None}]
    )
    try:
        return profile_tabular(Path(inputs[0]["path"]), original_name, sheet_name or None)
    except ValueError as exception:
        raise HTTPException(status_code=422, detail=str(exception)) from exception
    finally:
        shutil.rmtree(directory, ignore_errors=True)


@app.post("/v1/data-transforms/generate", response_model=TransformGenerateResponse)
async def data_transform_generate(request: TransformGenerateRequest) -> TransformGenerateResponse:
    try:
        return await generate_transform(request)
    except ValueError as exception:
        raise HTTPException(status_code=422, detail=str(exception)) from exception
    except RuntimeError as exception:
        raise HTTPException(status_code=503, detail=str(exception)) from exception


@app.post("/v1/data-transforms/sample")
async def data_transform_sample(files: list[UploadFile] = File(...), metadata: str = Form(...),
                                script: str = Form(default=""), plan: str = Form(default="")) -> dict:
    try:
        items = json.loads(metadata)
        directory, inputs = await _save_transform_files(files, items)
        try:
            parsed_plan = json.loads(plan) if plan else None
            return sample_transform(inputs, script, plan=parsed_plan)
        finally:
            shutil.rmtree(directory, ignore_errors=True)
    except (ValueError, json.JSONDecodeError) as exception:
        raise HTTPException(status_code=422, detail=str(exception)) from exception


@app.post("/v1/data-transforms/run")
async def data_transform_run(files: list[UploadFile] = File(...), metadata: str = Form(...),
                             script: str = Form(default=""), plan: str = Form(default=""),
                             output_format: str = Form(default="parquet")) -> FileResponse:
    directory: Optional[Path] = None
    try:
        items = json.loads(metadata)
        directory, inputs = await _save_transform_files(files, items)
        output = directory / "result.zip"
        parsed_plan = json.loads(plan) if plan else None
        run_transform(inputs, script, output, plan=parsed_plan, output_format=output_format)
        return FileResponse(output, media_type="application/zip", filename="result.zip",
                            background=BackgroundTask(shutil.rmtree, directory, ignore_errors=True))
    except (ValueError, json.JSONDecodeError) as exception:
        if directory is not None:
            shutil.rmtree(directory, ignore_errors=True)
        raise HTTPException(status_code=422, detail=str(exception)) from exception


@app.post("/v1/deliverables/pptx")
async def generate_pptx(request: DeliverableRequest) -> Response:
    return await _artifact_response("pptx", request, "application/vnd.openxmlformats-officedocument.presentationml.presentation")


@app.post("/v1/deliverables/html_slides")
async def generate_html_slides(request: DeliverableRequest) -> Response:
    return await _artifact_response("html_slides", request, "text/html; charset=utf-8")


@app.get("/v1/ppt-skills")
async def list_ppt_skills() -> list[dict[str, object]]:
    return ppt_skill_catalog()


@app.post("/v1/deliverables/docx")
async def generate_docx(request: DeliverableRequest) -> Response:
    return await _artifact_response("docx", request, "application/vnd.openxmlformats-officedocument.wordprocessingml.document")


@app.post("/v1/deliverables/pdf")
async def generate_pdf(request: DeliverableRequest) -> Response:
    return await _artifact_response("pdf", request, "application/pdf")


@app.post("/v1/deliverables/financial_report")
async def generate_financial_report(request: DeliverableRequest) -> Response:
    return await _artifact_response("financial_report", request, "application/json; charset=utf-8")


@app.post("/v1/deliverables/mermaid")
async def generate_mermaid(request: DeliverableRequest) -> Response:
    return await _artifact_response("mermaid", request, "text/plain; charset=utf-8")


@app.post("/v1/deliverables/excalidraw")
async def generate_excalidraw(request: DeliverableRequest) -> Response:
    return await _artifact_response("excalidraw", request, "application/json; charset=utf-8")


async def _artifact_response(output_format: str, request: DeliverableRequest, media_type: str) -> Response:
    try:
        result = await generate_artifact(output_format, request)
    except ValueError as exception:
        raise HTTPException(status_code=422, detail=str(exception)) from exception
    return Response(result.content, media_type=media_type, headers={
        "X-FinFlow-Quality-Passed": str(result.quality.passed).lower(),
        "X-FinFlow-Quality-Issues": str(len(result.quality.issues)),
        "X-FinFlow-Validator-Version": result.quality.validator_version,
        "X-FinFlow-Visual-Review": str(result.quality.metrics.get("visual_review_status", "not_applicable")),
    })
