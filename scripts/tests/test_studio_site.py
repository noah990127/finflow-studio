"""Exercise Studio site isolation using real Git worktrees and Docker Compose rendering."""
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
TOOL = ROOT / "scripts/studio_site.py"
spec = importlib.util.spec_from_file_location("studio_site", TOOL)
site = importlib.util.module_from_spec(spec)
spec.loader.exec_module(site)


class PersonalConnectorTest(unittest.TestCase):
    def test_personal_before_membership_and_no_config_mutation(self):
        channel = dict(wetaskToken=secrets.token_hex(32), wetaskTaskBaseUrl="https://work.example/items/",
                       people={"employee": {"employeeId": "007"}})
        policy = dict(tenants={}, personalWeTask=channel)
        original = json.dumps(policy)
        site.validate_connectors(policy)
        self.assertEqual(json.dumps(policy), original)
        policy["tenants"]["north"] = dict(wetaskToken=secrets.token_hex(32))
        channel["sharedTenants"] = ["north"]
        site.validate_connectors(policy)
        self.assertEqual(channel["sharedTenants"], ["north"])

    def test_only_approved_routes_tokens_and_mappings(self):
        team = dict(wetaskToken=secrets.token_hex(32))
        tenants = dict(north=team, south=dict(outlookToken=secrets.token_hex(32)))
        channel = dict(wetaskToken=secrets.token_hex(32))
        for invalid in (None, {}, team, dict(channel, wetaskTaskBaseUrl="http://plain.example/"),
                        dict(channel, wetaskWorkspace=True), dict(channel, outlookToken=secrets.token_hex(32)),
                        dict(channel, people={"a": {"employeeId":"007"}, "b": {"employeeId":"007"}}),
                        *(dict(channel, sharedTenants=value) for value in (
                            ["missing"], ["personal"], ["north", "north"], ["south"], "north", [[]], [None]))):
            with self.assertRaises(site.Invalid):
                site.validate_connectors(dict(tenants=tenants, personalWeTask=invalid))
        with self.assertRaises(site.Invalid):
            site.validate_connectors(dict(tenants={"personal": team}))


class SiteTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.dir = self.root / "private site"
        self.env = self.dir / "site.env"
        self.file = self.dir / "site.json"
        self.secret = secrets.token_hex(48)
        self.cli("init", "--project", "local-acceptance", "--new")
        self.manifest = json.loads(self.file.read_text())

    def cli(self, action, *args, ok=True, script=TOOL):
        env = dict(os.environ, COMPOSE_PROJECT_NAME="wrong", OPENAI_API_KEY=self.secret,
                   COMPOSE_FILE="/nonexistent", FINFLOW_AUTH_SECURE_COOKIE="false")
        cmd = [sys.executable, "-B", script, action, "--site", self.dir, *args]
        run = subprocess.run(cmd, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             text=True, timeout=30)
        self.assertNotIn(self.secret,run.stdout)
        self.assertEqual(run.returncode==0,ok,run.stdout)
        return run.stdout

    def save(self):
        self.file.write_text(json.dumps(self.manifest))

    def add(self, field, value):
        self.manifest["files"][field] = field
        (self.dir/field).write_text(value if isinstance(value,str) else json.dumps(value))
        self.save()

    @unittest.skipUnless(shutil.which("docker"), "Docker Compose required")
    def test_one_site_model_and_existing_endpoint_restrictions(self):
        self.env.write_text(self.env.read_text().replace("AGENT_ENABLED=false","AGENT_ENABLED=true")
                            .replace("AGENT_RUNTIME=codex-cli","AGENT_RUNTIME=opencode")
                            .replace("OPENCODE_MODEL=","OPENCODE_MODEL=corp/chat"))
        self.cli("check",ok=False)
        provider = {"options":{"baseURL":"https://gateway.corp.example/v1", "apiKey":self.secret}}
        self.add("opencodeProvider",{"provider":{"corp":provider}})
        self.cli("check")
        self.env.write_text(self.env.read_text()+"\nFINFLOW_TEAMOPS_EXECUTION_MODEL_BASE_URL=https://gateway.corp.example/v1\n")
        self.cli("check")
        for bad in ("http://gateway.corp.example/v1", "https://other.corp.example", "https://test@corp.example"):
            self.add("opencodeProvider",{"provider":{"corp":{"options":{"baseURL":bad,"apiKey":self.secret}}}})
            self.cli("check",ok=False)
        self.add("opencodeProvider",{"provider":{"corp":dict(provider,api="https://other.corp.example")}})
        self.cli("check",ok=False)
        provider["models"]={"chat":{"provider":{"api":"https://other.corp.example"}}}
        self.add("opencodeProvider",{"provider":{"corp":provider}})
        self.cli("check",ok=False)

    def test_no_clobber_and_no_secret_output(self):
        before = self.env.read_bytes()
        self.cli("init", "--project", "new", "--new", ok=False)
        self.assertEqual(before,self.env.read_bytes())
        self.assertEqual(self.env.stat().st_mode & 0o777, 0o600)
        self.assertNotIn(b"CHANGE_ME",before)
        self.file.write_text('{"version":1,"version":1,"secret":"' + self.secret + '"}')
        self.cli("check",ok=False)
        self.manifest["requires"] = ["welink-cli/v2"]
        self.save()
        self.cli("check",ok=False)

    def test_sensitive_config_stays_outside_product(self):
        with self.assertRaises(site.Invalid):
            site.external(ROOT/"deploy/new-test-site")
        self.manifest["files"]["portals"] = "../external"
        self.save()
        self.cli("check",ok=False)
        self.manifest["files"]["portals"] = "escape"
        (self.dir / "escape").symlink_to(self.root/"other")
        self.save()
        self.cli("check",ok=False)
        self.env.write_text("DOCKER_HOST=" + self.secret)
        self.manifest["files"] = {}
        self.save()
        self.cli("check",ok=False)

    @unittest.skipUnless(shutil.which("docker"), "Needs Docker Compose")
    def test_lock_requires_explicit_changes_without_pinning_values(self):
        self.add("portals",dict(version=1,links=dict(wetask="https://corp.example/connect")))
        self.cli("pin")
        path = self.dir/"site.lock.json"
        before = path.read_bytes()
        self.assertNotIn(b"corp.example", before)
        self.assertEqual(0o600, path.stat().st_mode & 0o777)
        self.add("portals",dict(version=1,links=dict(wetask="https://corp.example/authorize")))
        self.cli("check")
        self.manifest["project"] = "other"
        self.save()
        self.cli("check",ok=False)
        self.manifest["project"] = "local-acceptance"
        self.manifest["requires"] = ["studio-site/v1","company-portals/v1"]
        self.save()
        self.cli("check",ok=False)
        self.manifest["requires"] = ["studio-site/v1"]
        self.manifest["files"] = {}
        self.save()
        self.cli("pin",ok=False)
        self.cli("check",ok=False)
        self.assertEqual(before,path.read_bytes())
        self.cli("pin","--replace")
        self.assertEqual([],json.loads(path.read_bytes())["files"])
        self.cli("check")

    @unittest.skipUnless(shutil.which("docker"), "Needs Docker Compose")
    def test_reject_remote_daemon_and_require_lock_before_deploy(self):
        self.cli("deploy", ok=False)
        previous = os.environ.get("DOCKER_HOST")
        try:
            os.environ["DOCKER_HOST"] = "tcp://example.invalid:2375"
            self.cli("check","--live",ok=False)
            self.cli("status",ok=False)
        finally:
            if previous is None:
                os.environ.pop("DOCKER_HOST",None)
            else:
                os.environ["DOCKER_HOST"] = previous

    @unittest.skipUnless(os.environ.get("STUDIO_TEST_LOCAL_DOCKER")=="1", "Opt in for throwaway local Docker volumes")
    def test_real_local_volume_ownership_and_bootstrap(self):
        project = "site-test-"+secrets.token_hex(14)
        self.dir = self.root/"new-site"
        self.cli("init","--project",project,"--new")
        self.cli("check","--live")
        d = site.Deployment(self.dir)
        d.select_engine()

        def provision(key, owner):
            name = project+"_"+key
            self.assertNotIn(name,d.docker("volume","ls","-q").splitlines())
            self.assertEqual(name, d.docker("volume","create","--label","com.docker.compose.project="+owner,
                                           "--label","com.docker.compose.volume="+key,name))
            self.addCleanup(d.docker,"volume","rm",name)
        provision("postgres-data", project)
        self.cli("check","--live",ok=False)
        self.dir = self.root/"upgrade"
        self.cli("init","--project",project,"--from-env",str(self.env))
        self.cli("check","--live",ok=False)
        provision("objects",project)
        provision("api-data",project)
        self.cli("check","--live")
        project = "other-site-test-"+secrets.token_hex(14)
        self.dir = self.root/"mismatched"
        self.cli("init","--project",project,"--from-env",str(self.env))
        for key in ("postgres-data","objects","api-data"):
            provision(key,"different" if key=="objects" else project)
        self.cli("check","--live",ok=False)

    def test_import_and_preserve_existing_values(self):
        original = self.root/"existing"
        original.write_text("DATABASE_PASSWORD="+self.secret+"\n")
        self.dir = self.root/"other"
        self.cli("init","--project","corp","--from-env",str(original))
        self.assertEqual(original.read_bytes(), (self.dir/"site.env").read_bytes())
        self.assertEqual("corp",json.loads((self.dir/"site.json").read_text())["project"])

    def test_identity_mixup_and_secret_conflict(self):
        login = dict(issuer="https://id.company.example",clientId="studio")
        self.add("oidc",login)
        record = dict(subject="s1",username="employee1",adoptExisting=False)
        self.add("identities",dict(login,version=1,identities=[record],clientId="wrong"))
        self.cli("check",ok=False)
        self.add("identities",dict(login,version=1,identities=[record,record]))
        self.cli("check",ok=False)
        self.add("mail",dict(apiKey=self.secret))
        with self.assertRaises(site.Invalid):
            site.validate_files({"mail":self.dir/"mail"})

    def test_staged_upgrade_leaves_uncommitted_changes_and_external_config_intact(self):
        tree = self.root / "source"
        (tree/"scripts").mkdir(parents=True)
        def git(*cmd):
            return subprocess.check_output(["git","-C",tree,"-c","user.name=Test",
                "-c","user.email=test@example.invalid",*cmd],text=True).strip()
        git("init","-q")
        shutil.copy(TOOL,tree/"scripts")
        (tree/"VERSION").write_text("v1")
        git("add",".")
        git("commit","-qm","base")
        before = git("rev-parse","HEAD")
        (tree/"VERSION").write_text("v2")
        git("commit","-qam","candidate")
        commit = git("rev-parse","HEAD")
        git("checkout","-q","--detach",before)
        (tree/"VERSION").write_text("private changes")
        (tree/"untracked").write_text(self.secret)
        old = git("status","--porcelain")
        expected = self.env.read_bytes()
        dest = self.root / "next"
        args = ("--revision",commit,"--destination",str(dest))
        self.cli("stage",*args,script=tree/"scripts/studio_site.py")
        self.cli("stage",*args,script=tree/"scripts/studio_site.py",ok=False)
        self.assertEqual((dest/"VERSION").read_text(),"v2")
        self.assertEqual(git("status","--porcelain"),old)
        self.assertEqual(git("rev-parse","HEAD"),before)
        self.assertEqual((tree/"untracked").read_text(),self.secret)
        self.assertEqual((tree/"VERSION").read_text(),"private changes")
        self.assertEqual(self.env.read_bytes(),expected)
        self.assertFalse((dest/"untracked").exists())

    @unittest.skipUnless(shutil.which("docker") and shutil.which("openssl"), "Needs Docker Compose and OpenSSL")
    def test_all_services_render_only_their_own_files_and_detect_rotation(self):
        import base64
        self.cli("check")
        subprocess.run(["openssl","req","-x509","-newkey","rsa:2048","-nodes","-days","1",
                        "-subj","/CN=localhost","-addext","subjectAltName=DNS:localhost",
                        "-keyout",self.dir/"key","-out",self.dir/"cert"],
                       check=True, capture_output=True)
        self.manifest["files"].update(bridgeCert="cert",bridgeKey="key")
        connectors = dict(wetaskWorkspace=True, wetaskTaskBaseUrl="https://tasks.corp.example/issues/",
                          wetaskTeamFiles=True, outlookMinutesAttachment=True,
                          wetaskToken=secrets.token_hex(32), outlookToken=secrets.token_hex(32),
                          people=dict(employee=dict(employeeId="E-1",email="employee@corp.example")),
                          projects=dict(team="TASK-1"), wetaskProjects={"TASK-2":"第二项目"})
        self.add("connectors",dict(tenants=dict(test=connectors)))
        mail = dict(version=1, provider="internal-https", endpoint="https://notify.corp.example/v1/notifications",
                    apiKey=secrets.token_hex(32), workspaceUrl="https://studio.corp.example/#/team",
                    tenants=dict(test=dict(approvedSince="2026-01-01T00:00:00Z",
                                           recipients=dict(employee="employee@corp.example"))))
        mail["from"] = "notify@corp.example"
        self.add("mail",mail)
        self.add("portals",dict(version=1,links=dict(wetask="https://corp.example/connect")))
        public = subprocess.check_output(["openssl","pkey","-in",self.dir/"key","-pubout","-outform","DER"])
        binding = dict(issuer="https://id.company.example",clientId="studio")
        login = dict(binding, clientSecret=secrets.token_urlsafe(32), publicKey=base64.b64encode(public).decode(),
                     authorizationEndpoint="https://id.company.example/authorize",
                     tokenEndpoint="https://id.company.example/token",
                     redirectUri="https://studio.corp.example/api/auth/sso/callback")
        person = dict(username="employee",subject="s1",adoptExisting=False, employeeId="00071", displayName="员工甲")
        roster = dict(binding, version=1, identities=[person])
        self.add("oidc",login)
        self.add("identities",roster)
        self.add("openaiKey",self.secret)
        task = dict(executable="/opt/studio/task-adapter",
                    projects=dict(team=dict(alias="wetask",workspaceId="TASK-1",writeFields=[])))
        self.add("taskCli",task)
        self.add("taskProgram","#!/bin/sh\nexit 64\n")
        (self.dir/"taskProgram").chmod(0o755)
        packages = self.dir/"packages"
        packages.mkdir()
        archive = packages/"databuddy-local-agent-linux-amd64.zip"
        with zipfile.ZipFile(archive,"w") as z:
            z.write(ROOT/"local-agent/README.md","README.md")
        manifest = (hashlib.sha256(archive.read_bytes()).hexdigest()+"  "+archive.name+"\n").encode()
        (packages/"SHA256SUMS").write_bytes(manifest)
        self.manifest["files"]["devicePackages"] = "packages"
        self.save()
        with self.env.open("a") as out:
            out.write("\nFIXED_MODEL_PROVIDER=openai\nFINFLOW_CREW_MODEL_BASE_URL=https://llm.corp.example/v1\n")
            out.write("FINFLOW_TEAMOPS_DEVICE_MANIFEST_SHA256="+hashlib.sha256(manifest).hexdigest()+"\n")
        self.env.write_text(self.env.read_text().replace("model-gateway.example.internal","llm.corp.example")
                            .replace("REPLACE_WITH_APPROVED_MODEL","approved"))
        self.cli("check")
        # The trusted pointer is outside the package mount. The digest and bind
        # change together without editing corporate site.env on every release.
        old_env = self.env.read_text()
        self.manifest["files"]["devicePackages"] = "desktop/current.json"
        self.save()
        channel = self.dir/"desktop"
        dest = channel/"releases"/"build1"/"packages"
        dest.parent.mkdir(parents=True)
        packages.rename(dest)
        pointer = channel/"current.json"
        record = dict(version=1,release="build1",sha256=hashlib.sha256(manifest).hexdigest(),previous=None)
        pointer.write_text(json.dumps(record))
        pointer.chmod(0o600)
        self.cli("check",ok=False)  # conflicting legacy digest
        self.env.write_text("\n".join(line for line in old_env.splitlines()
                                      if not line.startswith("FINFLOW_TEAMOPS_DEVICE_MANIFEST_SHA256="))+"\n")
        self.cli("check")
        pointer.write_text(json.dumps(dict(record,sha256="0"*64)))
        self.cli("check",ok=False)
        dest.rename(packages)
        self.manifest["files"]["devicePackages"] = "packages"
        self.save()
        self.env.write_text(old_env)
        for field, bad in [
            ("oidc", binding), ("oidc", dict(login, publicKey="invalid")),
            ("oidc", dict(login, identities=[person])), ("oidc", dict(login, redirectUri=login["issuer"])),
            ("identities", dict(roster, clientId="other")), ("identities", dict(roster, identities=[])),
            ("identities", dict(roster, identities=[dict(person, username="ADMIN")])),
            ("identities", dict(roster, identities=[dict(person, employeeId=71)])),
            ("identities", dict(roster, identities=[person,dict(person,username="other",subject="s2")])),
            ("identities", dict(roster, identities=[person, dict(person, username="Employee",subject="s2")])),
            ("mail", dict(version=1, provider="internal-https")), ("mail", dict(mail, tenants={})),
            ("mail", dict(mail, endpoint="https://notify.corp.example/send")),
            ("taskCli", dict(executable=task["executable"])),
            ("taskCli", dict(task, projects=dict(team=dict(task["projects"]["team"], writeFields=["*"])))),
            ("connectors", dict(tenants=dict(test=dict(connectors, welinkToken=connectors["outlookToken"])))),
            ("connectors", dict(tenants=dict(test=dict(connectors, chatEnabled=True)))),
            ("connectors", dict(tenants=dict(test=dict(connectors, wetaskWorkspace=False)))),
            ("connectors", dict(tenants=dict(test=dict(connectors, wetaskTaskBaseUrl="http://tasks.example/")))),
            ("connectors", dict(tenants=dict(test=dict(connectors, wetaskTaskBaseUrl="https://bob@tasks.example/")))),
            ("connectors", dict(tenants=dict(test=dict(connectors, wetaskWorkspace="true")))),
            ("connectors", dict(tenants=dict(test=dict(connectors, wetaskTeamFiles=1)))),
            ("connectors", dict(tenants=dict(test=dict(wetaskTeamFiles=True, wetaskToken=connectors["wetaskToken"])))),
            ("connectors", dict(tenants=dict(test=dict(connectors, outlookMinutesAttachment="true")))),
            ("connectors", dict(tenants=dict(test=dict(outlookMinutesAttachment=True, wetaskToken=connectors["wetaskToken"])))),
            ("connectors", dict(tenants=dict(test=dict(wetaskWorkspace=True, outlookToken=connectors["outlookToken"])))),
            ("connectors", dict(tenants=dict(test=dict(connectors, people=dict(employee=dict(employeeId="E")))))),
            ("connectors", dict(tenants=dict(test=dict(connectors, projects=dict(team="TASK-2"))))),
        ]:
            with self.subTest(field=field):
                original = (self.dir / field).read_bytes()
                try:
                    self.add(field, bad)
                    self.cli("check", ok=False)
                finally:
                    (self.dir / field).write_bytes(original)
        del self.manifest["files"]["identities"]
        self.add("oidc", dict(login, identities=[]))
        self.cli("check", ok=False)
        self.add("oidc", dict(login, identities=[person]))
        self.cli("check")
        self.add("oidc", login)
        self.add("identities", roster)
        unexpected = packages / "nested"
        unexpected.symlink_to(self.env)
        self.cli("check",ok=False)
        unexpected.unlink()
        original = archive.read_bytes()
        archive.write_bytes(original+b"corrupt")
        self.cli("check",ok=False)
        archive.write_bytes(original)
        instance = site.Deployment(self.dir)
        services = json.loads(instance.compose("config","--format","json"))["services"]
        mounted = {name:{v["target"] for v in service.get("volumes", [])}
                   for name,service in services.items()}
        self.assertEqual({site.JAVA}, {n for n,v in mounted.items() if "/opt/databuddy/auth/oidc.json" in v})
        self.assertEqual({site.WORKER}, {n for n,v in mounted.items() if "/run/secrets/openai-key" in v})
        self.assertEqual({site.BRIDGE}, {n for n,v in mounted.items() if "/etc/nginx/tls/server.key" in v})
        self.assertEqual(services[site.JAVA]["environment"]["FINFLOW_TEAMOPS_MAIL_REQUIRE_INTERNAL"],"true")
        self.assertNotIn(self.secret, json.dumps(services))
        previous = json.loads(instance.overlay)["services"]
        self.add("openaiKey",secrets.token_hex(44))
        current = json.loads(site.Deployment(self.dir).overlay)["services"]
        self.assertNotEqual(previous[site.WORKER]["labels"], current[site.WORKER]["labels"])
        self.assertEqual(previous[site.JAVA]["labels"], current[site.JAVA]["labels"])
        self.env.write_text(self.env.read_text().replace("OPENAI_API_KEY=","OPENAI_API_KEY="+self.secret))
        self.cli("check",ok=False)
        self.env.write_text(self.env.read_text().replace(self.secret,"").replace("llm.corp.example","api.openai.com"))
        self.cli("check",ok=False)
        self.env.write_text("DATABASE_PASSWORD=" + self.secret)
        self.cli("check",ok=False)


if __name__=="__main__":
    unittest.main()
