"""Run the TeamOps integration suite on a temporary, loopback-only PostgreSQL cluster.

Requires JDK 21, Maven, initdb and pg_ctl on PATH. Run as an unprivileged user.
Uses a new password, data directory, port and per-context schema on each invocation.
"""
import argparse
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import tempfile


def run(*args, **options):
    subprocess.run(args, check=True, **options)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    selection = parser.add_mutually_exclusive_group()
    selection.add_argument("--release-check", action="store_true",
                           help="Verify ten-person task edits, progress corrections, reminders and concurrent retries")
    selection.add_argument("--cluster", action="store_true",
                           help="Run multi-instance, scheduling, inbox and delivery regression tests")
    selection.add_argument("--collaboration", action="store_true",
                        help="Limit the run to enterprise login, meetings, member execution, inbox and playbooks")
    selection.add_argument("--workbench", action="store_true",
                           help="Verify workbench queries, delivery receipts, meetings, account isolation and leases")
    selection.add_argument("--assistant", action="store_true",
                           help="Verify employee enrollment, meeting tools, identity isolation and assistant queries")
    selection.add_argument("--desktop", action="store_true",
                           help="Verify account pairing, multi-organization jobs, meeting rules and delegated work")
    selection.add_argument("--native", action="store_true",
                           help="Verify Office coediting, personal computer pairing and the paired desktop inbox")
    args = parser.parse_args()
    if os.geteuid() == 0:
        raise SystemExit("Run as an unprivileged user so PostgreSQL can initialize safely.")
    for name in ("initdb", "pg_ctl", "mvn"):
        if not shutil.which(name):
            raise SystemExit(f"Add {name} to PATH before running this check.")
    with tempfile.TemporaryDirectory(prefix="teamops-pg-") as temporary:
        root = Path(temporary)
        password = secrets.token_urlsafe(36)
        credentials = root / "password"
        credentials.write_text(password + "\n", encoding="utf-8")
        data = root / "data"
        run("initdb", "-D", data, "--auth=scram-sha-256", "--encoding=UTF8", "--no-locale",
            "--username=teamops_verifier", "--pwfile", credentials)
        credentials.unlink()
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            port = str(probe.getsockname()[1])
        command = ("pg_ctl", "-D", data, "-w")
        run(*command, "-l", root / "server.log", "-o", f"-p {port} -h 127.0.0.1 -k ''", "start")
        try:
            env = dict(os.environ, TEAMOPS_TEST_PG_PORT=port, TEAMOPS_TEST_PG_PASSWORD=password,
                       FINFLOW_STORAGE_PROVIDER="local", FINFLOW_RELEASE_MODE="local", FINFLOW_AUTH_SSO_FILE="",
                       FINFLOW_TEAMOPS_CONNECTORS="", FINFLOW_TEAMOPS_MAIL_POLICY="",
                       FINFLOW_TEAMOPS_MEETING_MODEL_ENABLED="false", FINFLOW_TEAMOPS_DECISION_MODEL_BASE_URL="",
                       FINFLOW_TEAMOPS_EXECUTION_MODEL_BASE_URL="", FINFLOW_TEAMOPS_MEETING_MODEL_BASE_URL="")
            native = "OfficeCollaborationTest,DesktopNotificationsTest,PersonalDevicesTest"
            tests = native + ",Team*Test,Enterprise*Test,WeTask*Test,WorkTemplatesTest,AssistantCanvasTest,OidcLoginTest,SpreadsheetLeaseTest,TaskWriteAdmissionTest,CrewDeliveryReviewTest,!TeamS3CacheTest"
            if args.release_check:
                tests = "TeamReleaseCheckTest,TeamTaskConcurrencyTest,TeamDeliveryUpgradeTest,WeTaskProgressReviewTest,TeamCrewHandoffTest"
            if args.cluster:
                tests = ("TeamFixedRuntimeTest,TeamSchedulingTest,TeamCrewLeaseTest,SpreadsheetLeaseTest,"
                         "TeamTaskConcurrencyTest,TeamTaskTest,TeamStaffingTest,TeamDecisionsTest,TeamStagesTest,"
                         "TeamInboxTest,TeamAgentCrewRunTest,TeamCrewArtifactsTest,TaskWriteAdmissionTest,"
                         "CrewMaterialsTest,CrewDeliveryReviewTest")
            if args.collaboration:
                tests = ("OidcLoginTest,EnterprisePolicyTest,TeamCrewLeaseTest,TeamCrewReportsTest,"
                         "TeamAgentCrewRunTest,TeamCrewTasksTest,TeamInboxTest,TeamDevicesTest,"
                         "TeamSeriesProofTest,TeamSeriesDirectivesTest,EnterpriseAgendaTest,"
                         "TeamPlaybooksTest,TeamExecutionTest,WorkTemplatesTest,AssistantCanvasTest,TeamImpactTest,"
                         "WeTaskPersonalActionsTest,WeTaskCrewSessionsTest,"
                         "WeTaskAutoDispatcherTest,WeTaskCrewRouterTest")
            if args.workbench:
                tests = ("EnterpriseAutoDispatchTest,WorkTemplatesTest,TeamMeetingReviewTest,TeamMeetingLookupTest,"
                         "TeamTaskTest,TeamMeetingTest,TeamDeviceSocketTest,TeamCrewLeaseTest,AgentConnectionsTest,"
                         "TeamSeriesDirectivesTest,WeTaskAutoDispatcherTest,TeamDraftDispatcherTest,"
                         "EnterpriseDeliveryTest,EnterpriseAgendaTest,AssistantCanvasTest,TeamImpactTest,"
                         "TeamInboxTest,TeamCrewTasksTest,KnowledgeParseLeaseTest," + native)
            if args.desktop:
                tests = ("PersonalDevicesTest,TeamDevicesTest,TeamDeviceSocketTest,TeamAgentBindingTest,"
                         "AgentConnectionsTest,TeamAgentMeetingsTest,EnterpriseAgendaTest,DesktopNotificationsTest,"
                         "CrewDesktopTest,CrewSystemsTest,WeTaskAutoDispatcherTest,WeTaskBrowserReaderTest,"
                         "PersonalWeTaskInboxTest,WeTaskPersonalActionsTest,EnterpriseProgressTest,TeamInboxTest")
            if args.native:
                tests = native + ",TeamInboxTest"
            if args.assistant:
                tests = ("OidcLoginTest,TeamRosterTest,TeamOrgTest,TeamMeetingLookupTest,TeamMeetingTest,"
                         "TeamTaskTest,TeamExecutionTest,TeamGovernanceTest,EnterprisePolicyTest,"
                         "PersonalDevicesTest,TeamDevicesTest,EnterpriseAgendaTest")
            run("mvn", "-Dtest=" + tests, "test", env=env,
                cwd=Path(__file__).resolve().parents[1] / "backend-java")
        finally:
            run(*command, "-m", "fast", "stop")


if __name__ == "__main__":
    main()
