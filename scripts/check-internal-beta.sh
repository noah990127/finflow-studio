#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CORE_PYTHON="${FINFLOW_TEST_PYTHON:-$ROOT/worker-python/.venv312/bin/python}"
BROWSER_PYTHON="${FINFLOW_BROWSER_TEST_PYTHON:-$ROOT/worker-python/.venv-browser-agent/bin/python}"
FIXTURE="${FINFLOW_LARGE_PREVIEW_FIXTURE:-$ROOT/.run/internal-beta/large-100k-200.xlsx}"
[[ -x "$CORE_PYTHON" && -x "$BROWSER_PYTHON" ]] || { echo "Set FINFLOW_TEST_PYTHON and FINFLOW_BROWSER_TEST_PYTHON to installed test runtimes." >&2; exit 1; }
"$CORE_PYTHON" -I "$ROOT/scripts/check_welink_boundary.py"
(cd "$ROOT/frontend" && node --test tests/*.test.mjs && npm run build)
if [[ ! -f "$FIXTURE" ]]; then "$CORE_PYTHON" "$ROOT/scripts/generate-large-preview-fixture.py" "$FIXTURE"; fi
(cd "$ROOT/backend-java" && mvn "-Dfinflow.preview.large.path=$FIXTURE" test)
(cd "$ROOT/worker-python" && "$CORE_PYTHON" -m pytest -q tests/test_codex_runtime.py tests/test_fixed_work.py tests/test_document_parser.py tests/test_data_transform.py tests/test_deliverables.py)
(cd "$ROOT/worker-python" && "$BROWSER_PYTHON" -m pytest -q tests/test_browser_execution_progress.py tests/test_browser_recovery.py tests/test_browser_verification.py tests/test_browser_page_dependencies.py tests/test_browser_failure_classification.py)
# Requires the Vite dev server. API calls are intercepted; no real task is submitted.
node "$ROOT/scripts/verify-internal-beta-ui.cjs"
