#!/usr/bin/env bash
# Start only the isolated lab; does not start or change Nexus dev services.
set -euo pipefail
cd "$(dirname "$0")/../worker-python"
PYTHON="${MANUAL_RECORDER_PYTHON:-.venv312/bin/python}"
if [[ ! -x "$PYTHON" ]]; then PYTHON=python3; fi
export MANUAL_RECORDER_DATA_DIR="${MANUAL_RECORDER_DATA_DIR:-$PWD/../.local-runtime/manual-recording}"
if [[ -z "${PLAYWRIGHT_BROWSERS_PATH:-}" && -d "$PWD/../.local-runtime/manual-recorder-browsers" ]]; then
  export PLAYWRIGHT_BROWSERS_PATH="$PWD/../.local-runtime/manual-recorder-browsers"
fi
exec "$PYTHON" -m uvicorn app.manual_recorder.service:app --host 127.0.0.1 --port "${MANUAL_RECORDER_PORT:-5186}" --no-access-log
