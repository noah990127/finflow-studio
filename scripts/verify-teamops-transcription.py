"""Interrupt real local Whisper inference and verify resumable TeamOps recording ingestion.

Requires Java 21, built frontend and backend, Chromium, Playwright, ffmpeg with
flite, an installed Worker, and an existing local faster-whisper model directory.
Only a synthetic voice and disposable loopback services are used.
"""
import argparse
from contextlib import contextmanager
import os
from pathlib import Path
import runpy
import secrets
import socket
import subprocess
import tempfile
import time
import wave

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
helpers = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
enterprise = helpers["helpers"]


@contextmanager
def worker(args, port, work):
    env = dict(PATH=os.environ["PATH"], PYTHONPATH=str(HERE.parent / "worker-python"),
               TMPDIR=str(work), OMP_NUM_THREADS="2", HF_HUB_OFFLINE="1",
               WHISPER_MODEL=str(args.model.resolve()))
    cmd = [str(args.worker_python.absolute()), "-m", "uvicorn", "app.api.app:app",
           "--host", "127.0.0.1", "--port", str(port)]
    with (work / "worker.log").open("ab") as log:
        process = subprocess.Popen(cmd, cwd=work, env=env, stdout=log, stderr=subprocess.STDOUT)
        try:
            for _ in range(300):
                if process.poll() is not None:
                    raise RuntimeError("Worker stopped during startup")
                try:
                    with socket.create_connection(("127.0.0.1", port), timeout=1):
                        break
                except OSError:
                    time.sleep(.2)
            else:
                raise RuntimeError("Worker startup timed out")
            yield
        finally:
            # Abruptly kill only this script's own disposable child.
            process.kill()
            process.wait(timeout=15)


def voice(work):
    path = work / "recording.wav"
    phrase = "Please prepare the weekly sales report by Friday afternoon. We need to review our progress next week."
    subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                    f"flite=text='{phrase}':voice=slt", "-ar", "16000", "-ac", "1", str(path)], check=True)
    with wave.open(str(path), "rb") as stream:
        speech = stream.readframes(stream.getnframes())
    with wave.open(str(path), "wb") as stream:
        stream.setparams((1, 2, 16000, 0, "NONE", "NONE"))
        # One short utterance per window avoids repetitive decoder loops on small CPU models.
        track = bytearray(270 * 32000)
        for second in (0, 125, 245):
            track[second * 32000:second * 32000 + len(speech)] = speech
        stream.writeframes(track)
    return path


def wait_for(client, path, condition, timeout=180):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        jobs = client.call(path + "/transcriptions")
        if condition(jobs):
            return jobs
        if jobs and jobs[0]["state"] == "PAUSED":
            raise RuntimeError("Transcription paused. Check the CPU model and Worker environment.")
        time.sleep(.2)
    raise TimeoutError("Unexpected queue state or transcription timeout")


def verify(args, work, worker_port, server_port, password):
    voice_path = voice(work)
    tenant, _ = enterprise["bootstrap"](server_port, password, secrets.token_urlsafe(24))
    origin = "http://127.0.0.1:" + str(server_port)
    admin = enterprise["Client"](server_port).login("organizer", password)
    path = "/api/teamops/" + tenant
    errors = []
    with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium) as browser:
        page = helpers["workbench"](browser, origin, args.dist.resolve(), "organizer", password, 360, errors)
        button = helpers["button"]
        with worker(args, worker_port, work):
            page.goto("/#/team?tenant=" + tenant)
            button(page.get_by_role("navigation", name="团队工作台"), "会议").click()
            button(page, "整理会议").click()
            drawer = page.locator(".tf-drawer")
            drawer.locator("input[type=file]").set_input_files(voice_path)
            submit = button(drawer, "上传并后台转写")
            expect(submit).to_be_disabled()
            drawer.get_by_label("已向参会人说明").check()
            drawer.get_by_label("允许使用组织配置的模型整理内容").uncheck()
            with page.expect_response(lambda r: r.request.method == "POST" and r.url.endswith("/transcriptions")) as queued:
                submit.click()
            assert queued.value.status == 202
            job_id = queued.value.json()["id"]
            expect(page.get_by_text("后台转写", exact=False).first).to_be_visible()
            helpers["fits"](page)
            checkpoint, = wait_for(admin, path, lambda jobs: jobs and jobs[0]["seconds"] >= 115)
        print("PASS uploaded with consent, checkpoint", checkpoint["seconds"], "s, interrupted local Worker", flush=True)
        retry, = wait_for(admin, path, lambda jobs: jobs and jobs[0]["state"] == "RETRY")
        assert retry["seconds"] >= checkpoint["seconds"] and retry["attempt"] == 1
        expect(page.get_by_text("等待自动续转", exact=False)).to_be_visible()
        page.close()
        with worker(args, worker_port, work):
            wait_for(admin, path, lambda jobs: not jobs, timeout=300)
        meetings = admin.call(path + "/meetings")
        assert meetings["total"] == 1 and meetings["items"][0]["id"] == job_id
        draft = admin.call(path + "/meetings/" + job_id)
        assert draft["status"] == "DRAFT" and draft["recordingAvailable"]
        timestamps = [s["at"] for s in draft["segments"]]
        assert timestamps == sorted(timestamps)
        assert timestamps[0] < "00:00:30" and timestamps[-1] >= "00:04:00"
        assert not errors, errors
        print("PASS automatic resume after browser close, one private draft from", len(timestamps), "excerpts", flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=enterprise["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--worker-python", type=Path, required=True)
    parser.add_argument("--model", type=Path, required=True)
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not (args.model / "model.bin").is_file():
        parser.error("Expected an existing offline CTranslate2 Whisper model directory")
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
    password = secrets.token_urlsafe(32)
    with tempfile.TemporaryDirectory(prefix="teamops-recording-") as tmp:
        work = Path(tmp)
        with enterprise["backend"](args.java, args.jar.resolve(), work, password, worker_port=port) as server:
            verify(args, work, port, server, password)


if __name__ == "__main__":
    main()
