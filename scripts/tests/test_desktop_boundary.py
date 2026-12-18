"""Exercise the production guards without using any employee CLI or credentials."""
from pathlib import Path
import os
import runpy
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
boundary = runpy.run_path(str(ROOT / "scripts/check_welink_boundary.py"))
site = runpy.run_path(str(ROOT / "scripts/studio_site.py"))


class BoundaryTest(unittest.TestCase):
    def test_sources(self):
        self.assertEqual([], list(boundary["violations"](ROOT)))
        for code in ['new ProcessBuilder("welink")', 'Runtime.getRuntime().exec(args)']:
            self.assertFalse(boundary["java_ok"]("TeamDevices.java", code))
        for code in ["from subprocess import run as run_it\nrun_it(args)",
                     'import os\nos.system("welink list")', "import asyncio\nasyncio.create_subprocess_exec(cmd)"]:
            self.assertFalse(boundary["python_ok"]("meeting.py", code))
        self.assertFalse(boundary["python_ok"]("llm.py", 'import subprocess\nsubprocess.run(["WeLink"])'))

    def test_deployment(self):
        for spec in [dict(environment={"WELINK_CLI_PATH":"private"}), dict(command=["custom"]),
                     dict(volumes=[dict(type="bind",target="/home/user")]), dict(privileged=True)]:
            with self.assertRaises(site["Invalid"]):
                site["check_server_services"]({"java-api":spec},{})
        with tempfile.TemporaryDirectory() as tmp:
            env=Path(tmp)/"site.env"
            env.write_text("FINFLOW_WELINK_CLI=private")
            with self.assertRaises(site["Invalid"]):
                site["env_names"](env)

    def test_real_process_boundary(self):
        setup = ['import app', 'from teamops_bridge._desktop_boundary import enforce; enforce()']
        for path, init in zip(["worker-python", "scripts"],setup):
            env=dict(PATH=os.environ["PATH"],LANG="C.UTF-8",DATABUDDY_SERVER="worker")
            start = subprocess.run([sys.executable,"-B","-c",init],cwd=ROOT/path,
                                   env=dict(env,WELINK_CLI_PATH="private-credential"),capture_output=True)
            self.assertNotEqual(start.returncode,0)
            self.assertIn(b"desktop-only",start.stderr)
            self.assertNotIn(b"private-credential",start.stderr)
            code = init + """
import subprocess,sys,os
subprocess.run([sys.executable,'-c','pass'],check=True,env=os.environ)
for action in (lambda:subprocess.run(['welink','list']),lambda:os.system('welink list'),
               lambda:subprocess.run('WeLink-CLI.exe list',shell=True),
               lambda:subprocess.run(['/opt/local-agent','run'])):
    try: action()
    except PermissionError: continue
    raise AssertionError('desktop invocation escaped')
"""
            subprocess.run([sys.executable,"-B","-c",code],env=env,cwd=ROOT/path,check=True)
