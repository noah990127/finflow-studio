#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
(cd "$ROOT" && python3 -I scripts/acceptance_doc.py check --base 7d084ddc54d578f5fd14b8d409caba3d41bebbe6 && python3 -I -m unittest discover -s scripts/tests -p "test_acceptance*.py")
(cd "$ROOT/frontend" && npm ci && npm run build && node --test tests/*.test.mjs)
(cd "$ROOT/backend-java" && mvn test)
PYTHON="${FINFLOW_TEST_PYTHON:-$ROOT/worker-python/.venv-browser-agent/bin/python}"
(cd "$ROOT/worker-python" && "$PYTHON" -m pytest tests/test_browser_execution_progress.py tests/test_browser_recovery.py -q)
