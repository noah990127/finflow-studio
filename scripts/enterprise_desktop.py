#!/usr/bin/env python3
"""Build, sign and promote the Windows x64 installer from an external desktop-release/v1 profile."""
import argparse
import contextlib
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import ssl
import struct
import subprocess
import sys
import tempfile
import time
from types import SimpleNamespace
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
SITE = runpy.run_path(str(ROOT/"scripts/studio_site.py"))
BUILD = runpy.run_path(str(ROOT/"scripts/package-windows-desktop.py"))
require, Invalid, document = SITE["require"], SITE["Invalid"], SITE["document"]
sha = BUILD["sha"]
NAME = BUILD["NAME"]
PROTOCOL = "desktop-release/v1"


def digest(data):
    return hashlib.sha256(data).hexdigest()


def canonical(obj):
    return (json.dumps(obj, sort_keys=True, separators=(",", ":"))+"\n").encode("ascii")


def outside(value):
    require(isinstance(value, str) and Path(value).is_absolute(), "请使用仓外绝对路径")
    path = Path(value)
    require(not path.is_symlink() and path.resolve() == path and not path.is_relative_to(ROOT)
            and not ROOT.is_relative_to(path), "路径不能是链接、产品目录或其祖先")
    return path


def tool(value):
    path = outside(value)
    require(path.is_file() and os.access(path, os.X_OK) and path.suffix.lower() not in (".cmd", ".bat"),
            "企业签名、验收及发布程序需使用独立的可执行文件")
    return path


def invoke(program, action, *params):
    # The enterprise tool obtains its own key/CI identity from the OS. Never
    # forward site.env, registry tokens, or the parent's arbitrary variables.
    allowed = {"PATH","HOME","SYSTEMROOT","WINDIR","USERPROFILE","APPDATA","LOCALAPPDATA",
               "XDG_CONFIG_HOME","XDG_RUNTIME_DIR","TEMP","TMP","TMPDIR","LANG"}
    env = {k:v for k,v in os.environ.items() if k.upper() in allowed}
    try:
        subprocess.run([str(program), action, *map(str,params)], check=True, cwd=program.parent, env=env,
                       timeout=300 if action=="verify-v1" else 3600, stdin=subprocess.DEVNULL,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    except (OSError, subprocess.SubprocessError):
        raise Invalid(f"企业程序 {action} 未通过，请检查内网受保护的审计记录") from None


def validate_ca(data):
    require(len(data)<=1<<20 and re.fullmatch(
        rb"(?:-----BEGIN CERTIFICATE-----\r?\n[A-Za-z0-9+/=\r\n]+-----END CERTIFICATE-----\s*)+", data),
        "root.pem 只允许公开 CA 证书")
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    existing = context.cert_store_stats()["x509_ca"]
    context.load_verify_locations(cadata=data.decode("ascii"))
    require(context.cert_store_stats()["x509_ca"] - existing == data.count(b"-----BEGIN CERTIFICATE-----"),
            "证书链包含非 CA 证书或重复项")


def profile(path):
    path = outside(str(path))
    spec = document(path, "release.json")
    required = {"schema","studio","protocol","inputs","aliases","signer","cache","channel"}
    require(required <= spec.keys() <= required|{"acceptance","publisher"} and
            spec["schema"] == PROTOCOL and spec["protocol"] == "welink-cli/v1",
            "不支持的企业发行配置、字段或适配器协议")
    origin = spec["studio"]
    require(isinstance(origin,str) and re.fullmatch(r"https://[a-zA-Z0-9.-]+(?::[0-9]{1,5})?",origin)
            and urlsplit(origin).port != 0, "studio 需要 HTTPS 根地址")
    aliases = spec["aliases"]
    require(isinstance(aliases,list) and len(aliases)<=20 and
            all(isinstance(a,str) and re.fullmatch(r"[A-Za-z0-9_-]{1,40}",a) for a in aliases)
            and len(set(aliases))==len(aliases), "仅允许无重复的目标别名")
    inputs = spec["inputs"]
    require(isinstance(inputs,dict) and {"adapter.exe"} <= inputs.keys() <= {"adapter.exe","welink.exe","root.pem"}
            and all(isinstance(v,str) and re.fullmatch("[a-f0-9]{64}",v) for v in inputs.values()),
            "需要批准的 adapter.exe 和逐文件 SHA-256")
    cache, channel = outside(spec["cache"]), SITE["external"](outside(spec["channel"]))
    desktop = path.parent/"desktop"
    for left,right in ((cache,channel),(desktop,channel),(desktop,cache)):
        require(not left.is_relative_to(right) and not right.is_relative_to(left), "桌面输入、缓存和发布目录必须分开")
    require(not path.is_relative_to(channel), "发行配置应独立于发布目录")
    tools = {k:tool(spec[k]) for k in ("signer","acceptance","publisher") if k in spec}
    require(all(not t.is_relative_to(channel) and not t.is_relative_to(desktop) for t in tools.values()),
            "私有工具不可放在桌面输入或发布目录中")
    policy = canonical(dict(protocol=spec["protocol"], aliases=sorted(aliases), files=inputs))
    return SimpleNamespace(desktop=desktop, studio=origin, inputs=inputs, policy=policy, cache=cache,
                           channel=channel, signer=tools["signer"], acceptance=tools.get("acceptance"),
                           publisher=tools.get("publisher"))


def snapshot(p):
    require(not p.desktop.is_symlink() and p.desktop.is_dir() and
            {x.name for x in p.desktop.iterdir()}==set(p.inputs), "desktop/ 只能存放清单列出的文件")
    payload = {"policy.json":p.policy}
    for name,expected in p.inputs.items():
        file = p.desktop/name
        require(not file.is_symlink() and file.is_file() and file.stat().st_nlink==1
                and 0<file.stat().st_size<=96*1024**2, "企业组件路径、类型或大小错误")
        data = file.read_bytes()
        require(digest(data)==expected, f"{name} 与批准摘要不符")
        if name=="root.pem":
            validate_ca(data)
        else:
            offset = int.from_bytes(data[60:64],"little")
            require(data[:2]==b"MZ" and offset>=64 and data[offset:offset+6]==b"PE\0\0\x64\x86"
                    and len(data)>offset+24 and not struct.unpack_from("<H",data,offset+22)[0]&0x2000,
                    "需要 Windows x64 原生 EXE")
            invoke(p.signer,"verify-v1",file)
            require(not file.is_symlink() and sha(file)==expected, "验签期间输入已变化")
        payload[name] = data
    return payload


def source():
    def git(*args):
        return subprocess.check_output(["git",*args], cwd=ROOT, text=True, stderr=subprocess.DEVNULL).strip()
    require(not git("status","--porcelain","--untracked-files=normal"), "请在获准提交的干净工作树发行")
    return git("rev-parse","HEAD")


def guard():
    subprocess.run([sys.executable,"-I",str(ROOT/"scripts/check_welink_boundary.py")],check=True,cwd=ROOT)


def build(p, version, revision, payload, work):
    # Product version labels may be commit hashes. Only compare signed build order
    # within the same consent scope. File rotations do not expand that scope.
    policy = json.loads(p.policy)
    scope = digest(canonical([p.studio, policy["protocol"], sorted(policy["aliases"])]))
    # Keep the signed update channel recognized by installed standard clients.
    args = SimpleNamespace(update_stamp=f"db1-{scope}-{time.time_ns()}-full", cache=p.cache, offline=True,
                           studio=p.studio, version=version, windows_signer=p.signer)
    packages = work/"packages"
    packages.mkdir()
    os.environ["GOPROXY"]="off"
    with tempfile.TemporaryDirectory(dir=packages) as stage:
        BUILD["build"](Path(stage),args,enterprise=payload)
    require(source()==revision, "构建过程中产品工作树已变化，拒绝发布")
    sums = packages/"SHA256SUMS"
    sums.write_bytes(f"{sha(packages/NAME)}  {NAME}\n".encode("ascii"))
    SITE["check_packages"](packages)
    # Docker mounts just this leaf, read-only, for the unprivileged API UID.
    # Its parents stay private, including the release receipt and pointer.
    if os.name == "posix":
        for item in packages.iterdir():
            item.chmod(0o644)
        packages.chmod(0o755)
    receipt = dict(schema=PROTOCOL, version=version, revision=revision, studio=digest(p.studio.encode()),
                   policy=digest(p.policy), sha256=sha(sums))
    (work/"receipt.json").write_bytes(canonical(receipt))
    return receipt


def release(p, version, expected=None):
    require(isinstance(version,str) and re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._+-]{0,63}",version),
            "发行版本无效")
    path = p.channel/"releases"/version
    require(path.resolve()==path and not (path/"packages").is_symlink() and
            not (path/"receipt.json").is_symlink(), "发布目录不能是链接")
    if not path.exists():
        return path,None
    receipt = document(path/"receipt.json","receipt.json")
    packages = path/"packages"
    sums = packages/"SHA256SUMS"
    require(not sums.is_symlink() and sums.is_file() and sums.stat().st_size<=2048, "发行清单异常")
    require(receipt.get("schema")==PROTOCOL and receipt.get("version")==version and
            receipt.get("studio")==digest(p.studio.encode()) and
            receipt.get("sha256")==sha(packages/"SHA256SUMS") and
            (expected is None or receipt["sha256"]==expected), "发行记录与站点或清单不符")
    require({f.name for f in packages.iterdir()}=={NAME,"SHA256SUMS"},
            "企业发行目录只允许 Windows x64 标准版和清单，请使用独立版本目录重新发行")
    SITE["check_packages"](packages)
    return path, receipt


def prepare(p, version):
    revision = source()
    payload = snapshot(p)
    version = version or revision[:12]+"-"+digest(p.policy)[:12]
    path,receipt = release(p,version)
    if receipt is not None:
        require(receipt["revision"]==revision and receipt["policy"]==digest(p.policy),
                "版本已被不同的代码或私有组件使用，请指定新版本")
        print("复用已核对的标准版发行包",version)
        return version
    with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
        work = Path(tmp)
        build(p,version,revision,payload,work)
        work.rename(path)
    return version

@contextlib.contextmanager
def exclusive(channel):
    channel.mkdir(mode=0o700, parents=True, exist_ok=True)
    require(channel.is_dir() and (os.name=="nt" or not channel.stat().st_mode & 0o077),
            "请仅授予发布账号读写发行目录的权限")
    lock = channel/".publishing"
    try:
        lock.mkdir(mode=0o700)
    except FileExistsError:
        raise Invalid("已有发行任务，异常中断后请先核对运行记录和当前指针") from None
    try:
        releases = channel/"releases"
        require(not releases.is_symlink(), "版本目录不可为链接")
        releases.mkdir(mode=0o700, exist_ok=True)
        yield
    finally:
        lock.rmdir()


def switch(channel, record):
    pointer = channel/"current.json"
    with tempfile.NamedTemporaryFile(dir=channel, delete=False) as f:
        f.write(canonical(record))
        f.flush()
        os.fsync(f.fileno())
    os.replace(f.name,pointer)


def site_deployment(channel):
    site = channel.parent
    require(channel.name=="desktop" and not (site/"site.fresh").exists()
            and (site/"site.lock.json").is_file() and
            document(site/"site.json","site.json")["files"].get("devicePackages")=="desktop/current.json",
            "请先在已锁定的站点接入 desktop/current.json，或配置仓外发布程序")
    deployment = SITE["Deployment"](site)
    deployment.check()
    deployment.live_check()
    return deployment


def verify_live(d, checksum):
    # Compare the actual running replicas with the intended package digest.
    # Docker's format expression emits only the digest, never other credentials.
    containers = d.compose("ps","-q",SITE["JAVA"]).decode().splitlines()
    require(containers and len(containers)==d.api_replicas, "Java 实例数与站点配置不一致")
    for cid in containers:
        actual = d.docker("inspect","--format",
            '{{.State.Health.Status}} {{range .Config.Env}}{{if eq (index (split . "=") 0) "FINFLOW_TEAMOPS_DEVICE_MANIFEST_SHA256"}}{{.}}{{end}}{{end}}',cid)
        require(actual.strip()=="healthy FINFLOW_TEAMOPS_DEVICE_MANIFEST_SHA256="+checksum,
                "Java 实例未加载预期清单或尚未就绪")


def refresh(p, packages, checksum):
    if p.publisher:
        invoke(p.publisher,"activate-v1",packages,checksum)
        invoke(p.publisher,"health-v1",packages,checksum)
    else:
        d = site_deployment(p.channel)
        require(d.files["devicePackages"]==packages,"站点指向其他安装包")
        d.compose("up","-d","--no-build","--pull","never","--no-deps","--wait","--wait-timeout","180",SITE["JAVA"])
        verify_live(d,checksum)


def candidate(p, version, expected=None):
    path,receipt = release(p,version,expected)
    require(receipt is not None, "未找到指定发行包")
    packages = path/"packages"
    invoke(p.signer,"verify-v1",packages/NAME)
    SITE["check_packages"](packages)
    require(sha(packages/"SHA256SUMS")==receipt["sha256"], "验签期间发行包发生变化")
    return packages,receipt


def promote(p, action, version):
    pointer = p.channel/"current.json"
    old = None
    if pointer.exists() or pointer.is_symlink():
        _,old = SITE["active_desktop"](p.channel)
    if action=="bootstrap":
        require(old is None and not p.publisher, "bootstrap 仅供首次接入本机站点")
    elif old is None:
        require(p.publisher and action!="rollback", "首次请先 bootstrap 并完成站点接入")
    if action=="rollback":
        previous = old["previous"]
        require(isinstance(previous,dict) and set(previous)=={"release","sha256"} and
                SITE["matches"]("[a-f0-9]{64}",previous["sha256"]), "无可用的上一版")
        version = previous["release"]
        packages,receipt = candidate(p,version,previous["sha256"])
    else:
        packages,receipt = candidate(p,version)
        require(receipt["policy"]==digest(p.policy), "候选包与当前私有组件不匹配")
    checksum = receipt["sha256"]
    if old and old["release"]==version:
        require(checksum==old["sha256"], "同一版本的摘要不一致")
        if p.publisher:
            invoke(p.publisher,"health-v1",packages,checksum)
        else:
            verify_live(site_deployment(p.channel),checksum)
        print("当前已是该版本",version)
        return
    if p.acceptance:
        invoke(p.acceptance,"accept-v1",packages,checksum)
        packages,receipt = candidate(p,version,checksum)
    prior = None
    if old:
        prior = {k:old[k] for k in ("release","sha256")}
        backup,_ = candidate(p,old["release"],old["sha256"])
        if not p.publisher:
            site_deployment(p.channel)
    current = dict(version=1,release=version,sha256=checksum,previous=prior)
    switch(p.channel,current)
    if action=="bootstrap":
        print("已初始化站点发行指针，尚未启动服务",version)
        return
    try:
        refresh(p,packages,checksum)
    except (Exception, KeyboardInterrupt) as exc:
        if old is None:
            pointer.unlink()
            raise Invalid("首次发布失败。请核对仓外发布端的实际状态") from exc
        switch(p.channel,old)
        try:
            refresh(p,backup,old["sha256"])
        except (Exception, KeyboardInterrupt) as revert:
            raise Invalid("已恢复旧指针，旧服务健康检查未通过，请立即核对站点") from revert
        raise Invalid("发布未通过，已恢复上一版并通过健康检查") from exc
    print("PASS 已发布 Windows x64 标准版",version,checksum)


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["check","build","bootstrap","publish","activate","rollback","status"])
    parser.add_argument("--profile",required=True,type=Path)
    parser.add_argument("--version")
    args = parser.parse_args()
    p = profile(args.profile)
    version = args.version
    if args.action in ("activate","bootstrap") and not version:
        parser.error("指定 --version 选择已构建的版本")
    if args.action=="status":
        _,active = SITE["active_desktop"](p.channel)
        candidate(p,active["release"],active["sha256"])
        print(json.dumps(active))
        return
    guard()
    if args.action=="check":
        snapshot(p)
        for asset in BUILD["ASSETS"]:
            BUILD["asset"](p.cache,asset,True)
        print("PASS 企业组件、签名及基础运行环境来源检查")
        return
    with exclusive(p.channel):
        if args.action in ("build","publish"):
            version = prepare(p,version)
            print("Windows x64 标准版构建完成",version,flush=True)
            if args.action=="build":
                return
        promote(p,args.action,version)


if __name__=="__main__":
    try:
        main()
    except Invalid as error:
        sys.exit("FAIL "+str(error))
    except (OSError,ValueError,TypeError,KeyError,subprocess.SubprocessError):
        sys.exit("FAIL 请核对发行输入、工具链、缓存、目录权限及受保护的构建日志")
