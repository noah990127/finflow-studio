"""End-to-end acceptance CLI tests using isolated Git repositories and real SQLite."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
DOC = "docs/teamops-workbench-agent.md"
AGENDA = "frontend/src/teamops/PersonalAgenda.vue"
DRAFT = "backend-java/src/main/java/com/finflow/studio/assistant/DailyDraftReview.java"


class Acceptance(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.repo = Path(temp.name) / "product"
        self.site = Path(temp.name) / "site"
        self.folder = self.site / "acceptance"
        self.site.mkdir()
        self.env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        self.env.update(STUDIO_SITE=str(self.site), STUDIO_DEPLOYMENT_ID="roll-001", GIT_CONFIG_NOSYSTEM="1",
                        GIT_CONFIG_GLOBAL=os.devnull)
        (self.repo / "scripts").mkdir(parents=True)
        for name in ("acceptance", "acceptance_doc", "acceptance_impact", "acceptance_plan", "studio_site"):
            shutil.copyfile(ROOT / f"scripts/{name}.py", self.repo / f"scripts/{name}.py")
        (self.repo / "docs").mkdir()
        shutil.copyfile(ROOT / DOC, self.repo / DOC)
        self.git("init", "-q")
        self.git("config", "user.email", "tests@example.invalid")
        self.git("config", "user.name", "Test suite")
        self.git("add", ".")
        self.base = self.commit()

    def git(self, *args):
        return subprocess.run(["git", *args], cwd=self.repo, text=True, env=self.env,
                              capture_output=True, check=True).stdout.strip()

    def commit(self):
        self.git("commit", "-qm", "acceptance")
        return self.git("rev-parse", "HEAD")

    def change(self, path, content, note=True, extra=""):
        src = self.repo / path
        src.parent.mkdir(exist_ok=True, parents=True)
        src.write_text(content, encoding="utf-8")
        self.git("add", path)
        if note:
            subprocess.run([sys.executable, "-I", "-B", "scripts/acceptance_doc.py", "update",
                            "--summary", "调整工作台显示字段", "--verify", "打开页面逐项比对用户可见数据",
                            "--extra", extra], cwd=self.repo, env=self.env, capture_output=True, check=True)
            self.git("add", DOC)
        return self.commit()

    def cli(self, *args, code=0):
        result = subprocess.run([sys.executable, "-I", "-B", "scripts/acceptance.py", *args, "--json"],
                                cwd=self.repo, env=self.env, capture_output=True, text=True)
        self.assertEqual(result.returncode, code, str(args) + result.stderr + result.stdout[:500])
        if code == 2:
            return result.stderr
        return json.loads(result.stdout)

    def deploy(self, token="roll-001", revision=None):
        self.cli("invalidate", "--source", "external", "--evidence", token)
        self.env["STUDIO_DEPLOYMENT_ID"] = token
        return self.cli("deployed", "--source", "external", "--revision", revision or self.git("rev-parse", "HEAD"))

    def fill(self, plan, results=None):
        path = self.folder / plan["results"]
        data = json.loads(path.read_text())
        if results is None:
            results = dict.fromkeys(data["cases"], "PASS")
        for key, status in results.items():
            data["cases"][key] = dict(status=status, evidence="INTRA-" + key)
        path.write_text(json.dumps(data))
        return path

    def accept(self):
        self.fill(self.deploy())
        result = self.cli("record")
        self.assertTrue(result["passed"])
        self.assertEqual(self.base, result["accepted"])
        return result

    def test_first_run_partial_and_stale_submission(self):
        self.assertEqual(len(self.cli("plan")["required"]), 32)
        self.cli("verify", code=2)
        plan = self.deploy()
        self.assertIsNone(plan["accepted"])
        self.cli("record", code=2)
        old = self.fill(plan, {"P01": "PASS", "M03": "FAIL", "R02": "BLOCKED"})
        self.assertEqual(plan["results"], self.cli("plan")["results"])
        next_plan = self.cli("record")
        self.assertIsNone(next_plan["accepted"])
        self.assertEqual(len(next_plan["required"]), 31)
        self.assertNotIn("P01", next_plan["required"])
        self.cli("record", "--file", str(old), code=2)
        self.cli("verify", code=1)
        self.fill(next_plan)
        self.cli("record")
        self.assertTrue(self.cli("verify")["passed"])
        history = self.cli("history")["events"]
        self.assertEqual(history[1]["cases"]["M03"]["status"], "FAIL")
        self.assertEqual(history[1]["cases"]["R02"]["status"], "BLOCKED")
        reopened = self.cli("reopen", "--cases", "M02", "--issue", "QA-11")
        self.assertTrue({"M02", "M03", "M05", "T04"} <= set(reopened["required"]))
        self.cli("verify", code=1)

    def test_multiple_commits_extra_links_carryover_and_evidence(self):
        self.accept()
        self.change(AGENDA, "one", extra="K01")
        target = self.change(DRAFT, "two")
        preview = self.cli("plan")
        self.assertFalse(preview["active"])
        self.assertEqual(self.base, preview["deployed"])
        self.assertNotIn("results", preview)
        self.assertEqual(len(preview["changes"]), 2)
        self.assertTrue({"K01", "M01", "P06"} <= set(preview["direct"]))
        self.assertTrue({"K02", "T04", "T06"} <= set(preview["linked"]))
        self.assertIn("R01", preview["reused"])
        self.cli("verify", code=2)
        current = self.deploy("roll-002")
        self.assertEqual(preview["required"], current["required"])
        self.fill(current, {"M02": "FAIL", "K01": "PASS"})
        partial = self.cli("record")
        self.assertEqual(partial["accepted"], self.base)
        self.change("docs/teamops-notes.md", "notes", note=False)
        pending = self.deploy("roll-003")
        self.assertFalse(pending["direct"])
        self.assertEqual(pending["cases"]["M02"]["previous_issue"], "INTRA-M02")
        self.assertEqual(pending["cases"]["R01"]["tested"], self.base)
        self.assertEqual(pending["cases"]["K01"]["tested"], target)
        self.assertIn("K01", pending["reused"])
        self.assertTrue(any(item["carried"] for item in pending["changes"]))
        self.fill(pending)
        self.cli("record")
        self.assertTrue(self.cli("verify")["passed"])

    def test_missed_external_deployment_and_dirty_build(self):
        self.accept()
        self.cli("invalidate", "--source", "external", code=2)
        (self.repo / "private.py").write_text("local changes")
        self.cli("verify", code=2)
        self.env["STUDIO_DEPLOYMENT_ID"] = "untracked-rollout"
        self.assertEqual(len(self.deploy("roll-005")["required"]), 32)

    def test_same_revision_retry_and_redeploy(self):
        self.accept()
        duplicate = self.cli("deployed", "--source", "external", "--revision", self.base)
        self.assertTrue(duplicate["passed"])
        self.assertFalse(self.cli("plan")["required"])
        redeploy = self.deploy("roll-002")
        self.assertFalse(redeploy["direct"])
        self.assertEqual(set(redeploy["required"]), {"P01", "T04", "S01"})
        self.assertFalse(redeploy["passed"])
        self.assertEqual(len(redeploy["reused"]), 29)

    def test_rollout_race_and_uncertain_build(self):
        self.accept()
        self.cli("invalidate", "--source", "external", "--evidence", "build-1")
        self.cli("verify", code=2)
        self.cli("invalidate", "--source", "external", "--evidence", "build-2")
        self.cli("deployed", "--source", "external", "--revision", self.base, "--evidence", "build-1", code=2)
        self.cli("deployed", "--source", "external", "--revision", self.base, "--evidence", "build-2", "--uncertain")
        self.cli("deployed", "--source", "external", "--revision", self.base, "--evidence", "build-2", code=2)
        self.cli("record", code=2)
        self.assertEqual(len(self.deploy("roll-003")["required"]), 32)

    def test_incomplete_history_revert_and_rollback(self):
        self.accept()
        self.change(AGENDA, "unrecorded", note=False)
        self.git("revert", "--no-edit", "HEAD")
        data = self.cli("plan")
        self.assertEqual(len(data["required"]), 32)
        self.assertTrue(any("验收说明" in msg for msg in data["warnings"]))
        self.assertTrue(any(f["change"] == "D" and f["path"] == AGENDA for f in data["files"]))
        self.fill(self.deploy("roll-002"))
        self.cli("record")
        revert = self.cli("plan", "--revision", self.base)
        self.assertEqual(len(revert["required"]), 32)
        self.assertTrue(any("回滚" in msg for msg in revert["warnings"]))

    def test_site_drift_and_invalid_external_receipt(self):
        self.accept()
        self.env["STUDIO_DEPLOYMENT_ID"] = "other-006"
        self.cli("verify", code=2)
        self.assertFalse(json.loads((self.folder / "active.json").read_text())["passed"])
        self.env["STUDIO_DEPLOYMENT_ID"] = "roll-001"
        (self.site / "site.env").write_text("PRIVATE=do-not-print")
        self.cli("verify", code=2)
        self.assertFalse(self.cli("status")["active"])
        plan = self.deploy("roll-002")
        self.assertEqual(len(plan["required"]), 32)
        self.assertNotIn("do-not-print", json.dumps(plan))
        self.cli("invalidate", "--source", "external", "--evidence", "roll-003")
        self.env["STUDIO_DEPLOYMENT_ID"] = "roll-003"
        (self.site / "acceptance-context.json").write_text('{"release":"intranet-7"}')
        self.cli("deployed", "--source", "external", "--revision", self.base, code=2)

    def test_bad_result_is_atomic_and_private(self):
        plan = self.deploy()
        path = self.fill(plan, {"P01": "PASS", "P02": "PASS"})
        correct = path.read_text()
        for bad in (correct.replace("INTRA-P02", "https://private.example/secret"),
                    correct.replace('"P02":', '"XX":'), correct.replace('"P02":', '"P01":'),
                    correct.replace('"PASS"', '"SKIP"'), correct.replace(self.base, "0" * 40)):
            path.write_text(bad)
            self.cli("record", code=2)
        self.assertEqual(len(self.cli("status")["required"]), 32)
        other = self.site.parent / "other"
        other.mkdir()
        self.env["STUDIO_SITE"] = str(other)
        self.deploy()
        path.write_text(correct)
        self.cli("record", "--file", str(path), code=2)
        self.assertEqual(len(self.cli("status")["required"]), 32)

    def test_doc_changes_are_not_silently_skipped(self):
        self.accept()
        old = (self.repo / DOC).read_text()
        self.change(DOC, old.replace("| P06 ", "| P06 严格检查", 1), note=False)
        scoped = self.cli("plan")
        self.assertEqual(scoped["direct"], ["P06"])
        self.assertIn("P07", scoped["linked"])
        self.assertLess(len(scoped["required"]), 32)
        self.change(DOC, "所有场景新增要求\n" + old, note=False)
        self.assertEqual(len(self.cli("plan")["required"]), 32)

    def test_unknown_feature_and_mismatched_container_identity_fail_closed(self):
        self.accept()
        self.change("frontend/src/teamops/UnknownNewFeature.vue", "content")
        self.assertEqual(len(self.cli("plan")["required"]), 32)
        token = "a" * 24
        self.cli("invalidate", "--source", "compose", "--rollout", token)
        result = self.cli("deployed", "--source", "compose", "--rollout", token, "--revision", self.base)
        self.assertFalse(result["active"])
        self.cli("verify", code=2)


if __name__ == "__main__":
    unittest.main()
