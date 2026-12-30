#!/usr/bin/env python3
"""Per-site incremental business acceptance. Python 3.11+, no third-party dependencies."""
from __future__ import annotations

import argparse
from contextlib import closing
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import acceptance_plan as planner
from acceptance_impact import CASES
from studio_site import Invalid, build_revision, document, external, require, runtime_stamp, site_file

REFERENCE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{2,79}")


def reference(value):
    require(isinstance(value, str) and REFERENCE.fullmatch(value) and
            value.lower() not in {"todo", "pass", "fail", "none", "unknown", "blocked", "test", "pending"}
            and not value.lower().startswith(("ghp_", "github_pat_", "sk-")),
            "需要脱敏的内部证据编号，只可含字母、数字、下划线、点和短横线，共 3 至 80 位")
    return value


def now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def fingerprint(site):
    """Include configuration and mounted adapters in one private digest, never in the report."""
    digest = hashlib.sha256(os.fsencode(site))
    paths = {site / name for name in ("site.json", "site.env", "site.lock.json", "acceptance-context.json")}
    require(all(p.resolve().is_relative_to(site) for p in paths), "配置不可指向站点外")
    if (site / "site.json").exists():
        declared = document(site / "site.json", "site.json").get("files", {})
        require(isinstance(declared, dict), "站点挂载项无效")
        for key, value in declared.items():
            if key == "devicePackages" and value == "desktop/current.json":
                paths.add(site / value)
                from studio_site import active_desktop
                folder, _ = active_desktop(site / "desktop")
                paths.add(folder / "SHA256SUMS")
            else:
                path = site_file(site, key, value)
                paths.add(path / "SHA256SUMS" if path.is_dir() else path)
    for path in sorted(paths):
        require(path.resolve().is_relative_to(site) and (not path.is_symlink() or path.is_file()), "站点配置链接无效")
        digest.update(os.fsencode(path.relative_to(site)) + b"\0")
        if path.exists():
            require(path.is_file(), "站点配置不是普通文件")
            with path.open("rb") as handle:
                digest.update(hashlib.file_digest(handle, "sha256").digest())
        else:
            digest.update(b"missing")
    return digest.hexdigest()


def encode(obj):
    return json.dumps(obj, ensure_ascii=False, indent=2) + "\n"


def write(path, content):
    with tempfile.NamedTemporaryFile(dir=path.parent, mode="w", encoding="utf-8", delete=False) as handle:
        tmp = Path(handle.name)
        handle.write(content)
        handle.flush()
        os.fsync(handle.fileno())
    try:
        tmp.replace(path)
    finally:
        tmp.unlink(missing_ok=True)


def suspend(folder, reasons):
    write(folder / "active.json", encode(dict(active=False, passed=False, blocked=reasons)))
    write(folder / "active.md", "# 暂停验收\n\n" + " / ".join(reasons) + "。请重新核实运行版本。\n")


def publish(folder, out):
    if out.get("results"):
        path = folder / out["results"]
        require(not path.is_symlink(), "结果单不可使用符号链接")
        # Reopening the plan must not overwrite the agent's unsaved work.
        if not path.exists():
            form = {key: out[key] for key in ("run", "revision", "version")}
            form["cases"] = {key: dict(status="", evidence="") for key in out["required"]}
            write(path, encode(form))
    label = "active" if out["active"] else "plan"
    write(folder / (label + ".json"), encode(out))
    write(folder / (label + ".md"), planner.markdown(out))


def read_current(db):
    row = db.execute("SELECT seq, payload FROM events ORDER BY seq DESC LIMIT 1").fetchone()
    return (row[0], json.loads(row[1])) if row else (0, {})


def save(db, kind, snapshot):
    return db.execute("INSERT INTO events(at,kind,payload) VALUES(?,?,?)",
                      (now(), kind, json.dumps(snapshot, ensure_ascii=False))).lastrowid


def drift(site, state, context, evidence):
    if not state:
        return ["本站尚未登记实际部署"]
    if state.get("paused"):
        return ["部署尚未完成或版本不可信，禁止复用先前的通过记录"]
    if state["context"] != context:
        return ["站点路径、配置或适配版本变化，需重新确认部署"]
    if state["source"] == "compose":
        if not state.get("stamp") or runtime_stamp(site, state["revision"]) != state["stamp"]:
            return ["无法核实运行副本，或容器与已记录部署不符"]
    elif not evidence or evidence != state["stamp"]:
        return ["请通过 STUDIO_DEPLOYMENT_ID 提供平台当前实际发布编号，核对全部副本"]
    return []


def rollout(args):
    if args.source == "compose":
        require(args.rollout and re.fullmatch("[0-9a-f]{24}", args.rollout), "缺少部署批次")
        return args.rollout
    return reference(args.evidence)


def start(site, folder, db, args, state, context):
    token = rollout(args)
    db.execute("CREATE TABLE IF NOT EXISTS rollouts (token TEXT PRIMARY KEY)")
    if not db.execute("INSERT OR IGNORE INTO rollouts VALUES(?)", (token,)).rowcount:
        raise Invalid("部署批次已使用，请核对历史并使用平台的新发布编号")
    if state.get("source") == "external" and state.get("stamp") != os.getenv("STUDIO_DEPLOYMENT_ID"):
        state["interrupted"] = True
    if state.get("paused") or (state and state.get("source") != args.source):
        state["interrupted"] = True
    if state and state.get("source") == "compose" and not state.get("paused"):
        # Check the *old* runtime before replacing it. A missed rollout cannot inherit old PASSes.
        if not state.get("stamp") or runtime_stamp(site, state["revision"]) != state["stamp"]:
            state["interrupted"] = True
    state["paused"] = dict(token=token, source=args.source, context=context)
    save(db, "invalidate", state)
    suspend(folder, ["部署中或版本待核实"])
    return {"active": False, "message": "已暂停旧版本验收，等待部署回执。"}


def finish(site, db, args, state, context):
    token = rollout(args)
    require(args.revision != "HEAD", "需要实际构建的完整提交 SHA")
    target = planner.revision(args.revision)
    pending = state.get("paused")
    if not pending and state.get("token") == token:
        require(state["revision"] == target and state["source"] == args.source
                and not args.uncertain and not drift(site, state, context, args.evidence),
                "同一部署批次不能对应不同构建或环境")
        return read_current(db)
    require(pending and pending["token"] == token and pending["source"] == args.source,
            "部署回执无效或已被较新的部署取代，请先登记部署开始")
    require(pending["context"] == context, "部署期间配置变化，请重新核对并部署")
    stamp = runtime_stamp(site, target) if args.source == "compose" and not args.uncertain else token
    if args.uncertain or not stamp:
        state["interrupted"] = True
        state["paused"]["uncertain"] = target
        return save(db, "uncertain", state), state
    require(not pending.get("uncertain"), "不可信的部署批次不能直接转为通过，请重新部署")
    warnings = []
    if state.get("context") and state["context"] != context:
        warnings.append("站点配置或外部适配版本变化")
    if state.get("interrupted"):
        warnings.append("上次部署中断、运行版本不明或部署方式切换")
    new = planner.plan(state, target, warnings)
    new.update(run=secrets.token_hex(12), token=token, source=args.source, stamp=stamp,
               context=context, deployed_at=now())
    return save(db, "deployed", new), new


def record(folder, args, state, seq):
    form = args.file or folder / f"results-{state['run']}-{seq}.json"
    require(not form.is_symlink() and form.is_file(), "请使用当前部署的有效结果单")
    data = document(form, "验收结果")
    require(set(data) == {"run", "revision", "version", "cases"} and
            data["run"] == state["run"] and data["revision"] == state["revision"] and
            type(data["version"]) is int and data["version"] == seq,
            "结果单已过期、来自其他站点或对应不同部署，请刷新 status 后再合并未提交的证据")
    require(isinstance(data["cases"], dict), "结果应按场景编号提交")
    count = 0
    for key, row in data["cases"].items():
        require(key in CASES and isinstance(row, dict) and set(row) == {"status", "evidence"},
                "场景编号或证据字段不正确")
        if row == {"status": "", "evidence": ""}:
            continue
        old = state["cases"][key]
        require(old["status"] != "PASS", "已通过项需先 reopen 再补充证据")
        require(row["status"] in ("PASS", "FAIL", "BLOCKED"), "仅接受 PASS、FAIL、BLOCKED，未测留空")
        old.update(status=row["status"], evidence=reference(row["evidence"]), tested=state["revision"],
                   at=now(), reused=False)
        count += 1
    require(count, "没有新的实测结果，空白不能算通过")
    if all(c["status"] == "PASS" for c in state["cases"].values()):
        state["accepted"] = state["revision"]


def reopen(args, state):
    ids = set(args.cases.split(","))
    require(ids <= CASES.keys(), "只能追加已定义的验收编号")
    linked = planner.downstream(ids)
    for key in ids | linked.keys():
        row = state["cases"][key]
        reason = linked.get(key, "主动补验") + " " + reference(args.issue)
        if reason not in row["reasons"]:
            row["reasons"].append(reason)
        if row["status"] == "PASS":
            state["cases"][key] = dict(status="PENDING", reused=False, reasons=row["reasons"])
    if state.get("accepted") == state["revision"]:
        state["accepted"] = None


def run(args, site, folder, db):
    db.execute("BEGIN IMMEDIATE")
    db.execute("""CREATE TABLE IF NOT EXISTS events (
                  seq INTEGER PRIMARY KEY, at TEXT NOT NULL, kind TEXT NOT NULL, payload TEXT NOT NULL)""")
    seq, state = read_current(db)
    cmd = args.action
    if cmd == "history":
        events = []
        for i, at, kind, raw in db.execute("SELECT seq,at,kind,payload FROM events ORDER BY seq DESC LIMIT ?",
                                           (args.limit,)):
            item = json.loads(raw)
            events.append(dict(version=i, at=at, action=kind, revision=item.get("revision"),
                               accepted=item.get("accepted"), paused=bool(item.get("paused")),
                               cases={k: {f: c.get(f) for f in ("status", "evidence", "tested", "reused")}
                                      for k, c in item.get("cases", {}).items()}))
        return dict(events=events)
    context = fingerprint(site)
    if cmd == "invalidate":
        return start(site, folder, db, args, state, context)
    if cmd == "deployed":
        seq, state = finish(site, db, args, state, context)
        if state.get("paused"):
            return dict(message="部署版本未能确认，已停用旧结果。请用干净的可追溯构建重新部署。", active=False)
    blocked = drift(site, state, context, args.evidence)
    if blocked:
        suspend(folder, blocked)
    deployed = state.get("revision") if not blocked else None
    target = planner.revision(args.revision or "HEAD") if cmd == "plan" else state.get("revision")
    if cmd in ("record", "reopen", "verify"):
        require(not blocked, " / ".join(blocked))
        require(build_revision() == (deployed, True),
                "工作树有未归档改动或提交与部署不一致，请在实际部署的干净版本执行")
    if cmd in ("record", "reopen"):
        if cmd == "record":
            record(folder, args, state, seq)
        else:
            reopen(args, state)
        changed = drift(site, state, fingerprint(site), args.evidence)
        if changed:
            suspend(folder, changed)
            raise Invalid("记录期间部署或环境已变化")
        seq = save(db, cmd, state)
    active = bool(deployed and target == deployed)
    if not active:
        target = target or planner.revision("HEAD")
        state = planner.plan(state, target, list(blocked) if state else [])
    out = planner.report(state, seq, active, deployed, blocked)
    publish(folder, out)
    return out


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    for cmd in ("plan", "status", "invalidate", "deployed", "record", "reopen", "verify", "history"):
        sub = actions.add_parser(cmd)
        sub.add_argument("--site", type=Path, default=os.getenv("STUDIO_SITE"),
                         required=not os.getenv("STUDIO_SITE"))
        sub.add_argument("--json", action="store_true")
        sub.add_argument("--evidence", default=os.getenv("STUDIO_DEPLOYMENT_ID"))
        if cmd in ("invalidate", "deployed"):
            sub.add_argument("--source", choices=["external", "compose"], required=True)
            sub.add_argument("--rollout")
        if cmd in ("plan", "deployed"):
            sub.add_argument("--revision", required=cmd == "deployed")
        if cmd == "deployed":
            sub.add_argument("--uncertain", action="store_true")
        if cmd == "record":
            sub.add_argument("--file", type=Path)
        if cmd == "reopen":
            sub.add_argument("--cases", required=True)
            sub.add_argument("--issue", required=True)
        if cmd == "history":
            sub.add_argument("--limit", type=int, default=10)
    args = parser.parse_args()
    os.umask(0o077)
    try:
        site = external(args.site)
        require(site.is_dir(), "站点路径不存在")
        folder = site / "acceptance"
        require(not folder.is_symlink(), "验收目录不可使用符号链接")
        folder.mkdir(mode=0o700, exist_ok=True)
        require(os.name == "nt" or not folder.stat().st_mode & 0o077, "验收目录权限应为 0700")
        path = folder / "history.sqlite"
        require(not path.is_symlink(), "验收历史不可使用符号链接")
        with closing(sqlite3.connect(path, timeout=30)) as db, db:
            out = run(args, site, folder, db)
        if args.json or "events" in out:
            print(encode(out), end="")
        elif "message" in out:
            print(out["message"])
        else:
            print(planner.markdown(out), end="")
            print(f"\n已写入 {folder / ('active.md' if out['active'] else 'plan.md')}")
        if args.action == "verify" and not out["passed"]:
            return 1
        return 0
    except (Invalid, ValueError, OSError, KeyError, sqlite3.Error) as err:
        print(f"验收操作失败，未认可新结果。{err}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
