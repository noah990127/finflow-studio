#!/bin/sh
set -eu
cd "$(dirname "$0")"
"${DATABUDDY_DESKTOP_PYTHON:-python3.12}" -I install.py
exec ./local-agent start
