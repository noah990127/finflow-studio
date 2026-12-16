"""Boot two actual Studio JVMs against disposable loopback PostgreSQL.

Build the backend JAR first. Requires Python 3.11+, Java 21, initdb, pg_ctl and psql.
No configured database, application environment, personal credentials or real files are used.
"""
import argparse
import concurrent.futures
import contextlib
import http.client
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import tempfile
import time
import zipfile

DEFAULT_JAR = Path(__file__).resolve().parents[1] / "backend-java/target/finbtp-backend-0.1.0-SNAPSHOT.jar"
LOCAL = "127.0.0.1"
LOCKS = "select count(*) from pg_locks where locktype='advisory' and classid=198718021"
ACCOUNT = "cluster-admin"
CONVERT = "/api/files/book/spreadsheet/convert-to-csv"


def free_port():
    with socket.socket() as probe:
        probe.bind((LOCAL, 0))
        return probe.getsockname()[1]


def require(condition, explanation):
    if not condition:
        raise RuntimeError(explanation)


def wait(check, explanation, timeout=100):
    deadline = time.monotonic()+timeout
    while time.monotonic() < deadline:
        if check():
            return
        time.sleep(.25)
    raise TimeoutError(explanation)


@contextlib.contextmanager
def postgres(root):
    password = secrets.token_urlsafe(36)
    key = root / "init"
    key.write_text(password+"\n")
    data = root / "pg"
    subprocess.run(["initdb", "-D", data, "--auth=scram-sha-256", "--encoding=UTF8", "--no-locale",
                    "--username=verifier", "--pwfile", key], check=True, stdout=subprocess.DEVNULL)
    key.unlink()
    port = free_port()
    command = ["pg_ctl", "-D", data, "-w", "-s"]
    subprocess.run(command+["-l", root / "postgres.log", "-o", f"-p {port} -h {LOCAL} -k ''", "start"], check=True)
    try:
        pg = dict(PATH=os.environ["PATH"], PGHOST=LOCAL, PGPORT=str(port), PGUSER="verifier",
                  PGPASSWORD=password, PGDATABASE="postgres", PGCLIENTENCODING="UTF8")

        def sql(query):
            result = subprocess.run(["psql", "-XqAt", "-v", "ON_ERROR_STOP=1"], text=True,
                                    input=query+"\n", env=pg, check=True, capture_output=True, timeout=15)
            return result.stdout.strip()

        yield pg, sql
    finally:
        subprocess.run(command+["-m", "fast", "stop"], check=True)


def request(port, path, body=None, cookie=""):
    connection = http.client.HTTPConnection(LOCAL, port, timeout=15)
    try:
        connection.request("GET" if body is None else "POST", path,
                           body=None if body is None else json.dumps(body), headers={
                               "Content-Type": "application/json", "Cookie": cookie})
        response = connection.getresponse()
        require(200 <= response.status < 300, f"{path} returned HTTP {response.status}")
        return json.loads(response.read()), response.getheader("Set-Cookie", "").split(";")[0]
    finally:
        connection.close()


@contextlib.contextmanager
def node(root, args, env, name, broken=False):
    work = root/name
    work.mkdir()
    port = free_port()
    log = work/"node.log"
    launch = dict(env, SERVER_PORT=str(port))
    if broken:
        # Fail inside application initialization, after the database startup lock has been acquired.
        launch["FINFLOW_AUTH_SSO_FILE"] = str(root/"missing-issuer.json")
        launch["FINFLOW_AUTH_SECURE_COOKIE"] = "true"
    with log.open("wb") as stream:
        process = subprocess.Popen([args.java, "-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1",
                                    "-Xmx512m", "-jar", args.jar.resolve(), "--server.address="+LOCAL,
                                    "--spring.datasource.hikari.maximum-pool-size=3"],
                                   env=launch, cwd=work, stdout=stream, stderr=subprocess.STDOUT)
        try:
            def ready():
                require(process.poll() is None, name+" exited before becoming healthy")
                return "Started FinBtpStudioApplication" in log.read_text(errors="replace")

            yield port, ready, process, log
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


@contextlib.contextmanager
def pair(root, args, env, name, pg, sql):
    # Hold the exact same lock before launch. Both processes must wait BEFORE running any scripts.
    with subprocess.Popen(["psql", "-XqAt", "-v", "ON_ERROR_STOP=1"], env=pg, text=True,
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as gate:
        gate.stdin.write("select pg_advisory_lock(198718021,hashtext(current_schema())); select 'held';\n")
        gate.stdin.flush()
        require(gate.stdout.readline().strip()=="" and gate.stdout.readline().strip()=="held", "startup gate")
        with node(root,args,env,name+"-a") as a, node(root,args,env,name+"-b") as b:
            def waiting():
                a[1]()
                b[1]()
                return sql(LOCKS+" and not granted") == "2"

            wait(waiting, "both processes must wait for schema initialization")
            if name=="cold":
                require(sql("select to_regclass('user_account') is null")=="t", "ungated cold migration")
            gate.stdin.close()
            gate.wait(timeout=10)
            for port, ready, _, _ in (a,b):
                wait(ready, "instance readiness")
                require(request(port,"/actuator/health")[0]["status"]=="UP", "unhealthy backend")
            require(sql(LOCKS)=="0", "startup lock leaked")
            require(sql("select count(*) from user_account where role='ADMIN'")=="1", "admin seed")
            require(sql("select count(*) from workflow_template where built_in")=="1", "template seed")
            require(sql("select count(*) from assistant_crew_capacity")=="1", "capacity seed")
            yield a[0], b[0]
            for item in (a,b):
                require(" ERROR " not in item[3].read_text(errors="replace"), name+" logged an error")


def spreadsheet(storage, sql):
    # Small real XLSX file. Insert the completed upload metadata so no parser or worker is required.
    file = storage/"source.xlsx"
    ns = "http://schemas.openxmlformats.org"
    rel = ns+"/officeDocument/2006/relationships"
    base = ns+"/spreadsheetml/2006/main"
    with zipfile.ZipFile(file,"w") as z:
        z.writestr("[Content_Types].xml", f"""<Types xmlns="{ns}/package/2006/content-types">
          <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
          <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
          <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
          </Types>""")
        for name, kind, target in [("_rels/.rels","officeDocument","xl/workbook.xml"),
                                   ("xl/_rels/workbook.xml.rels","worksheet","worksheets/sheet1.xml")]:
            z.writestr(name,f"""<Relationships xmlns="{ns}/package/2006/relationships">
               <Relationship Id="rId1" Type="{rel}/{kind}" Target="{target}"/></Relationships>""")
        z.writestr("xl/workbook.xml",f"""<workbook xmlns="{base}" xmlns:r="{rel}">
            <sheets><sheet name="Test" sheetId="1" r:id="rId1"/></sheets></workbook>""")
        z.writestr("xl/worksheets/sheet1.xml",f"""<worksheet xmlns="{base}"><sheetData>
            <row r="1"><c r="A1"><v>7264</v></c></row></sheetData></worksheet>""")
    location = str(file).replace("'","''")
    sql(f"""
        insert into project(id,name,status,owner_id,created_at,updated_at)
            values('sheet-project','Sheet','ACTIVE','{ACCOUNT}',now(),now());
        insert into file_resource values('book','sheet-project','source.xlsx','application/octet-stream','READY',1,now(),now());
        insert into file_version(id,resource_id,version_number,original_name,media_type,storage_path,size_bytes,
            checksum,parse_status,created_at)
            values('source','book',1,'source.xlsx','application/octet-stream','{location}',{file.stat().st_size},'test','READY',now());
        create table verification_claims(attempt text primary key);
        create function track_attempt() returns trigger language plpgsql as $$
        begin
            if new.lease_owner is not null and new.lease_owner is distinct from old.lease_owner then
                insert into verification_claims values(new.lease_owner);
            end if;
            return new;
        end $$;
        create trigger on_claim after update on spreadsheet_conversion_job for each row execute function track_attempt();
        """)


def completed(sql, attempts):
    def done():
        state = sql("select status from spreadsheet_conversion_job where resource_id='book'")
        require(state!="FAILED", "conversion failed")
        return state=="SUCCEEDED"

    wait(done, "conversion did not finish")
    require(sql("select count(*) from verification_claims")==str(attempts), "unexpected conversion attempt count")
    paths = sql("select storage_path from spreadsheet_conversion_part where resource_id='book'").splitlines()
    require(len(paths)==1 and "7264" in Path(paths[0]).read_text(), "missing or corrupt CSV output")


def verify(args, root, pg, sql):
    storage = root/"shared"
    storage.mkdir()
    env = dict(PATH=os.environ["PATH"], LANG="C.UTF-8", DATABASE_DRIVER="org.postgresql.Driver",
               DATABASE_URL=f"jdbc:postgresql://{LOCAL}:{pg['PGPORT']}/postgres", DATABASE_USERNAME=pg["PGUSER"],
               DATABASE_PASSWORD=pg["PGPASSWORD"], FINFLOW_STORAGE_ROOT=str(storage), FINFLOW_AUTH_DEFAULT_USERNAME=ACCOUNT,
               FINFLOW_AUTH_DEFAULT_PASSWORD=secrets.token_urlsafe(32), FINFLOW_AUTH_JWT_SECRET=secrets.token_urlsafe(48),
               WORKER_BASE_URL="http://127.0.0.1:1")
    with pair(root,args,env,"cold",pg,sql) as ports:
        _, cookie = request(ports[0],"/api/auth/login",{"username":ACCOUNT,"password":env["FINFLOW_AUTH_DEFAULT_PASSWORD"]})
        require(request(ports[1],"/api/auth/me",cookie=cookie)[0]["username"]==ACCOUNT, "cross-node session")
        spreadsheet(storage,sql)
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            list(pool.map(lambda port:request(port,CONVERT,{},cookie),ports))
        completed(sql,1)
        print("PASS concurrent empty-schema boot, singleton seeds, shared session and one real XLSX publication")
    # Simulate an old deployment with an interrupted conversion and no lease columns.
    sql("""create table shared_workspace(id integer primary key);
           insert into shared_workspace values(91);
           create table shared_workspace_member(id integer references shared_workspace);
           insert into shared_workspace_member values(91);
           create table shared_work_run(id integer references shared_workspace);
           insert into shared_work_run values(91);
           alter table spreadsheet_conversion_job drop column lease_owner, drop column lease_until;
           alter table spreadsheet_conversion_job disable trigger on_claim;
           update spreadsheet_conversion_job set status='RUNNING';
           alter table spreadsheet_conversion_job enable trigger on_claim;""")
    with node(root,args,env,"broken",broken=True) as (_,_,process,log):
        require(process.wait(timeout=120)!=0 and "请检查公司登录文件" in log.read_text(errors="replace"),
                "expected invalid SSO setup to abort initialization")
        require(sql(LOCKS)=="0", "startup lock survived failed initialization")
    print("PASS failed startup releases lock")
    with pair(root,args,env,"restart",pg,sql) as ports:
        completed(sql,2)
        require(sql("""select count(*) from shared_workspace join shared_workspace_member using(id)
                       join shared_work_run using(id) where id=91""")=="1","legacy data changed")
        for port in ports:
            require(request(port,CONVERT,cookie=cookie)[0]["status"]=="SUCCEEDED", "shared result after restart")
        print("PASS parallel restart, previous database migration, one interrupted conversion recovered")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java",default="java")
    parser.add_argument("--jar",type=Path,default=DEFAULT_JAR)
    args = parser.parse_args()
    require(os.geteuid()!=0, "Use an unprivileged account for initdb")
    require(args.jar.is_file(), "Build the Studio backend JAR first")
    for name in [args.java,"initdb","pg_ctl","psql"]:
        require(shutil.which(name), "Add "+name+" to PATH")
    with tempfile.TemporaryDirectory(prefix="studio-cluster-") as work:
        root=Path(work).resolve()
        with postgres(root) as (pg, sql):
            verify(args,root,pg,sql)


if __name__=="__main__":
    main()
