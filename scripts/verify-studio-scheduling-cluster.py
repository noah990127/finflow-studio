"""Verify real fixed SQL and scheduled failover with two Studio processes.

Requires the Python worker environment, JDK 21, PostgreSQL server tools and psql.
The worker and database are freshly launched on loopback. No existing server is contacted.
"""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import time
from urllib.request import build_opener, ProxyHandler


def module(name):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(name + ".py"))
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


cluster = module("verify-teamops-cluster")
schedule = module("verify-work-scheduling")


def run(args, root, worker):
    storage = root / "shared"
    storage.mkdir()
    with cluster.postgres(root) as (pg, sql):
        password = secrets.token_urlsafe(32)
        env = dict(PATH=os.environ["PATH"], LANG="C.UTF-8", DATABASE_DRIVER="org.postgresql.Driver",
                   DATABASE_URL=f"jdbc:postgresql://127.0.0.1:{pg['PGPORT']}/postgres", DATABASE_USERNAME=pg["PGUSER"],
                   DATABASE_PASSWORD=pg["PGPASSWORD"], FINFLOW_STORAGE_ROOT=str(storage),
                   FINFLOW_AUTH_DEFAULT_USERNAME=cluster.ACCOUNT, FINFLOW_AUTH_DEFAULT_PASSWORD=password,
                   FINFLOW_AUTH_JWT_SECRET=secrets.token_urlsafe(48), WORKER_BASE_URL=worker,
                   FINFLOW_BUSINESS_SCHEDULER_POLL_MS="700")
        with cluster.node(root,args,env,"first") as a, cluster.node(root,args,env,"second") as b:
            cluster.wait(lambda: a[1]() and b[1](), "two healthy Studio nodes", timeout=150)
            first, second = (f"http://127.0.0.1:{node[0]}" for node in (a,b))

            def switch(kind):
                if kind == "ONCE":
                    # Use the other node for the status, history, download and next schedule.
                    return second
                # Only terminate the disposable process we just started. The durable binding
                # must fire from its peer when due, without replaying the first execution.
                cluster.require(kind == "INTERVAL" and b[2].poll() is None, "unexpected handover")
                b[2].kill()
                b[2].wait(timeout=10)
                if args.database_outage:
                    # The INTERVAL trigger is due ten seconds after configuration.
                    # Cross that boundary while the only remaining JVM has no DB.
                    data = root / "pg"
                    cluster.require(data.is_dir() and (data/"postmaster.pid").is_file()
                                    and (data/"postmaster.pid").read_text().splitlines()[3] == pg["PGPORT"],
                                    "not the test-owned database")
                    ctl = ["pg_ctl", "-D", data, "-w", "-s"]
                    subprocess.run(ctl + ["-m", "fast", "stop"], check=True)
                    try:
                        time.sleep(13)
                        cluster.require(a[2].poll() is None, "survivor exited during database outage")
                    finally:
                        subprocess.run(ctl + ["-l", root/"postgres.log", "-o",
                                       f"-p {pg['PGPORT']} -h 127.0.0.1 -k ''", "start"], check=True)
                    cluster.require(sql("select 1") == "1", "database did not recover")
                    print("PASS isolated database stopped across interval deadline, surviving JVM still alive")
                return first

            report = root/"timing.json"
            try:
                schedule.main(endpoint=first, account=(cluster.ACCOUNT,password), report_path=report, switch_node=switch)
            except Exception:
                for node in (a,b):
                    for line in node[3].read_text(errors="replace").splitlines():
                        if line.startswith(("Caused by:", "org.springframework.", "java.", "  Hint:", "  Detail:")):
                            print(line[:350], file=sys.stderr)
                raise
            result = json.loads(report.read_text())
            run_ids = {result["manualRunId"],result["onceFire"]["runId"],result["intervalFire"]["runId"]}
            cluster.require(len(run_ids)==3 and result["status"]=="passed", "duplicate run or failed check")
            cluster.require(sql("select count(*) from fixed_work_run")=="3","unexpected extra execution")
            cluster.require(sql("select count(*) from fixed_work_run where status='SUCCEEDED'")=="3","incomplete run")
            print("PASS two JVMs, cross-node reads, abrupt exit of schedule writer, exactly three verified CSV outputs")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=cluster.DEFAULT_JAR)
    parser.add_argument("--java", default="java")
    parser.add_argument("--database-outage", action="store_true", help="Stop and restart the disposable database across a due time")
    args = parser.parse_args()
    cluster.require(__debug__ and args.jar.is_file() and os.geteuid()!=0, "Use a built JAR, assertions and a non-root account")
    with tempfile.TemporaryDirectory(prefix="studio-fixed-") as work:
        root = Path(work)
        port = cluster.free_port()
        worker = f"http://127.0.0.1:{port}"
        # Import app without loading a developer .env file. SQL needs no model, browser or credentials.
        env = dict(PATH=os.environ["PATH"], HOME=work, TMPDIR=work, AGENT_ENABLED="false",
                   PYTHONPATH=str(Path(__file__).resolve().parents[1] / "worker-python"))
        with (root/"worker.log").open("w") as log:
            child = subprocess.Popen([sys.executable, "-B", "-m", "uvicorn", "app.main:app", "--host",
                                      "127.0.0.1", "--port", str(port)], cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT)
            try:
                opener = build_opener(ProxyHandler({}))

                def ready():
                    cluster.require(child.poll() is None,"worker startup failed, check the Python environment")
                    try:
                        with opener.open(worker+"/health",timeout=2) as response:
                            return response.status == 200
                    except OSError:
                        return False

                cluster.wait(ready,"worker ready")
                run(args,root,worker)
            finally:
                if child.poll() is None:
                    child.terminate()
                    try:
                        child.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        child.kill()
                        child.wait()


if __name__ == "__main__":
    main()
