#!/bin/sh
# Browser subprocesses do not need platform, database, or model API secrets.
# This limits inherited configuration, not an OS-level multi-tenant boundary.
# Start on a neutral page, not Chromium's internal New Tab page. The latter
# is closed by browser-use's domain policy while it is still attaching CDP.
for arg in "$@"; do
    case "$arg" in
        --remote-debugging-port=*) set -- "$@" about:blank; break ;;
    esac
done
exec env -i PATH=/usr/local/bin:/usr/bin:/bin HOME="$HOME" DISPLAY="${DISPLAY:-:99}" LANG="${LANG:-C.UTF-8}" XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp}" /usr/bin/chromium "$@"
