"""Keep one acceptance note per product change, before committing and in CI."""
from __future__ import annotations

import argparse
from dataclasses import dataclass
import hashlib
from pathlib import Path
import re
import subprocess
import sys

if __package__:
    from .acceptance_impact import CASES, classify, downstream
else:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from acceptance_impact import CASES, classify, downstream

DOC = "docs/teamops-workbench-agent.md"
SECTION = "## 逐次变更与补验"
# Last revision before this check was introduced. Never infer a baseline from HEAD~1.
BOOTSTRAP = "7d084ddc54d578f5fd14b8d409caba3d41bebbe6"
MARKER = re.compile(r"<!-- acceptance:v1 ([0-9a-f]{64}) -->")
ROW = re.compile(r"^(?:\| |(?:- )?\*\*)([A-Z]\d{2}) ", re.MULTILINE)
Repo = Path | str


class DocError(ValueError):
    """A missing, stale or unverifiable note must never narrow the test scope."""


def _git(repo: Repo, *args: str) -> bytes:
    result = subprocess.run(["git", "--no-replace-objects", "-C", str(repo), *args], capture_output=True)
    if result.returncode:
        raise DocError(f"git {args[0]} 失败，请核实版本并补齐历史。")
    return result.stdout


def _resolve(repo: Repo, ref: str) -> str:
    if not ref.strip() or ref.startswith("-"):
        raise DocError("请明确指定有效的 Git 版本。")
    return _git(repo, "rev-parse", "--verify", "--end-of-options", ref + "^{commit}").decode().strip()


def _changes(repo: Repo, parent: str, commit: str | None):
    """Hash both modes, both object IDs and exact path bytes, including both sides of a move."""
    revisions = (parent, commit) if commit else ("--cached", parent)
    raw = _git(repo, "diff", "--raw", "-z", "--no-abbrev", "--no-renames", "--no-ext-diff",
               "--no-textconv", "--no-color", "--ignore-submodules=none", *revisions, "--")
    parts = raw.split(b"\0")[:-1]
    direct = set()
    records = []
    doc_changed = False
    for meta, name in zip(parts[::2], parts[1::2], strict=True):
        if meta.endswith(b" U"):
            raise DocError("请先解决暂存区冲突。")
        path = name.decode("utf-8", "surrogateescape")
        if path == DOC:
            if meta.split()[1] not in (b"100644", b"100755"):
                raise DocError(f"请保留任务书文件 {DOC}。")
            doc_changed = True
            continue
        cases, _ = classify(path)
        if cases:
            direct.update(cases)
            records.append(name + b"\0" + meta + b"\0")
    return frozenset(direct), hashlib.sha256(b"".join(sorted(records))).hexdigest(), doc_changed


def _text(value: str, field: str) -> str:
    value = value.strip()
    words = "".join(c for c in value.casefold() if c.isalnum())
    if (len(words) < 4 or len(set(words)) == 1 or len(value.splitlines()) != 1 or "<!--" in value
            or words in {"todo", "none", "test", "update", "fixme", "待补充说明", "待验证", "代码更新"}):
        raise DocError(f"{field}需要一行具体说明，至少四个文字或数字，不能用占位符。")
    return value


def _ids(cases: frozenset[str]) -> str:
    return " ".join(case for case in CASES if case in cases) or "—"


@dataclass(frozen=True)
class Entry:
    digest: str
    summary: str
    verify: str
    direct: frozenset[str]
    extra: frozenset[str]
    implied: frozenset[str]

    @property
    def cases(self) -> frozenset[str]:
        return self.direct | self.extra | self.implied

    def render(self) -> str:
        return (f"<!-- acceptance:v1 {self.digest} -->\n"
                f"- **变更** {self.summary}\n"
                f"  - **补验** {self.verify}\n"
                f"  - **直接** {_ids(self.direct)}\n"
                f"  - **追加** {_ids(self.extra)}\n"
                f"  - **联动** {_ids(self.implied)}")


def _entry(digest: str, direct: frozenset[str], summary: str, verify: str, extra: str) -> Entry:
    summary, verify = _text(summary, "变更"), _text(verify, "补验")
    if summary == verify:
        raise DocError("请分别说明改动和可观察的验收标准。")
    added = frozenset(extra.replace(",", " ").split())
    scope = direct | added
    if not direct or scope - CASES.keys():
        raise DocError("没有暂存产品改动，或验收编号不在矩阵内。")
    implied = frozenset(downstream(set(scope))) - scope
    return Entry(digest, summary, verify, direct, added, implied)


def _read(repo: Repo, rev: str, *, optional: bool = False) -> str:
    if optional and not _git(repo, "ls-tree", rev, "--", DOC):
        return ""
    return _git(repo, "cat-file", "blob", f"{rev}:{DOC}").decode().replace("\r\n", "\n")


def _split(doc: str) -> tuple[str, list[str]]:
    parts = re.split(rf"^{SECTION}$", doc, flags=re.MULTILINE)
    if len(parts) > 2 or "<!-- acceptance:" in parts[0]:
        raise DocError("验收记录标题重复或记录位置不正确。")
    ledger = parts[1].strip() if len(parts) == 2 else ""
    return parts[0].rstrip(), ledger.split("\n\n") if ledger else []


def _review(repo: Repo, parents: list[str], commit: str | None = None,
            draft: argparse.Namespace | None = None) -> Entry | None:
    if not 1 <= len(parents) <= 2:
        raise DocError("需要完整父提交，暂不支持多于两个父提交的合并。")
    direct, digest, changed = _changes(repo, parents[0], commit)
    if not draft and not changed and len(parents) == 1:
        if direct:
            raise DocError(f"缺少本次变更的验收记录，涉及 {_ids(direct)}。")
        return None

    path = Path(repo) / DOC
    if draft:
        if path.is_symlink() or path.parent.is_symlink():
            raise DocError("任务书不能是符号链接。")
        doc = path.read_text(encoding="utf-8")
    else:
        doc = _read(repo, commit or "")
    body, entries = _split(doc)
    history = []
    for parent in parents:
        old = _read(repo, parent, optional=True)
        if set(ROW.findall(old)) - set(ROW.findall(body)):
            raise DocError("请保留原验收矩阵的每个编号。")
        _, previous = _split(old)
        # A two-parent merge inherits both ledgers, first-parent entries first.
        inherited = set(history)
        history.extend(item for item in previous if item not in inherited)
    if entries[:len(history)] != history:
        raise DocError("请原样保留历史验收记录。")
    pending = entries[len(history):]
    if len(parents) == 2 and not draft and not pending:
        # A clean merge merely imports entries. CI and the planner visit both branches.
        if commit:
            if not _git(repo, "show", "--remerge-diff", "--format=", "--name-only", "-z", commit, "--"):
                return None
        elif not _changes(repo, parents[1], None)[0]:
            return None
    if not direct:
        if draft or pending:
            raise DocError("无产品改动，不应新增验收记录。")
        return None
    if draft:
        if pending and (len(pending) != 1 or not MARKER.match(pending[0]) or len(pending[0].splitlines()) != 6):
            raise DocError("请先核对尚未提交的验收记录，避免覆盖手工改动。")
        entry = _entry(digest, direct, draft.summary, draft.verify, draft.extra)
        path.write_text("\n\n".join([body, SECTION, *history, entry.render()]) + "\n", encoding="utf-8")
        return entry
    if len(pending) != 1:
        raise DocError("每次代码提交必须恰有一条新的验收记录。")
    lines = pending[0].splitlines()
    if len(lines) != 6 or not MARKER.fullmatch(lines[0]):
        raise DocError("验收记录格式错误。")
    extra = lines[4].removeprefix("  - **追加** ")
    entry = _entry(digest, direct, lines[1].removeprefix("- **变更** "),
                   lines[2].removeprefix("  - **补验** "), "" if extra == "—" else extra)
    if commit and pending[0] != entry.render():
        # A later mapping change must not demand rewriting an immutable release.
        # Still bind to the original diff and require canonical IDs. Never execute old code.
        rules = "scripts/acceptance_impact.py"
        previous = _git(repo, "ls-tree", commit, "--", rules)
        if previous and previous != _git(repo, "ls-tree", "HEAD", "--", rules):
            original = frozenset(lines[3].removeprefix("  - **直接** ").split())
            links = frozenset(lines[5].removeprefix("  - **联动** ").split()) - {"—"}
            if original and (original | links) <= CASES.keys():
                entry = Entry(digest, entry.summary, entry.verify, original, entry.extra, links)
    if pending[0] != entry.render():
        raise DocError(f"代码内容、路径或验收范围与记录不符，涉及 {_ids(entry.cases)}。")
    return entry


def check_commit(commit: str, repo: Repo = ".") -> Entry | None:
    """Validate a single commit. Call on every revision, including merged branches."""
    try:
        sha = _resolve(repo, commit)
        parents = _git(repo, "rev-list", "--parents", "-1", sha).decode().split()[1:]
        return _review(repo, parents, sha)
    except (OSError, ValueError) as error:
        raise DocError(f"{commit[:12]} {error}") from error


def _check_range(base: str, head: str) -> None:
    if _git(".", "rev-parse", "--is-shallow-repository").strip() != b"false":
        raise DocError("请补齐 Git 历史后再逐提交检查。")
    start = _resolve(".", BOOTSTRAP if base == "0" * 40 else base)
    end = _resolve(".", head)
    _git(".", "merge-base", "--is-ancestor", start, end)
    revs = ("rev-list", "--reverse", "--topo-order", f"{start}..{end}")
    commits = _git(".", *revs).decode().split()
    if BOOTSTRAP in commits:
        # A PR may include older history. Exclude only the known pre-tool ancestry.
        commits = _git(".", *revs, "^" + BOOTSTRAP).decode().split()
        print(f"仅从已知旧版 {BOOTSTRAP} 之后执行验收记录检查。")
    for sha in commits:
        check_commit(sha)
    print(f"已检查 {len(commits)} 个提交。")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    update = commands.add_parser("update", help="根据暂存区更新任务书，不自动暂存。")
    update.add_argument("--summary", required=True, help="本次行为变化")
    update.add_argument("--verify", required=True, help="具体操作与预期结果")
    update.add_argument("--extra", default="", help="手工追加的编号，用逗号分隔")
    check = commands.add_parser("check", help="默认检查暂存区，指定 --base 时逐提交检查。")
    check.add_argument("--base")
    check.add_argument("--head")
    args = parser.parse_args()
    try:
        if args.command == "check" and args.base is not None:
            _check_range(args.base, args.head if args.head is not None else "HEAD")
        else:
            if args.command == "check" and args.head is not None:
                parser.error("--head 需要 --base")
            parents = [_resolve(".", "HEAD")]
            if Path(_git(".", "rev-parse", "--git-path", "MERGE_HEAD").decode().strip()).exists():
                parents.append(_resolve(".", "MERGE_HEAD"))
            if args.command == "update":
                entry = _review(".", parents, draft=args)
                print(f"已写入 {_ids(entry.cases)}。请核对并执行 git add {DOC}")
            else:
                _review(".", parents)
                print("暂存区验收记录检查通过。")
    except (OSError, ValueError) as error:
        print(f"验收同步失败：{error}\n"
              "如需补记，请在对应提交中暂存代码，说明具体变化与操作预期。可用 --extra P01,T01 追加编号。\n"
              "python3 -I scripts/acceptance_doc.py update --summary \"$SUMMARY\" --verify \"$VERIFY\"\n"
              f"git add {DOC}\npython3 -I scripts/acceptance_doc.py check", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
