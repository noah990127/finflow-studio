"""Offline regression checks for the reviewed workbench acceptance map."""
from pathlib import Path
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
import acceptance_impact as impact

JAVA = "backend-java/src/main/java/com/finflow/studio/"
TEAM = JAVA + "teamops/"
UI = "frontend/src/teamops/"
ALL = set(impact.CASES)


class ImpactTests(unittest.TestCase):
    def test_catalog_and_rules(self):
        self.assertEqual(len(ALL), 32)
        self.assertEqual(ALL, set(impact.SCRIPTS))
        for path in impact._RULES:
            with self.subTest(path=path):
                direct, reason = impact.classify(path)
                self.assertTrue(reason and direct and direct <= ALL)
                linked = impact.downstream(direct)
                self.assertLessEqual(linked.keys(), ALL - direct)
                self.assertEqual(impact.downstream(direct | linked.keys()), {})
        for sources, target, reason in impact._DEPENDENCIES:
            self.assertTrue(reason)
            self.assertIn(target, ALL)
            self.assertLessEqual(set(sources.split()), ALL)

    def test_scripts_exist_and_change_all_referencing_cases(self):
        for case, checks in impact.SCRIPTS.items():
            self.assertTrue(checks)
            for check in checks:
                path = check.split()[0]
                with self.subTest(case=case, path=path):
                    self.assertTrue((ROOT / path).is_file())
                    self.assertIn(case, impact.classify(path)[0])

    def test_only_documentation_is_empty(self):
        for path in ("README.md", "docs/工作台 说明.md", "docs/teamops-workbench-agent.md",
                     "docs/workbench-review/lead-focus-360.png"):
            with self.subTest(path=path):
                self.assertEqual(impact.classify(path)[0], set())
        self.assertEqual(impact.downstream(set()), {})

    def test_unknown_new_shared_or_ambiguous_paths_require_every_case(self):
        for path in ("", "docs/../README.md", "docs/run.py", "docs/a\nb.md", "docs/\\README.md",
                     "backend-java/src/main/resources/skills/new/SKILL.md", "scripts/acceptance_impact.py",
                     "backend-java/src/main/resources/schema.sql", "backend-java/src/main/resources/team-devices.sql",
                     JAVA + "auth/AuthenticationFilter.java", TEAM + "TeamDirectory.java", TEAM + "TeamMorningV2.java",
                     "deploy/internal/nginx.conf", "docker-compose.internal.yml", "backend-java/pom.xml",
                     "local-agent/go.sum", "worker-python/pyproject.toml", "frontend/package-lock.json",
                     UI + "api.ts", UI + "types.ts", UI + "PersonalDay.vue.old", "other/PersonalDay.vue",
                     "scripts/teamops_bridge/_transport.py", "scripts/verify-teamops-enterprise.py"):
            with self.subTest(path=path):
                self.assertEqual(impact.classify(path)[0], ALL)

    def test_workbench_changes_are_scoped_and_include_handoffs(self):
        for path, required in (
            (UI + "PersonalDay.vue", "P01 P02 P04 T04 T05 T06 M03 A02 U01"),
            (TEAM + "TeamMorning.java", "T01 T04 T06 M01 M03 S01 U01"),
            (UI + "TaskDeliveries.vue", "P07 T04 T05 K01 K02 K03 S02 S03 I01 U01"),
            (UI + "AcceptedMethod.vue", "K01 K02 K03 I01 T04"),
            ("frontend/src/domain/dailyIntake.ts", "P02 P03 P04 P05 P06 P07 U01"),
            ("frontend/src/components/PersonalStart.vue", "P01 P02 P03 A04 U01"),
            ("frontend/src/components/AssistantPanel.vue", "P01 P02 T04 A03 S01 U01"),
            ("frontend/src/stores/projects.ts", "P01 P02 T04 K03 U01"),
            (JAVA + "project/ProjectService.java", "P01 P02 T04 K03 U01"),
            ("frontend/src/App.vue", "P01 T01 T04 T05 T06 U01"),
            ("scripts/verify-workbench-assets.py", "P01 T01 T06 U01"),
            ("scripts/verify-teamops-project-questions.py", "P01 T01 T02 T06 A04 S01 U01"),
            ("scripts/verify-teamops-lifecycle.py", "T01 T03 T04 T06 S02 U01"),
            ("scripts/verify-teamops-shortcuts.py", "T01 T02 T03 T04 T06 M02 A04 U01"),
            ("scripts/verify-native-work-sharing.py", "P01 P07 T05 S01 U01"),
            ("frontend/tests/morning.test.mjs", "T01 T04 T05 M03 U01"),
            ("scripts/verify-teamops-native.py", "T04 T05 K01 K02"),
            ("worker-python/app/document_parser.py", "P03 P04 P06 P07 K03 R01 R02"),
            ("scripts/teamops_bridge/_todo_actions.py", "T02 T04 A02 S01 S02 S03 R02"),
            ("scripts/teamops_bridge/series.py", "M02 M03 M04 T03 T04 T06 R02"),
            ("frontend/src/components/OfficeCollaboration.vue", "P07 T05 S01 S02 S03 R02"),
        ):
            with self.subTest(path=path):
                direct, _ = impact.classify(path)
                scope = direct | impact.downstream(direct).keys()
                self.assertLessEqual(set(required.split()), scope)
                self.assertLess(scope, ALL)

    def test_runtime_markdown_and_transitive_dispatch(self):
        direct, _ = impact.classify("backend-java/src/main/resources/skills/meeting-minutes/SKILL.md")
        self.assertLessEqual({"M03", "M04", "M05"}, direct)
        linked = impact.downstream(direct)
        self.assertLessEqual({"T03", "T04", "T06", "I01", "S02", "S03", "R02"}, linked.keys())
        self.assertIn("M03", linked["T03"])
        self.assertIn("T03", linked["T04"])
        self.assertNotIn("P01", direct | linked.keys())

    def test_desktop_consent_requires_identity_and_personal_work_checks(self):
        for path in (UI + "desktopPairing.ts", UI + "DesktopWelcome.vue", UI + "DesktopAccounts.vue",
                     "frontend/tests/desktopPairing.test.mjs", "local-agent/discovery.go",
                     "scripts/verify-desktop-welcome.py"):
            with self.subTest(path=path):
                direct, _ = impact.classify(path)
                self.assertLessEqual({"P01", "T01", "T04", "S01", "A03", "U01"}, direct)
                self.assertNotEqual(direct, ALL)

    def test_desktop_update_across_platforms(self):
        for path in ("local-agent/update_tray_windows.go", UI + "desktopUpdate.ts",
                     TEAM + "TeamDeviceUpdate.java", "worker-python/tests/test_desktop_update.py"):
            with self.subTest(path=path):
                direct, _ = impact.classify(path)
                self.assertLessEqual({"P01", "S01", "S02", "S03"}, direct)
                self.assertNotIn("T03", direct | impact.downstream(direct).keys())

    def test_no_reverse_expansion_or_cross_call_mutation(self):
        self.assertEqual(impact.downstream({"U01", "S03", "I01"}), {})
        self.assertEqual(impact.downstream(ALL), {})
        direct, _ = impact.classify(UI + "AcceptedMethod.vue")
        copy = direct.copy()
        impact.downstream(direct)
        self.assertEqual(direct, copy)
        direct.clear()
        self.assertEqual(impact.classify(UI + "AcceptedMethod.vue")[0], copy)


if __name__ == "__main__":
    unittest.main()
