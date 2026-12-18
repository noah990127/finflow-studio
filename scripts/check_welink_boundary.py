"""Fail the product release if a desktop connector or an unreviewed process launcher enters a server."""
import ast
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
WORKER_LAUNCHES = {
    "agent/codex_runtime.py": 1, "agent/opencode_runtime.py": 2, "artifacts/presentation_review.py": 1,
    "browser_agent/remote_view.py": 2, "llm.py": 1, "manual_recorder/engine.py": 2, "office_preview.py": 4,
    "research.py": 1,
}
DESKTOP = re.compile(r"(?i)we[-_.]?link|local[-_.]agent")
CLI = re.compile(r"(?i)we[-_.]?link[-_. ]?cli\b|local[-_.]agent|welink-cli\.json")
JAVA_LAUNCH = re.compile(r"\bProcessBuilder\b|\.\s*exec\s*\(|\bProcessImpl\b")
JAVA_TASK = "com/finflow/studio/business/TaskCliConnector.java"
DOCKER = {
    "backend-java/Dockerfile": "java-api", "worker-python/Dockerfile": "python-worker",
    "deploy/internal/Dockerfile.worker": "python-worker", "deploy/internal/Dockerfile.browser-agent": "browser-agent",
    "deploy/internal/Dockerfile.browser-pool": "browser-pool",
}


def java_ok(name, code):
    if name == JAVA_TASK:
        if "ServerProcessPolicy.checkServer(System.getenv())" not in code:
            return False
        code = code.replace("new ProcessBuilder(ServerProcessPolicy.taskExecutable(Path.of(config.executable())).toString())"
                            ".redirectError(ProcessBuilder.Redirect.DISCARD)", "", 1)
        if DESKTOP.search(code):
            return False
    return not JAVA_LAUNCH.search(code)


def python_ok(name, code):
    tree = ast.parse(code)
    aliases = {}
    for node in ast.walk(tree):
        if isinstance(node, ast.ImportFrom):
            for entry in node.names:
                aliases[entry.asname or entry.name] = (node.module or "") + "." + entry.name
        elif isinstance(node, ast.Import):
            for entry in node.names:
                aliases[entry.asname or entry.name] = entry.name
    count = 0
    for node in ast.walk(tree):
        if not isinstance(node, ast.Call):
            continue
        if not isinstance(node.func, (ast.Attribute, ast.Name)):
            continue
        head, sep, tail = ast.unparse(node.func).partition(".")
        call = aliases.get(head, head) + sep + tail
        if re.fullmatch(r"(?:subprocess\.(?:Popen|run|call|check_call|check_output|getoutput|getstatusoutput)|"
                        r"(?:asyncio(?:\.subprocess)?\.)?create_subprocess_(?:exec|shell)|"
                        r"os\.(?:system|popen|exec\w*|spawn\w*|posix_spawn\w*))", call):
            count += 1
    return count <= WORKER_LAUNCHES.get(name, 0) and not (count and DESKTOP.search(code))


def violations(root):
    java = root / "backend-java/src/main/java"
    worker = root / "worker-python/app"
    bridge = root / "scripts/teamops_bridge"
    for path in java.rglob("*.java"):
        if not java_ok(path.relative_to(java).as_posix(), path.read_text(encoding="utf-8")):
            yield path
    for base in (worker, bridge):
        for path in base.rglob("*.py"):
            name = path.relative_to(base).as_posix()
            if base == bridge and name.startswith(("tests/", "build/")):
                continue
            if not python_ok(name if base == worker else "bridge/"+name, path.read_text(encoding="utf-8")):
                yield path
    for file, role in DOCKER.items():
        path = root / file
        code = path.read_text(encoding="utf-8")
        if CLI.search(code) or f"ENV DATABUDDY_SERVER={role}\n" not in code:
            yield path
    for path in root.glob("docker-compose*.yml"):
        code = "\n".join(line for line in path.read_text(encoding="utf-8").splitlines() if not line.lstrip().startswith("#"))
        if CLI.search(code):
            yield path
    # The wheel and the worker have independent, deliberately narrow Docker build contexts.
    if (worker / "_desktop_boundary.py").read_bytes() != (bridge / "_desktop_boundary.py").read_bytes():
        yield bridge / "_desktop_boundary.py"
    for file, expected in {
        "worker-python/app/__init__.py": "_enforce()",
        "scripts/teamops_bridge/_transport.py": "enforce()",
        "local-agent/internal/welink/cli.go": "requireDesktop()",
        "local-agent/internal/welink/connector.go": "requireDesktop()",
    }.items():
        if expected not in (root/file).read_text(encoding="utf-8"):
            yield root/file


if __name__ == "__main__":
    errors = list(violations(ROOT))
    for path in errors:
        print("FAIL desktop boundary:", path.relative_to(ROOT), file=sys.stderr)
    if errors:
        sys.exit("WeLink CLI must run on the paired employee computer. Review new server process launches.")
    print("PASS WeLink desktop boundary")
