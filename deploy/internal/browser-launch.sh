#!/bin/sh
# Browser subprocesses do not need platform, database, or model API secrets.
# This limits inherited configuration, not an OS-level multi-tenant boundary.
exec env -i PATH=/usr/local/bin:/usr/bin:/bin HOME="$HOME" DISPLAY="${DISPLAY:-:99}" LANG="${LANG:-C.UTF-8}" XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp}" /usr/bin/chromium "$@"
