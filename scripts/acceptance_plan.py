"""Plan against the deployed revision, including intermediate commits and unfinished work."""
from __future__ import annotations

from collections import defaultdict
from pathlib import Path
import re
import subprocess
import sys

if __package__:
    from .acceptance_doc import DOC, ROW, SECTION, DocError, check_commit
    from .acceptance_impact import CASES, SCRIPTS, classify, downstream
else:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from acceptance_doc import DOC, ROW, SECTION, DocError, check_commit
    from acceptance_impact import CASES, SCRIPTS, classify, downstream

ROOT = Path(__file__).resolve().parents[1]
SMOKE = {"P01", "T04", "S01"}


def git(*args: str) -> bytes:
    result = subprocess.run(["git", "--no-replace-objects", *args], cwd=ROOT, capture_output=True)
    if result.returncode:
        raise DocError("无法核实 Git 历史，可能缺少提交、发生回滚或分叉")
    return result.stdout


def revision(ref: str) -> str:
    if ref != "HEAD" and not re.fullmatch("[0-9a-f]{40}", ref):
        raise ValueError("只接受完整提交 SHA 或 HEAD")
    return git("rev-parse", "--verify", ref + "^{commit}").decode().strip()


def criteria(sha: str) -> dict[str, str]:
    text = git("cat-file", "blob", sha + ":" + DOC).decode().partition("\n" + SECTION)[0]
    matches = list(ROW.finditer(text))
    if len(matches) != len(CASES) or {m[1] for m in matches} != CASES.keys():
        raise DocError("验收矩阵编号不完整或与规则不一致")
    end = text.find("\n## 回归与交付", matches[-1].start())
    rules = {m[1]: text[m.start():(matches[i+1].start() if i+1 < len(matches)
                                 else end if end >= 0 else len(text))].strip()
             for i, m in enumerate(matches)}
    rules["_general"] = text[:matches[0].start()] + (text[end:].strip() if end >= 0 else "")
    return rules


def diff(old: str, new: str):
    parts = git("diff", "--no-renames", "--name-status", "--no-ext-diff",
                "--ignore-submodules=none", "-z", old, new, "--").split(b"\0")[:-1]
    for kind, name in zip(parts[::2], parts[1::2], strict=True):
        yield kind.decode(), name.decode("utf-8", "replace")


def scope(old: str, new: str, reasons: dict, changes: list, files: list):
    if git("rev-parse", "--is-shallow-repository").strip() != b"false":
        raise DocError("浅克隆无法核实完整变更链")
    git("merge-base", "--is-ancestor", old, new)
    history = git("rev-list", "--reverse", "--topo-order", "--parents", old + ".." + new).decode()
    seen = set()
    historical = set()
    errors = []
    for line in history.splitlines():
        sha, parent, *_ = line.split()
        try:
            entry = check_commit(sha, ROOT)
        except DocError as err:
            entry = None
            errors.append(str(err))
        if entry:
            changes.append(dict(revision=sha, summary=entry.summary, verify=entry.verify,
                                cases=sorted(entry.cases)))
            historical.update(entry.cases)
            for key in entry.extra:
                reasons[key].add(f"{sha[:12]} 维护者追加")
        for kind, path in diff(parent, sha):
            if path == DOC:
                before, after = criteria(parent), criteria(sha)
                if before["_general"] != after["_general"]:
                    errors.append(f"{sha[:12]} 验收矩阵之外的任务书要求变动")
                for case in CASES:
                    if before[case] != after[case]:
                        reasons[case].add(f"{sha[:12]} 验收标准变化")
            elif (kind, path) not in seen:
                seen.add((kind, path))
                ids, reason = classify(path)
                files.append(dict(change=kind, path=path, reason=reason, cases=sorted(ids)))
                for case in ids:
                    reasons[case].add(reason)
    # Independently check the aggregate diff, including conflict resolutions.
    for kind, path in diff(old, new):
        if path != DOC and (kind, path) not in seen:
            ids, reason = classify(path)
            files.append(dict(change=kind, path=path, reason=reason, cases=sorted(ids)))
            for case in ids:
                reasons[case].add(reason)
    for case in historical - reasons.keys() - downstream(set(reasons)).keys():
        reasons[case].add("原发布记录中的额外检查")
    if errors:
        raise DocError("缺失或过期的验收说明，" + " / ".join(errors[:5]))


def plan(last: dict, target: str, warnings: list[str]) -> dict:
    base = last.get("revision")
    changes, files = [], []
    unfinished = {k for k, row in last.get("cases", {}).items() if row["status"] != "PASS"}
    for item in last.get("changes", []):
        pending = sorted(unfinished.intersection(item["cases"]))
        if pending:
            changes.append(dict(item, cases=pending, carried=True))
    direct = defaultdict(set)
    if not base:
        warnings.append("没有本站可复用的逐项验收记录")
    elif base != target:
        try:
            scope(base, target, direct, changes, files)
        except (ValueError, OSError) as err:
            warnings.append(str(err))
    if base and set(last.get("cases", {})) != CASES.keys():
        warnings.append("验收项目集合发生变化")
    if set(direct) == CASES.keys():
        warnings.append("涉及共享、关键或未覆盖的路径，或变更覆盖全部场景")
    dependencies = downstream(set(direct))
    cases = {}
    for key in CASES:
        old = last.get("cases", {}).get(key, {})
        why = sorted(direct.get(key, ()))
        if key in dependencies:
            why.append(dependencies[key])
        if key in SMOKE:
            why.append("每次部署核实登录、个人任务回流及授权边界")
        if warnings:
            why.append("全量复验")
        if old and old.get("status") != "PASS":
            why.append("上轮未通过 " + old["status"])
        if not why and old.get("status") == "PASS" and old.get("evidence") and old.get("tested"):
            cases[key] = dict(old, reasons=["未受影响，沿用实测证据"], reused=True)
        else:
            cases[key] = dict(status="PENDING", reasons=why or ["缺少通过证据"], reused=False)
            if old.get("status") in ("FAIL", "BLOCKED"):
                cases[key]["previous_issue"] = old["evidence"]
            elif old.get("previous_issue") and old.get("status") != "PASS":
                cases[key]["previous_issue"] = old["previous_issue"]
    return dict(previous=base, accepted=last.get("accepted"), revision=target, warnings=warnings,
                changes=changes, files=files, direct=sorted(direct), linked=sorted(dependencies),
                cases=cases)


def report(state: dict, seq: int, active: bool, deployed: str | None, blocked: list[str]) -> dict:
    cases = state["cases"]
    required = [k for k in CASES if cases[k]["status"] != "PASS"]
    reused = [k for k in CASES if cases[k]["reused"]]
    result = {k: state[k] for k in ("revision", "previous", "accepted", "warnings", "changes",
                                    "files", "direct", "linked", "cases")}
    result.update(schema=1, version=seq, deployed=deployed, active=active, blocked=blocked,
                  required=required, reused=reused, passed=active and not required and not blocked,
                  titles=CASES, scripts={k: SCRIPTS.get(k, []) for k in required})
    if active:
        result.update(run=state["run"], deployed_at=state["deployed_at"], source=state["source"])
        if required:
            result["results"] = f"results-{state['run']}-{seq}.json"
    return result


def markdown(data: dict) -> str:
    lines = ["# 本次验收" if data["active"] else "# 部署前预估 · 不可回填", "",
             f"- 目标提交 `{data['revision']}`",
             f"- 当前可核实部署 `{data['deployed'] or '未确认'}`",
             f"- 比较起点 `{data['previous'] or '无'}`",
             f"- 上次完整通过 `{data['accepted'] or '无'}`",
             f"- 还要验证 {len(data['required'])} 项，复用 {len(data['reused'])} 项",
             f"- 直接影响 {' '.join(data['direct']) or '无'}",
             f"- 联动影响 {' '.join(data['linked']) or '无'}"]
    lines.extend("- **停止回填** " + err for err in data["blocked"])
    lines.extend("- **扩大检查** " + warning for warning in data["warnings"])
    if data.get("results"):
        lines.append(f"- 按 {DOC} 实测后填写 `{data['results']}`，脚本仅供定位，先核实参数与权限。")
    if data["changes"]:
        lines.extend(["", "## 跨版本新增与变更"])
    for item in data["changes"]:
        prefix = "上轮未完成 · " if item.get("carried") else ""
        lines.extend([f"- {prefix}{item['revision'][:12]} {item['summary']}",
                      f"  - {' '.join(item['cases'])} · {item['verify']}"])
    for group, ids in (("需要实测", data["required"]), ("本轮已通过", [
            k for k in CASES if k not in data["required"] and k not in data["reused"]]),
                       ("沿用证据", data["reused"])):
        if not ids:
            continue
        lines.extend(["", "## " + group])
        for key in ids:
            row = data["cases"][key]
            lines.append(f"- **{key} {CASES[key]}** {row['status']} · " + " / ".join(row["reasons"]))
            if row.get("previous_issue"):
                lines.append("  - 上轮问题 " + row["previous_issue"])
            if row.get("evidence"):
                lines.append(f"  - {row['tested']} · {row['evidence']}")
            if data["scripts"].get(key):
                lines.append("  - " + "、".join(f"`{s}`" for s in data["scripts"][key]))
    return "\n".join(lines) + "\n"
