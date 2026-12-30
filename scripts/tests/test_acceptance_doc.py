"""Exercise the CLI against real Git indexes and immutable trees in isolated repos."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
from acceptance_doc import CASES, DOC, SECTION, DocError, check_commit

AGENDA = "frontend/src/teamops/PersonalAgenda.vue"
SUMMARY = "会议查询按标题过滤"
VERIFY = "两个工号搜索同名会议，确认另一个团队的会议不可见"
BODY = "# 验收任务书\n\n| M01 查询 | 检查可见的会议 |\n"


class NoteTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.doc = self.root / DOC
        self.git("init", "-b", "main")
        self.stage(DOC, BODY)
        self.base = self.commit()

    def git(self, *args):
        return subprocess.check_output(
            ["git", "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", *args],
            cwd=self.root, stderr=subprocess.PIPE, text=True).strip()

    def stage(self, name, data):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(data, encoding="utf-8")
        self.git("add", "--", name)

    def commit(self):
        self.git("commit", "-m", "fixture")
        return self.git("rev-parse", "HEAD")

    def cli(self, *args, ok=True):
        result = subprocess.run([sys.executable, "-I", str(SCRIPTS / "acceptance_doc.py"), *args],
                                cwd=self.root, capture_output=True, text=True)
        self.assertEqual(0 if ok else 1, result.returncode, result.stdout + result.stderr)
        if not ok:
            self.assertIn("acceptance_doc.py update", result.stderr)
        return result.stderr

    def update(self, *args):
        self.cli("update", "--summary", SUMMARY, "--verify", VERIFY, *args)
        self.git("add", DOC)

    def test_staged_content_and_extra_dependencies(self):
        self.stage(AGENDA, "one")
        self.cli("check", ok=False)
        self.cli("update", "--summary", SUMMARY, "--verify", VERIFY)
        self.cli("check", ok=False)  # The working copy alone must not satisfy a hook.
        self.git("add", DOC)
        self.cli("check")
        self.stage(AGENDA, "two")
        self.cli("check", ok=False)
        self.update("--extra", "K01,P02")
        self.assertEqual(1, self.doc.read_text().count("<!-- acceptance:"))
        (self.root / AGENDA).write_text("unstaged")
        self.cli("check")
        sha = self.commit()
        self.doc.write_text("unrelated working copy")
        entry = check_commit(sha, self.root)
        self.assertEqual((SUMMARY, VERIFY), (entry.summary, entry.verify))
        self.assertIn("M01", entry.direct)
        self.assertEqual({"K01", "P02"}, entry.extra)
        self.assertTrue({"K02", "K03", "P06"} <= entry.implied)
        self.assertLess(len(entry.cases), 32)
        self.cli("check", "--base", self.base)

    def test_moves_deletions_and_unknown_paths(self):
        self.stage(AGENDA, "source")
        self.update()
        self.commit()
        target = "frontend/src/teamops/ImpactPanel.vue"
        self.git("mv", AGENDA, target)
        self.update()
        entry = check_commit(self.commit(), self.root)
        self.assertTrue({"M01", "I01"} <= entry.direct)
        self.git("rm", target)
        self.update()
        self.assertIn("I01", check_commit(self.commit(), self.root).direct)
        self.stage("new dir/name\nwith\ttabs", "binary\0data")
        self.update()
        self.stage("scripts/tests/new_test.py", "pass")
        self.cli("check", ok=False)
        self.update()
        self.git("mv", "scripts/tests/new_test.py", "scripts/acceptance_doc.py")
        self.cli("check", ok=False)
        self.update()
        self.assertEqual(set(CASES), check_commit(self.commit(), self.root).cases)

    def test_document_only_edits_preserve_history_and_matrix(self):
        self.stage("README.md", "usage")
        self.cli("check")
        self.assertIsNone(check_commit(self.commit(), self.root))
        self.stage(AGENDA, "added")
        self.update()
        self.commit()
        doc = self.doc.read_text()
        self.stage(DOC, doc.replace("任务书", "说明"))
        self.cli("check")
        for invalid in [BODY, doc.replace("M01 查询", "删除"), doc.replace(VERIFY, "伪造验收标准")]:
            self.stage(DOC, invalid)
            self.cli("check", ok=False)
        self.git("rm", "-f", DOC)
        self.cli("check", ok=False)

    def test_reject_invalid_details_or_missing_cases(self):
        self.stage(AGENDA, "new")
        for summary, verify, extra in [("", VERIFY, ""), ("TODO", VERIFY, ""), (SUMMARY, "  ", ""),
                                       (SUMMARY, VERIFY, "P99"), (SUMMARY, SUMMARY, "")]:
            self.cli("update", "--summary", summary, "--verify", verify, "--extra", extra, ok=False)
        self.update()
        doc = self.doc.read_text()
        for bad in (doc.replace(VERIFY, "TODO"), doc.replace(" M01 M02 ", " M02 "),
                    doc.replace("**联动**", "**联动** P01"), doc + "\n" + SECTION + "\n"):
            self.stage(DOC, bad)
            self.cli("check", ok=False)

    def test_range_catches_missing_middle_even_if_reverted(self):
        self.stage("scripts/check.py", "one")
        missed = self.commit()
        self.git("rm", "scripts/check.py")
        self.update()
        last = self.commit()
        with self.assertRaises(DocError):
            check_commit(missed, self.root)
        self.cli("check", "--base", missed, "--head", last)
        self.assertIn(missed[:12], self.cli("check", "--base", self.base, ok=False))
        for bad in ("", "missing", "0" * 40, "--all"):
            self.cli("check", f"--base={bad}", ok=False)
        self.cli("check", "--base", last, "--head", self.base, ok=False)
        (self.root / ".git/shallow").write_text(missed + "\n")
        self.assertIn("补齐", self.cli("check", "--base", missed, ok=False))

    def test_clean_merge_and_unrecorded_resolution(self):
        self.git("switch", "-c", "feature")
        self.stage(AGENDA, "feature")
        self.update()
        self.commit()
        self.git("switch", "main")
        self.stage("README.md", "docs only")
        parent = self.commit()
        self.git("merge", "--no-edit", "feature")
        self.cli("check", "--base", self.base)
        self.assertIsNone(check_commit("HEAD", self.root))
        self.stage(AGENDA, "unrecorded resolution")
        self.git("commit", "--amend", "--no-edit")
        self.cli("check", "--base", parent, ok=False)

    def test_conflicted_merge_keeps_both_notes_and_documents_resolution(self):
        self.git("switch", "-c", "feature")
        self.stage(AGENDA, "feature")
        self.update()
        self.commit()
        incoming = self.doc.read_text().split(SECTION, 1)[1]
        self.git("switch", "main")
        self.stage("frontend/src/teamops/ImpactPanel.vue", "main")
        self.update()
        self.commit()
        original = self.doc.read_text()
        with self.assertRaises(subprocess.CalledProcessError):
            self.git("merge", "--no-commit", "feature")
        self.stage(DOC, original)
        self.cli("check", ok=False)
        self.stage(DOC, original.rstrip() + incoming)
        self.stage(AGENDA, "resolved")
        self.update()
        self.cli("check")
        self.commit()
        self.cli("check", "--base", self.base)
        self.assertEqual(3, self.doc.read_text().count("<!-- acceptance:"))


if __name__ == "__main__":
    unittest.main()
