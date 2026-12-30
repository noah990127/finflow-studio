#!/usr/bin/env python3
"""Manage an external Studio deployment profile. Python 3.11+ and Docker Compose v2."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import ssl
import subprocess
import sys
import tempfile
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / "docker-compose.internal.yml"
BRIDGE = "teamops-bridge-gateway"
JAVA, WORKER = "java-api", "python-worker"
BUILT_SERVICES = ("frontend", JAVA, WORKER, "browser-pool")
REVISION_LABEL = "studio.site.revision"
CONTRACTS = ("studio-site/v1", "teamops-bridge/v1", "welink-cli/v1", "oidc-identities/v1",
             "studio-task-v1", "company-portals/v1", "internal-https/v1", "desktop-release/v1")
# Only these capabilities can introduce host files. Never mount the profile directory.
BINDINGS = {
    "oidc": (JAVA, "FINFLOW_AUTH_SSO_FILE", "/opt/databuddy/auth/oidc.json"),
    "identities": (JAVA, "FINFLOW_AUTH_SSO_IDENTITIES_FILE", "/opt/databuddy/auth/oidc-identities.json"),
    "connectors": (JAVA, "FINFLOW_TEAMOPS_CONNECTORS", "/run/secrets/teamops-connectors.json"),
    "mail": (JAVA, "FINFLOW_TEAMOPS_MAIL_POLICY", "/run/secrets/notice-mail.json"),
    "portals": (JAVA, "FINFLOW_COMPANY_PORTALS_FILE", "/opt/databuddy/company-portals.json"),
    "taskCli": (JAVA, "FINFLOW_TASK_CLI_CONFIG", "/opt/studio/tasks.json"),
    "taskProgram": (JAVA, None, "/opt/studio/task-adapter"),
    "devicePackages": (JAVA, "FINFLOW_TEAMOPS_DEVICE_PACKAGE_PATH", "/opt/databuddy/desktop-packages"),
    "javaTrust": (JAVA, None, "/opt/databuddy/trust.jks"),
    "openaiKey": (WORKER, "OPENAI_API_KEY_FILE", "/run/secrets/openai-key"),
    "opencodeProvider": (WORKER, "OPENCODE_PROVIDER_CONFIG", "/run/secrets/opencode-provider.json"),
    "deepseekKey": (WORKER, "DEEPSEEK_API_KEY_FILE", "/run/secrets/deepseek-key"),
    "workerCa": (WORKER, "SSL_CERT_FILE", "/opt/databuddy/trust.pem"),
}
GATEWAY_FILES = {"bridgeCert": "STUDIO_BRIDGE_TLS_CERT", "bridgeKey": "STUDIO_BRIDGE_TLS_KEY"}
GENERATE = ("FINFLOW_AUTH_DEFAULT_PASSWORD", "FINFLOW_AUTH_JWT_SECRET", "DATABASE_PASSWORD",
            "MINIO_ROOT_PASSWORD", "ONLYOFFICE_JWT_SECRET", "BROWSER_AGENT_TOKEN", "SEARXNG_SECRET")


class Invalid(Exception):
    pass


def require(condition, message):
    if not condition:
        raise Invalid(message)


def unique(items):
    result = {}
    for key, value in items:
        require(key not in result, "JSON 存在重复字段")
        result[key] = value
    return result


def document(path, name):
    try:
        require(path.stat().st_size <= 8 * 1024 * 1024, f"{name} 超过 8 MiB")
        obj = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique)
        require(isinstance(obj, dict), f"{name} 必须是 JSON 对象")
        return obj
    except (OSError, ValueError, RecursionError):
        raise Invalid(f"{name} 无法读取或 JSON 无效") from None


def external(path):
    path = path.expanduser().resolve()
    require(not path.is_relative_to(ROOT) and not ROOT.is_relative_to(path),
            "站点和产品目录必须相互独立")
    require(not any((part / ".git").is_file() or (part / ".git/HEAD").is_file() for part in (path, *path.parents)),
            "站点路径不可位于 Git 工作树中")
    require(not any(c in str(path) for c in "\r\n$"), "部署路径含不支持的字符")
    return path


def initialize(site, args):
    require(not site.exists(), "站点已存在，拒绝覆盖。升级时直接执行 check")
    require(re.fullmatch(r"[a-z0-9][a-z0-9_-]*", args.project), "Compose 项目名无效")
    if args.from_env:
        data = args.from_env.read_bytes()
        require(data.strip(), "原环境文件为空")
    else:
        lines = (ROOT / "deploy/internal/env.example").read_text(encoding="utf-8").splitlines()
        lines[0] = "# Private site configuration. Keep outside every checkout and build context."
        for i, line in enumerate(lines):
            key = line.partition("=")[0]
            if key in GENERATE:
                lines[i] = key + "=" + secrets.token_hex(48)
        data = ("\n".join(lines)+"\n").encode()
    site.mkdir(mode=0o700, parents=True)
    (site / "site.env").write_bytes(data)
    if args.new:
        (site / "site.fresh").write_text(args.project+"\n", encoding="ascii")
    manifest = dict(version=1, project=args.project, requires=["studio-site/v1"], files={})
    (site / "site.json").write_text(json.dumps(manifest, indent=2)+"\n", encoding="utf-8")
    print("已创建独立站点。未启动服务。请在站点内设置 site.env 和 site.json 后执行 check。")


def stage(site, args):
    """Do not switch, stash, reset or run code in the user's existing checkout."""
    target = args.destination.resolve()
    require(not target.exists() and not target.is_relative_to(ROOT) and not target.is_relative_to(site),
            "请使用产品目录、站点目录以外的全新工作目录")
    require(site.is_dir() and (site / "site.json").is_file(), "请先准备独立站点")
    require(re.fullmatch("[a-f0-9]{40}", args.revision), "请指定已取回并核实的完整提交 SHA")
    count = subprocess.run(["git", "status", "--porcelain", "-z", "--no-renames"], cwd=ROOT,
                           capture_output=True, check=True).stdout.count(b"\0")
    subprocess.run(["git", "worktree", "add", "--detach", str(target), args.revision],
                   cwd=ROOT, capture_output=True, check=True)
    print(f"已独立检出 {args.revision}。原工作树有 {count} 个改动项，均未迁移或覆盖。")
    print("审核目标提交后，请在新工作树中对原站点执行 check。")


def site_file(site, name, value):
    require(isinstance(value, str) and value and not Path(value).is_absolute(), f"{name} 需使用站点相对路径")
    path = (site / value).resolve()
    require(path.is_relative_to(site) and path != site and "$" not in str(path)
            and not any(c in str(path) for c in "\r\n"), f"{name} 不可越出站点或使用特殊路径")
    if name == "devicePackages":
        require(path.is_dir() and (path / "SHA256SUMS").is_file(), "缺少桌面安装包目录或清单")
    else:
        require(path.is_file() and path.stat().st_size, f"{name} 不存在、为空或不是文件")
    return path


def version_one(obj):
    return type(obj.get("version")) is int and obj["version"] == 1


def active_desktop(channel):
    # The site administrator controls this small file outside the read-only
    # package mount. Never accept a digest supplied by the download directory.
    current = channel / "current.json"
    require(not current.is_symlink() and current.is_file() and (os.name=="nt" or not current.stat().st_mode & 0o022),
            "当前桌面发行指针缺失或权限过宽")
    record = document(current, "current.json")
    require(set(record)=={"version","release","sha256","previous"} and version_one(record)
            and matches(r"[a-zA-Z0-9][a-zA-Z0-9._+-]{0,63}",record["release"])
            and matches("[0-9a-f]{64}",record["sha256"]), "桌面发行指针格式不正确")
    path = channel / "releases" / record["release"] / "packages"
    manifest = path/"SHA256SUMS"
    require(path.resolve()==path and not manifest.is_symlink() and manifest.is_file()
            and manifest.stat().st_size<=2048 and
            hashlib.sha256(manifest.read_bytes()).hexdigest()==record["sha256"], "桌面发行目录与独立批准摘要不一致")
    return path, record


def check_packages(root):
    manifest = root / "SHA256SUMS"
    require(not manifest.is_symlink() and 0 < manifest.stat().st_size <= 2048, "桌面清单无效")
    names = {"SHA256SUMS"}
    targets = set()
    for line in manifest.read_text(encoding="ascii").splitlines():
        entry = re.fullmatch(r"([0-9a-f]{64})  (databuddy-local-agent-((?:windows|linux|darwin)-(?:amd64|arm64))\.(zip|exe))", line)
        require(entry and entry[3] not in targets, "桌面清单条目无效或重复")
        if entry[4] == "exe":
            require(entry[3] == "windows-amd64", "安装程序平台错误")
        archive = root / entry[2]
        targets.add(entry[3])
        maximum = 512 if entry[4] == "exe" else 16
        require(not archive.is_symlink() and archive.is_file() and 0 < archive.stat().st_size <= maximum * 1024 * 1024,
                "桌面安装包大小或类型错误")
        with archive.open("rb") as stream:
            if entry[4] == "exe":
                require(stream.read(2) == b"MZ", "安装程序格式错误")
                stream.seek(0)
            require(hashlib.file_digest(stream, "sha256").hexdigest() == entry[1], "桌面安装包错误或摘要不匹配")
        names.add(entry[2])
    require(len(names) > 1 and names == {item.name for item in root.iterdir()},
            "桌面分发目录仅允许包含清单和已批准的安装包")


def matches(pattern, value):
    return isinstance(value, str) and re.fullmatch(pattern, value) is not None


def validate_login(files):
    import base64
    require("oidc" in files, "独立名册需要 oidc")
    login = document(files["oidc"], "oidc")
    urls = {"issuer", "authorizationEndpoint", "tokenEndpoint", "redirectUri"}
    required = urls | {"clientId", "clientSecret", "publicKey"}
    require(set(login) == (required if "identities" in files else required | {"identities"})
            and all(isinstance(login[k], str) and login[k].strip() for k in required)
            and all(secure_url(login[k]) for k in urls)
            and urlsplit(login["redirectUri"]).path == "/api/auth/sso/callback",
            "OIDC 缺少字段、名册或有效的 HTTPS 端点及回调")
    # Check the transport format here. The Java provider validates the RSA key itself.
    try:
        key = login["publicKey"]
        der = base64.b64decode(key + "=" * (-len(key) % 4), validate=True)
        require(len(der) >= 256 and der.startswith(b"\x30"), "OIDC 公钥格式错误或长度不足")
    except ValueError:
        raise Invalid("OIDC 公钥应为 DER 的标准 Base64") from None
    roster = login
    if "identities" in files:
        roster = document(files["identities"], "identities")
        require(set(roster) == {"version", "issuer", "clientId", "identities"} and version_one(roster)
                and all(login[k] == roster[k] for k in ("clientId", "issuer")),
                "身份名册缺少受信绑定或版本不符")
    require(isinstance(roster["identities"], list) and roster["identities"], "身份名册不得为空")
    names, subjects, numbers = set(), set(), set()
    for item in roster["identities"]:
        require(isinstance(item, dict) and set(item) <= {"username", "subject", "adoptExisting", "employeeId", "displayName"}
                and ("employeeId" not in item or (matches(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,63}",item["employeeId"])
                     and item["employeeId"] not in numbers))
                and ("displayName" not in item or ("employeeId" in item
                     and matches(r"[^\x00-\x1f\x7f-\x9f]{1,80}", item["displayName"]) and item["displayName"].strip()))
                and ("identities" not in files or "adoptExisting" in item)
                and type(item.get("adoptExisting", False)) is bool
                and matches(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{2,63}", item.get("username"))
                and matches(r"[!-~]{1,255}", item.get("subject"))
                and item["username"].lower() != "default"
                and item["username"].lower() not in names and item["subject"] not in subjects,
                "身份名册字段、格式或唯一性检查失败")
        names.add(item["username"].lower())
        subjects.add(item["subject"])
        if "employeeId" in item:
            numbers.add(item["employeeId"])
    return names


def validate_mail(policy):
    address = r"[A-Za-z0-9_.+%-]+@[A-Za-z0-9.-]+[.][A-Za-z]{2,}"
    require(set(policy) == {"version", "provider", "apiKey", "from", "endpoint", "workspaceUrl", "tenants"}
            and version_one(policy) and policy["provider"] == "internal-https"
            and matches(r"[A-Za-z0-9_-]{32,512}", policy["apiKey"])
            and matches(address, policy["from"]) and len(policy["from"]) <= 254
            and secure_url(policy["endpoint"]) and urlsplit(policy["endpoint"]).path == "/v1/notifications"
            and isinstance(policy["workspaceUrl"], str) and secure_url(policy["workspaceUrl"].removesuffix("#/team"))
            and isinstance(policy["tenants"], dict) and policy["tenants"],
            "通知配置缺少 internal-https/v1 必需的凭据、收发范围或 HTTPS 地址")
    for tenant, approval in policy["tenants"].items():
        require(matches(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}", tenant) and isinstance(approval, dict)
                and set(approval) == {"approvedSince", "recipients"}
                and matches(r"(?i)[+-]?\d{4,10}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{0,9})?(?:Z|[+-]\d\d:\d\d(?::\d\d)?)",
                            approval["approvedSince"])
                and isinstance(approval["recipients"], dict) and approval["recipients"]
                and all(matches(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{2,63}", user) and matches(address, email)
                        and len(email) <= 254 for user, email in approval["recipients"].items()),
                "通知审批时间或收件人映射无效")


def validate_connectors(policy):
    def identifier(value, limit=64):
        return matches(r"[^\s\x00-\x1f\x7f-\x9f]+", value) and len(value) <= limit
    require(isinstance(policy, dict) and set(policy) <= {"tenants", "personalWeTask"}
            and isinstance(policy.get("tenants"), dict) and "personal" not in policy["tenants"]
            and (policy["tenants"] or "personalWeTask" in policy),
            "连接策略缺少租户、使用保留名称 personal 或包含未知字段")
    entries = dict(policy["tenants"])
    if "personalWeTask" in policy:
        channel = policy["personalWeTask"]
        require(isinstance(channel, dict) and "wetaskToken" in channel
                and set(channel) <= {"wetaskToken", "people", "wetaskTaskBaseUrl", "sharedTenants"},
                "个人 WeTask 通道只能配置个人读取密钥、人员、受信工单链接和同源组织")
        shared = channel.get("sharedTenants", [])
        require(isinstance(shared, list) and all(identifier(org) and isinstance(entries.get(org), dict)
                and "wetaskToken" in entries[org] for org in shared) and len(set(shared)) == len(shared),
                "同源组织必须是启用 WeTask 的已配置组织，不能重复")
        # Apply exactly the same token uniqueness, roster and URL checks as for
        # team connectors, without changing the supplied document or granting writes.
        entries["personal"] = dict(channel, wetaskWorkspace=True)
        entries["personal"].pop("sharedTenants", None)
    tokens = set()
    providers = {"welinkToken", "wetaskToken", "outlookToken"}
    maps = {"people", "projects", "wetaskProjects"}
    for tenant, entry in entries.items():
        require(identifier(tenant) and isinstance(entry, dict) and set(entry) <= providers | maps | {
                    "chatEnabled", "wetaskWorkspace", "wetaskTeamFiles", "wetaskTaskBaseUrl", "outlookMinutesAttachment"}
                and all(isinstance(entry.get(k, {}), dict) for k in maps)
                and type(entry.get("wetaskWorkspace", False)) is bool
                and (not entry.get("wetaskWorkspace") or "wetaskToken" in entry)
                and type(entry.get("wetaskTeamFiles", False)) is bool
                and (not entry.get("wetaskTeamFiles") or entry.get("wetaskWorkspace"))
                and type(entry.get("outlookMinutesAttachment", False)) is bool
                and (not entry.get("outlookMinutesAttachment") or "outlookToken" in entry)
                and type(entry.get("chatEnabled", False)) is bool
                and (not entry.get("chatEnabled") or "welinkToken" in entry),
                "连接策略租户字段、映射或聊天授权无效")
        if "wetaskTaskBaseUrl" in entry:
            base = entry["wetaskTaskBaseUrl"]
            require(entry.get("wetaskWorkspace") and secure_url(base) and len(base) <= 512
                    and re.fullmatch(r"[A-Za-z0-9_./~-]*", urlsplit(base).path)
                    and not set(urlsplit(base).path.split("/")) & {".", ".."} and "//" not in urlsplit(base).path,
                    "WeTask 任务链接须为管理员指定的 HTTPS 路径前缀")
        for field in providers & entry.keys():
            token = entry[field]
            require(matches(r"[a-zA-Z0-9._~+/-]{32,512}=*", token) and len(token) <= 512 and token not in tokens,
                    "连接策略的服务令牌格式无效或重复")
            tokens.add(token)
        employees, addresses, targets = set(), set(), set()
        for user, person in entry.get("people", {}).items():
            require(identifier(user) and isinstance(person, dict) and set(person) <= {"employeeId", "email"}
                    and identifier(person.get("employeeId"), 256) and person["employeeId"] not in employees,
                    "连接策略人员映射缺少有效工号或存在重复")
            employees.add(person["employeeId"])
            if "outlookToken" in entry or "email" in person:
                email = person.get("email")
                require(matches(r"(?=.{1,64}@)[A-Za-z0-9_%+-]+(?:\.[A-Za-z0-9_%+-]+)*@"
                                r"(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z]{2,63}", email)
                        and len(email) <= 254 and email.lower() not in addresses, "连接策略邮箱缺失、无效或重复")
                addresses.add(email.lower())
        for project, target in entry.get("projects", {}).items():
            require(identifier(project) and identifier(target, 256) and target not in targets,
                    "连接策略项目映射无效或重复")
            targets.add(target)
        for target, label in entry.get("wetaskProjects", {}).items():
            require(identifier(target, 256) and target not in targets
                    and matches(r"[^\x00-\x1f\x7f-\x9f]{1,160}", label) and label.strip(),
                    "WeTask 项目名称无效或目标冲突")


def validate_files(files):
    if "devicePackages" in files:
        check_packages(files["devicePackages"])
    for field in ("oidc", "identities", "mail"):
        if field in files:
            require(files[field].stat().st_size <= 4 * 1024 * 1024, f"{field} 超过 4 MiB")
    names = validate_login(files) if "identities" in files or "oidc" in files else set()
    if "mail" in files:
        validate_mail(document(files["mail"], "mail"))
    if "portals" in files:
        portals = document(files["portals"], "portals")
        links = portals.get("links")
        require(version_one(portals) and set(portals) == {"version","links"} and isinstance(links, dict)
                and links and set(links) <= {"wetask","outlook","welinkHelp"}
                and files["portals"].stat().st_size <= 8192
                and all(secure_url(v) and len(v)<=512 and re.fullmatch(r"[a-zA-Z0-9_./~-]*",urlsplit(v).path)
                        and ".." not in urlsplit(v).path.split("/") for v in links.values()),
                "企业服务入口须为 v1 允许的 HTTPS 地址")
    if "connectors" in files:
        validate_connectors(document(files["connectors"], "connectors"))
    require(("taskCli" in files) == ("taskProgram" in files), "任务适配器须同时声明 taskCli 和 taskProgram")
    if "taskCli" in files:
        require(files["taskCli"].stat().st_size <= 1024 * 1024, "taskCli 超过 1 MiB")
        program = files["taskProgram"]
        require(not DESKTOP_FILE.search(program.name), "禁止将 WeLink 桌面程序作为服务器任务适配器")
        with program.open("rb") as handle:
            if handle.read(2) == b"#!":
                script = handle.read(1048577)
                require(len(script) <= 1048576 and not DESKTOP_FILE.search(script.decode("utf-8","replace")),
                        "任务脚本过大或包含 WeLink 桌面调用")
        config = document(files["taskCli"], "taskCli")
        require(config.get("executable") == BINDINGS["taskProgram"][2] and os.access(files["taskProgram"], os.X_OK)
                and isinstance(config.get("projects"), dict), "任务程序、挂载路径或项目配置无效")
        for project, binding in config["projects"].items():
            require(project.strip() and len(project) <= 100 and isinstance(binding, dict)
                    and matches(r"[a-z][a-z0-9-]{0,62}", binding.get("alias"))
                    and isinstance(binding.get("workspaceId"), str) and binding["workspaceId"].strip()
                    and len(binding["workspaceId"]) <= 200 and isinstance(binding.get("writeFields"), list)
                    and all(matches(r"[A-Za-z0-9_-]{1,100}", k) for k in binding["writeFields"]),
                    "任务项目别名、任务空间或写入字段无效")
    if GATEWAY_FILES.keys() & files.keys():
        require(GATEWAY_FILES.keys() <= files.keys() and "connectors" in files,
                "桥接网关需要 connectors、bridgeCert 和 bridgeKey")
        ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER).load_cert_chain(
            str(files["bridgeCert"]), str(files["bridgeKey"]), password=lambda: b"")
    for key in ("openaiKey","deepseekKey"):
        if key in files:
            require(files[key].stat().st_size <= 8194 and
                    re.fullmatch(rb"[\x21-\x7e]{1,8192}(?:\r?\n)?",files[key].read_bytes()),
                    f"{key} 需要单行原始凭据")
    return names


def secure_url(url):
    if not isinstance(url, str) or not url.startswith("https://") or any(c.isspace() or c in "\\?#" or ord(c)<32 for c in url):
        return False
    u = urlsplit(url)
    return bool(u.hostname and not u.query and not u.fragment and u.username is None and u.port != 0)


def clean_environment():
    # Do not let inherited model credentials, Compose overrides or an unrelated .env select a different site.
    return {k: os.environ[k] for k in ("PATH","HOME","LANG","XDG_RUNTIME_DIR","DOCKER_CONFIG") if k in os.environ}


def build_revision():
    """Identify the build input, never infer the running release from a checkout."""
    def git(*args):
        return subprocess.run(["git", "--no-replace-objects", "--no-optional-locks", *args],
                              cwd=ROOT, env=clean_environment(), check=True, capture_output=True).stdout
    if not (ROOT/".git").exists():
        return None, False
    try:
        revision = git("rev-parse", "--verify", "HEAD^{commit}").strip().decode("ascii")
        if not matches("[0-9a-f]{40}", revision):
            return None, False
        dirty = git("status", "--porcelain", "-z", "--untracked-files=normal", "--ignore-submodules=none")
        # The frontend Dockerfile copies its entire context, including ignored .env files.
        ignored = git("ls-files", "--others", "--ignored", "--exclude-standard", "--directory", "-z",
                      "--", "frontend", "backend-java/src", "worker-python/app", "worker-python/skills")
        for path in ignored.split(b"\0"):
            # Only skip generated paths excluded from the corresponding Docker contexts.
            if not path or path.startswith((b"frontend/dist/", b"frontend/node_modules/")):
                continue
            if path.startswith(b"worker-python/") and path.endswith((b"/__pycache__/", b".pyc")):
                continue
            return revision, False
        return revision, not dirty
    except (OSError, ValueError, subprocess.SubprocessError):
        return None, False


DESKTOP_ENV = re.compile(r"(?i)(?:^|_)(?:WE_?LINK_?(?:CLI|HOME|BIN|EXE|PATH|PROFILE|SESSION|COOKIE|LOGIN|CONFIG|ADAPTER|COMMAND)|DATABUDDY_LOCAL_AGENT)(?:_|$)")
DESKTOP_FILE = re.compile(r"(?i)we[-_.]?link|local[-_.]agent")


def check_server_services(services, mounts):
    for name, svc in services.items():
        env = svc.get("environment", {})
        require(not any(DESKTOP_ENV.search(k) for k in env), "禁止给服务端注入 WeLink CLI 配置")
        if name not in (JAVA, WORKER, "browser-agent-a", "browser-agent-b", "browser-pool"):
            continue
        require(not any(svc.get(k) for k in ("privileged","devices","cap_add","entrypoint","command","pid","volumes_from")),
                "禁止覆盖应用服务启动命令或授予宿主机权限")
        for volume in svc.get("volumes", []):
            if volume["type"] == "bind":
                require((name, volume["target"]) in mounts, "禁止将未核准目录或桌面凭据挂载到应用服务")


def env_names(path):
    names = set()
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        key, sep, value = line.removeprefix("export ").partition("=")
        key = key.strip()
        require(not DESKTOP_ENV.search(key) and key != "DATABUDDY_SERVER", "服务端不得配置 WeLink CLI 或覆盖执行位置")
        require(sep and re.fullmatch("[A-Z][A-Z0-9_]*",key) and key not in names
                and not key.startswith(("COMPOSE_","DOCKER_","STUDIO_BRIDGE_TLS_"))
                and key not in {"FINFLOW_TASK_CLI_CONFIG","FINFLOW_TEAMOPS_CONNECTORS_FILE",
                                "FINFLOW_AUTH_SSO_FILE","FINFLOW_AUTH_SSO_IDENTITIES_FILE",
                                "FINFLOW_TEAMOPS_MAIL_POLICY","FINFLOW_COMPANY_PORTALS_FILE",
                                "FINFLOW_TEAMOPS_DEVICE_PACKAGE_PATH","OPENAI_API_KEY_FILE","DEEPSEEK_API_KEY_FILE"},
                "site.env 含重复、保留或不合法的变量。文件挂载应在 site.json 声明")
        names.add(key)
    return names


class Deployment:
    def __init__(self, site, *, replace_lock=False):
        require(site.is_dir() and not site.stat().st_mode & 0o007, "站点目录不存在或向其他用户开放")
        config = document(site_file(site,"site.json","site.json"),"site.json")
        require(version_one(config) and set(config) <= {"version","project","files","requires"},
                "无法识别站点版本或字段，禁止带错配置升级")
        self.project = config.get("project","")
        require(isinstance(self.project,str) and re.fullmatch("[a-z0-9][a-z0-9_-]*", self.project),
                "项目名缺失或无效，升级须沿用原 Compose 项目名")
        needs = config.get("requires",[])
        require(isinstance(needs,list) and all(k in CONTRACTS for k in needs),
                "当前产品不支持站点要求的接口版本，保留现有部署")
        declared = config.get("files")
        require(isinstance(declared,dict) and set(declared) <= (BINDINGS.keys() | GATEWAY_FILES.keys()),
                "files 必须仅包含受支持的挂载项")
        self.lock_path = site / "site.lock.json"
        self.expected = dict(version=1, project=self.project, requires=sorted(needs), files=sorted(declared))
        require(not self.lock_path.is_symlink(), "站点锁不可使用符号链接")
        if self.lock_path.exists() and not replace_lock:
            saved = document(self.lock_path, "site.lock.json")
            require(version_one(saved) and saved == self.expected,
                    "站点项目名、所需协议或接入项已变化。请先核对迁移，确认后用 pin --replace 更新站点锁")
        channel_digest = None
        if declared.get("devicePackages") == "desktop/current.json":
            packages, approved = active_desktop(site/"desktop")
            channel_digest = approved["sha256"]
            declared["devicePackages"] = str(packages.relative_to(site))
        files = self.files = {k: site_file(site,k,v) for k,v in declared.items()}
        env_file = site_file(site,"site.env","site.env")
        require(not env_file.stat().st_mode & 0o077, "请将 site.env 权限收紧到 0600")
        require(len(set(files.values())) == len(files) and env_file not in files.values(),
                "不同用途不得复用同一个文件")
        self.oidc_names = validate_files(files)
        self.names = env_names(env_file)
        self.env = clean_environment()
        if channel_digest:
            name = "FINFLOW_TEAMOPS_DEVICE_MANIFEST_SHA256"
            require(name not in self.names, "已使用桌面发行指针，请移除 site.env 里的旧安装包摘要")
            self.env[name] = channel_digest
        self.cmd = ["docker","compose","--project-directory",str(ROOT),"--project-name",self.project,
                    "--env-file",str(env_file),"-f",str(BASE)]
        services = {JAVA: dict(volumes=[],environment={"FINFLOW_AUTH_SSO_GUARD":"true"})}
        self.mounts = {}
        for k, path in files.items():
            if k in GATEWAY_FILES:
                self.env[GATEWAY_FILES[k]] = str(path)
                continue
            service, var, target = BINDINGS[k]
            spec = services.setdefault(service,dict(volumes=[],environment={}))
            spec["volumes"].append(dict(type="bind",source=str(path),target=target,read_only=True,
                                        bind=dict(create_host_path=False)))
            self.mounts[(service,target)] = path
            if var:
                spec["environment"][var] = target
        if "bridgeCert" in files:
            self.cmd += ["-f",str(ROOT / "docker-compose.bridge.yml")]
            self.mounts[(BRIDGE,"/etc/nginx/tls/server.crt")] = files["bridgeCert"]
            self.mounts[(BRIDGE,"/etc/nginx/tls/server.key")] = files["bridgeKey"]
        if "devicePackages" in files:
            services[JAVA]["environment"]["FINFLOW_TEAMOPS_DEVICE_MANIFEST_SHA256"] = (
                "$"+"{FINFLOW_TEAMOPS_DEVICE_MANIFEST_SHA256:?Missing approved device digest}")
        if "mail" in files:
            services[JAVA]["environment"]["FINFLOW_TEAMOPS_MAIL_REQUIRE_INTERNAL"] = "true"
        if "javaTrust" in files:
            services[JAVA]["environment"]["JAVA_TOOL_OPTIONS"] = (
                "-Djavax.net.ssl.trustStore=/opt/databuddy/trust.jks -Djavax.net.ssl.trustStoreType=JKS")
        if "workerCa" in files:
            services[WORKER]["environment"]["REQUESTS_CA_BUNDLE"] = BINDINGS["workerCa"][2]
        # Atomic replacement of a bind-mounted file does not update its open inode in a container.
        # Trigger recreation only on the services consuming that file, without exposing a secret digest.
        for service in sorted({s for s,_ in self.mounts}):
            metadata = []
            for (s,target), path in sorted(self.mounts.items()):
                if service == s:
                    stat = path.stat()
                    metadata.append((target,stat.st_dev,stat.st_ino,stat.st_mtime_ns,stat.st_ctime_ns))
            services.setdefault(service,{})["labels"] = {
                "studio.site.bind-revision":hashlib.sha256(json.dumps(metadata).encode()).hexdigest()
            }
        self.cmd += ["-f","-"]
        self.overlay = json.dumps({"services":services}).encode()

    def pin(self):
        # Store no credentials, addresses, paths, or hashes of values. Rotation is independent.
        with tempfile.NamedTemporaryFile(mode="w", dir=self.lock_path.parent, delete=False, encoding="utf-8") as tmp:
            json.dump(self.expected, tmp, indent=2)
            tmp.write("\n")
            tmp.flush()
            os.fsync(tmp.fileno())
        os.replace(tmp.name, self.lock_path)
        print("已锁定站点项目名、所需协议和接入项。密钥及内容仍可轮换。")

    def compose(self, *args, capture=True):
        result = subprocess.run(self.cmd + list(args), cwd=ROOT, env=self.env, input=self.overlay,
                                stdout=subprocess.PIPE if capture else None, stderr=subprocess.PIPE)
        # Diagnostics and config output can contain expanded credentials. Never echo either.
        require(not result.returncode, f"Compose {args[0]} 失败。请在受保护终端检查项目配置、依赖与服务状态")
        return result.stdout

    def check(self):
        require(subprocess.run([sys.executable,"-I",str(ROOT/"scripts/check_welink_boundary.py")]).returncode == 0,
                "服务端与桌面助手的执行边界检查未通过")
        config = json.loads(self.compose("config","--format","json"))
        services = config["services"]
        check_server_services(services, self.mounts)
        self.api_replicas = services[JAVA].get("deploy",{}).get("replicas",1)
        require(config["name"]==self.project, "Compose 项目名不匹配")
        for endpoint, path in self.mounts.items():
            service, target = endpoint
            binds = [b for b in services[service]["volumes"] if b["target"] == target]
            require(len(binds)==1 and binds[0]["source"]==str(path) and binds[0].get("read_only")
                    and not binds[0].get("bind",{}).get("create_host_path"), "只读挂载验证失败")
        java, worker = [services[name]["environment"] for name in (JAVA,WORKER)]
        require(java.get("FINFLOW_AUTH_SSO_GUARD")=="true", "企业账号迁移保护未启用")
        require(not self.oidc_names or java["FINFLOW_AUTH_DEFAULT_USERNAME"].lower() not in self.oidc_names,
                "引导管理员不得映射为企业账号")
        self.volume_names = {key: config["volumes"][key]["name"] for key in ("postgres-data","objects","api-data")}
        require(all(name==self.project+"_"+key for key,name in self.volume_names.items()),
                "核心卷名与原 Compose 项目不匹配")
        require(java.get("FINFLOW_AUTH_SECURE_COOKIE")=="true", "企业站点要求 HTTPS 安全 Cookie")
        for name in GENERATE:
            values = [s["environment"][name] for s in services.values() if name in s.get("environment",{})]
            if name=="DATABASE_PASSWORD":
                values = [java[name]]
            if name=="ONLYOFFICE_JWT_SECRET":
                values = [java["FINFLOW_OFFICE_JWT_SECRET"]]
            if name=="SEARXNG_SECRET" and not values:
                continue
            require(values and all(v and not v.startswith("CHANGE_ME") for v in values), f"请配置 {name}")
        require(len(java["FINFLOW_AUTH_JWT_SECRET"])>=48 and len(java["FINFLOW_AUTH_DEFAULT_PASSWORD"])>=12
                and len(java["BROWSER_AGENT_TOKEN"])>=32, "登录密码、签名密钥或浏览器服务凭据过短")
        if "devicePackages" in self.files:
            digest = hashlib.sha256((self.files["devicePackages"]/"SHA256SUMS").read_bytes()).hexdigest()
            require(java["FINFLOW_TEAMOPS_DEVICE_MANIFEST_SHA256"]==digest, "桌面程序清单与批准摘要不一致")
        if BRIDGE in services:
            ports = services[BRIDGE]["ports"]
            require(len(ports)==1 and ports[0]["host_ip"]=="127.0.0.1" and ports[0]["target"]==9443,
                    "桥接入口必须绑定回环地址")
        require(not services[JAVA].get("ports"), "禁止直接发布 Java 企业接口")
        require(java.get("BROWSER_EXECUTION_MODE") == services["browser-pool"]["environment"].get("BROWSER_EXECUTION_MODE") == "desktop",
                "企业站点的个人浏览器必须只在员工电脑执行")
        require(services["browser-pool"]["environment"].get("BROWSER_DESKTOP_GRANT_URL")
                == "http://java-api:8080/internal/desktop/browser",
                "企业站点必须经 Java 复核桌面助手授权，不可使用独立浏览器配对")
        self.check_models(java,worker,services.get("browser-agent-a",{}).get("environment",{}))
        print("PASS 站点契约、Compose 服务与只读挂载。启用项为 " + (", ".join(sorted(self.files)) or "基础服务"))
        print("尚未验证容器 UID 读取权限、业务授权和内网连通性。", flush=True)

    def check_models(self, java, worker, browser):
        approved = [java.get(key) for key in ("FINFLOW_CREW_MODEL_BASE_URL","FINFLOW_TEAMOPS_EXECUTION_MODEL_BASE_URL",
                    "FINFLOW_TEAMOPS_DECISION_MODEL_BASE_URL","FINFLOW_TEAMOPS_MEETING_MODEL_BASE_URL") if java.get(key)]
        def endpoint(service, name):
            url = service.get(name)
            require(name in self.names and secure_url(url) and urlsplit(url).hostname.rstrip(".") not in
                    {"api.openai.com","api.deepseek.com","model-gateway.example.internal"},
                    f"请在 site.env 明确配置已批准的企业 HTTPS 端点 {name}")
            return url
        if browser.get("BROWSER_MODEL_API_KEY") or browser.get("DEEPSEEK_API_KEY"):
            endpoint(browser,"BROWSER_MODEL_BASE_URL")
        configured = {}
        for name, file, model in (("OPENAI","openaiKey","OPENAI_MODEL"),
                                  ("DEEPSEEK","deepseekKey","DEEPSEEK_CHAT_MODEL")):
            raw = worker.get(name+"_API_KEY")
            require(not (raw and file in self.files), "模型密钥文件与原变量不能同时启用")
            if raw or file in self.files:
                configured[name.lower()] = endpoint(worker,name+"_BASE_URL")
                require(model in self.names and worker.get(model) and worker[model]!="REPLACE_WITH_APPROVED_MODEL",
                        f"请配置实际模型 {model}")
        meeting = java.get("FINFLOW_TEAMOPS_MEETING_MODEL_ENABLED","auto").lower()
        require(meeting in ("true","false","auto"), "会议模型开关仅支持 auto、true 和 false")
        runtime = worker.get("AGENT_RUNTIME")
        if worker.get("AGENT_ENABLED","false").lower()=="true" and runtime in {"opencode","codex-cli"}:
            url = ""
            if runtime == "opencode":
                name = worker.get("OPENCODE_MODEL","")
                require(matches(r"[a-zA-Z0-9_.:-]+/[a-zA-Z0-9_./:-]+", name) and len(name)<=160 and "://" not in name
                        and worker.get("OPENCODE_PROVIDER_CONFIG"), "请配置 OPENCODE_MODEL 和 files.opencodeProvider")
                if "opencodeProvider" in self.files:
                    provider, model = name.split("/", 1)
                    document_data = document(self.files["opencodeProvider"],"opencodeProvider")
                    try:
                        config = document_data["provider"][provider]
                        options = config["options"]
                        url = options["baseURL"]
                        item = config.get("models",{}).get(model,{})
                        require(not config.get("api") and isinstance(item,dict) and "baseURL" not in item.get("options",{})
                                and not item.get("provider",{}).get("api"), "不允许覆盖已批准的站点模型端点")
                        require(secure_url(url) and urlsplit(url).hostname.rstrip(".") not in
                                {"api.openai.com","api.deepseek.com","model-gateway.example.internal"},
                                "请配置已批准的企业 OpenCode HTTPS 端点")
                        if provider=="deepseek" and not options.get("apiKey"):
                            require(configured.get("deepseek")==url, "OpenCode 与密钥授权地址不一致")
                    except (KeyError, AttributeError, TypeError, ValueError):
                        raise Invalid("opencodeProvider 配置无效或缺少所选模型供应商") from None
            # A config already inside the Worker image is verified by Java's snapshot guard at runtime.
            if runtime == "codex-cli" or "opencodeProvider" in self.files:
                require(all(pin==url for pin in approved), "Java 与工作台的模型授权地址不一致")
            return
        if configured or approved:
            selected = worker.get("FIXED_MODEL_PROVIDER")
            require(selected in configured, "请选择已配置的固定推理服务 FIXED_MODEL_PROVIDER")
            require(all(url==configured[selected] for url in approved), "Java 与 Worker 的模型授权地址不一致")
        if meeting=="true":
            require(java.get("FINFLOW_TEAMOPS_MEETING_MODEL_BASE_URL"), "启用会议模型时须配置授权地址")

    def docker(self, *args):
        return subprocess.run(["docker", *args], env=self.env, capture_output=True,
                              text=True, check=True).stdout.strip()

    def select_engine(self):
        # Never silently fall back from the operator's explicit deployment target.
        context, host = os.environ.get("DOCKER_CONTEXT"), os.environ.get("DOCKER_HOST")
        require(not (context and host), "Docker 目标不明确，不能同时指定 Context 和 Host")
        if not host:
            host = self.docker("context","inspect","--format","{{.Endpoints.docker.Host}}",
                               *([context] if context else []))
        require(host.startswith("unix:///") and Path(host[7:]).is_socket(),
                "站点文件只支持本机 Docker Unix 套接字，拒绝切换到其他部署目标")
        self.env["DOCKER_HOST"] = host

    def live_check(self):
        self.select_engine()
        fresh = self.lock_path.with_name("site.fresh")
        require(not fresh.is_symlink(), "全新部署标记异常")
        project = "label=com.docker.compose.project="+self.project
        volumes = set(self.docker("volume","ls","--format","{{.Name}}").splitlines())
        if fresh.exists():
            require(fresh.read_text(encoding="ascii").strip()==self.project
                    and not self.docker("ps","-aq","--filter",project)
                    and not self.docker("volume","ls","-q","--filter",project)
                    and volumes.isdisjoint(self.volume_names.values()),
                    "全新站点与已有部署冲突。请核实项目、数据卷和首次启动结果")
        else:
            for key,name in self.volume_names.items():
                require(name in volumes, f"缺少原有 {key} 卷，拒绝新建空库或空存储")
                labels = self.docker("volume","inspect","--format",
                    '{{index .Labels "com.docker.compose.project"}}/{{index .Labels "com.docker.compose.volume"}}',name)
                require(labels==self.project+"/"+key, f"{key} 卷未归属原 Compose 项目")
        def containers(service, all_states):
            return self.docker("ps","-aq" if all_states else "-q","--filter",project,
                               "--filter","label=com.docker.compose.service="+service).splitlines()
        require("bridgeCert" in self.files or not containers(BRIDGE,False), "请先停用旧站点的桥接网关再移除配置")
        for cid in containers(JAVA, True):
            targets = self.docker("inspect","--format","{{range .Mounts}}{{println .Destination}}{{end}}",cid).splitlines()
            for name,(service,_,target) in BINDINGS.items():
                require(service!=JAVA or target not in targets or name in self.files,
                        f"原 Java 服务已挂载 {name}，请先核对计划移除的接入项")
        print("PASS 本机 Docker 与全新项目检查" if fresh.exists() else "PASS 本机 Docker、原项目和核心数据卷归属")

    def label_builds(self, revision):
        # Stamp the built images themselves. A container label on an old image could hide a failed upgrade.
        overlay = json.loads(self.overlay)
        services = overlay["services"]
        for name in BUILT_SERVICES:
            services.setdefault(name, {})["build"] = {"labels": {REVISION_LABEL: revision}}
        if "bridgeCert" in self.files:
            # Stock nginx consumes the checkout's bridge.conf via a bind mount.
            services[BRIDGE]["labels"][REVISION_LABEL] = revision
        self.overlay = json.dumps(overlay).encode()

    def running_stamp(self, revision, replicas):
        """Verify each replica, returning an opaque identity even across rebuilds at the same SHA."""
        if type(replicas) is not int or replicas < 1:
            return ""
        expected = dict.fromkeys(BUILT_SERVICES, 1)
        expected[JAVA] = replicas
        if "bridgeCert" in self.files:
            expected[BRIDGE] = 1
        ids = self.docker("ps", "-q", "--no-trunc", "--filter",
                          "label=com.docker.compose.project="+self.project).splitlines()
        if not ids or len(set(ids)) != len(ids) or not all(matches("[0-9a-f]{64}", cid) for cid in ids):
            return ""
        # Health is absent (not null) for the frontend. Direct .State.Health
        # fails on recent Docker engines. Only inspect the required metadata.
        fields = ('{{.Id}}|{{index .Config.Labels "com.docker.compose.service"}}|{{.Image}}|'
                  '{{.State.Status}}|{{with index .State "Health"}}{{.Status}}{{end}}|'
                  '{{index .Config.Labels "'+REVISION_LABEL+'"}}')
        rows = self.docker("inspect", "--type", "container", "--format", fields, *ids).splitlines()
        images, running, pending = {}, [], set(ids)
        for row in rows:
            cid, name, image, state, health, label = row.split("|")
            pending.remove(cid)
            if name not in expected:
                if name in (BRIDGE, "browser-agent-a", "browser-agent-b"):
                    return ""
                continue
            if (state != "running" or health != ("" if name == "frontend" else "healthy")
                    or not matches("sha256:[0-9a-f]{64}", image)
                    or label != revision or images.setdefault(name, image) != image):
                return ""
            expected[name] -= 1
            running.append((name, cid, image))
        if pending or any(expected.values()):
            return ""
        # Verify the immutable image label as well as the inherited container label.
        labels = self.docker("image", "inspect", "--format", '{{index .Config.Labels "'+REVISION_LABEL+'"}}',
                             *(images[name] for name in BUILT_SERVICES)).splitlines()
        if labels != [revision] * len(BUILT_SERVICES):
            return ""
        return hashlib.sha256(json.dumps(sorted(running)).encode()).hexdigest()

    def acceptance(self, action, rollout, *args):
        command = [sys.executable, "-I", str(ROOT/"scripts/acceptance.py"), action, "--site",
                   str(self.lock_path.parent), "--source", "compose", "--rollout", rollout, *args]
        result = subprocess.run(command, cwd=ROOT, env=clean_environment() | {"DOCKER_HOST": self.env["DOCKER_HOST"]})
        require(not result.returncode, "未能暂停沿用原验收结果，尚未开始部署" if action == "invalidate" else
                "服务已启动，但部署记录未确认。请核对实际版本并执行完整回归")

    def deploy(self):
        require(self.lock_path.is_file(), "部署前请核实站点接入项并执行 pin")
        self.live_check()
        revision, clean = build_revision()
        self.label_builds(revision if clean else "unverified")
        rollout = secrets.token_hex(12)
        # A failed or interrupted 'up' can leave a mixture of old and new containers.
        self.acceptance("invalidate", rollout)
        self.compose("up","-d","--build","--wait")
        self.lock_path.with_name("site.fresh").unlink(missing_ok=True)
        print("PASS Compose 服务已启动并通过健康检查。请继续执行企业业务验收。", flush=True)
        if not revision:
            print("无法核实构建来源，部署版本未知。请核对实际版本并执行完整回归。")
            return
        verified = (clean and build_revision() == (revision, True)
                    and runtime_stamp(self.lock_path.parent, revision))
        self.acceptance("deployed", rollout, "--revision", revision, *([] if verified else ["--uncertain"]))


def runtime_stamp(site, revision):
    """Return an empty string when the local Compose deployment cannot be verified."""
    if not matches("[0-9a-f]{40}", revision):
        return ""
    try:
        deployment = Deployment(external(Path(site)))
        if not deployment.lock_path.is_file():
            return ""
        deployment.select_engine()
        services = json.loads(deployment.compose("config", "--format", "json"))["services"]
        replicas = services[JAVA].get("deploy", {}).get("replicas", 1)
        return deployment.running_stamp(revision, replicas)
    except (Invalid, OSError, ValueError, KeyError, TypeError, AttributeError, RuntimeError, subprocess.SubprocessError):
        return ""


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("contracts", help="List supported contracts offline")
    for name in ("init","stage","check","pin","deploy","status"):
        command = commands.add_parser(name)
        command.add_argument("--site",type=Path,required=True)
        if name == "init":
            command.add_argument("--project", required=True, help="Existing Compose project name or new installation name")
            source = command.add_mutually_exclusive_group(required=True)
            source.add_argument("--from-env", type=Path, help="Copy the existing deployment env file without printing it")
            source.add_argument("--new", action="store_true", help="Generate independent bootstrap credentials for a new site only")
        if name == "check":
            command.add_argument("--live", action="store_true", help="Verify the local Docker project and data volumes")
        if name == "pin":
            command.add_argument("--replace", action="store_true", help="Accept an intentional site capability change")
        if name == "stage":
            command.add_argument("--revision", required=True)
            command.add_argument("--destination", required=True,type=Path)
    args = parser.parse_args()
    if args.action == "contracts":
        print(json.dumps(dict(contracts=CONTRACTS,files=sorted(BINDINGS.keys() | GATEWAY_FILES.keys()))))
        return
    site = external(args.site)
    if args.action == "init":
        initialize(site,args)
    elif args.action == "stage":
        stage(site,args)
    else:
        deployment = Deployment(site, replace_lock=args.action=="pin" and args.replace)
        if args.action == "status":
            deployment.select_engine()
            deployment.compose("ps","--format","table {{.Service}}\t{{.State}}\t{{.Status}}", capture=False)
        else:
            deployment.check()
            if args.action == "check" and args.live:
                deployment.live_check()
            elif args.action == "pin":
                deployment.pin()
            elif args.action == "deploy":
                deployment.deploy()


if __name__=="__main__":
    try:
        main()
    except Invalid as exc:
        sys.exit("FAIL " + str(exc))
    except (OSError, ValueError, KeyError, TypeError, RuntimeError, subprocess.SubprocessError):
        sys.exit("FAIL 无法验证文件、证书、Git 或 Docker Compose。详细诊断已隐藏，请在受保护终端复核。")
