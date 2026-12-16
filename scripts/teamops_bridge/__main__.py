"""Read-only deployment check. No provider imports or job execution."""
import json
import sys

from . import Bridge, BridgeError


def main():
    if sys.argv[1:] == ["contract"]:
        from .v1 import contract
        print(json.dumps(contract(), sort_keys=True))
        return 0
    if sys.argv[1:] != ["status"]:
        print("用法  python3 -m teamops_bridge {status|contract}", file=sys.stderr)
        return 2
    try:
        bridge = Bridge.from_env()
        bridge.ready()
    except BridgeError as exc:
        print(str(exc), file=sys.stderr)
        return 1
    print(json.dumps({"provider": bridge.provider, "ready": True}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
