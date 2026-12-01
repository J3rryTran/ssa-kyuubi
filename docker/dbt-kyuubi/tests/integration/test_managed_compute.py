#
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#


"""Opt-in: creates real engines/tables. Use an isolated LDAP/Spark/Iceberg deployment."""
import importlib.machinery
import importlib.util
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import time
from uuid import uuid4

import pytest

pytestmark = [
    pytest.mark.integration,
    pytest.mark.skipif(os.environ.get("KYUUBI_MANAGED_E2E") != "1",
                       reason="Enable explicitly on an isolated deployment"),
]
ROOT = Path(__file__).resolve().parents[4]
WRAPPER = ROOT / "bin" / "kyuubi-managed-dbt"


def load_wrapper():
    loader = importlib.machinery.SourceFileLoader("managed_e2e_wrapper", str(WRAPPER))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


@pytest.fixture
def managed_project(tmp_path):
    for key in ("KYUUBI_NOTEBOOK_API_BASE", "KYUUBI_MANAGED_API_USER", "KYUUBI_MANAGED_API_PASSWORD",
                "KYUUBI_MANAGED_THRIFT_PASSWORD", "KYUUBI_USER", "DBT_ENV_SECRET_KYUUBI_DIRECT_PASSWORD",
                "KYUUBI_ENGINE_PROFILE_ID"):
        if not os.environ.get(key):
            pytest.fail("Missing E2E environment variable " + key)
    project = tmp_path / "project"
    shutil.copytree(Path(__file__).parent / "managed_compute", project)
    env = dict(os.environ)
    env["KYUUBI_DBT_TEST_SCHEMA"] = "p7b_" + uuid4().hex[:12]
    api = load_wrapper().NotebookApi(env["KYUUBI_NOTEBOOK_API_BASE"])
    api.login()
    return project, env, api


def create_job(api, env, selector):
    return api.request("POST", "/dbt-jobs", {
        "profileId": env["KYUUBI_ENGINE_PROFILE_ID"], "command": "run",
        "selector": selector, "threads": 2,
    })["jobId"]


def command(project, env, job):
    return [
        sys.executable, str(WRAPPER), "--api-base", env["KYUUBI_NOTEBOOK_API_BASE"], "--job-id", job,
        "--client-request-id", "e2e-" + uuid4().hex, "--project-dir", str(project),
        "--profiles-dir", str(project), "--target", "integration", "--dbt-executable", shutil.which("dbt"),
        "--artifacts-dir", str(project / "artifacts"),
    ]


def wait_released(api, attempt):
    deadline = time.monotonic() + int(os.environ.get("KYUUBI_MANAGED_CLEANUP_WAIT", "240"))
    while time.monotonic() < deadline:
        state = api.request("GET", "/dbt-job-attempts/" + attempt)
        if state.get("cleanupState") == "RELEASED":
            return state
        time.sleep(2)
    pytest.fail("JOB was not RELEASED within cleanup deadline: " + attempt)


def attempt_from(output):
    match = re.search(r"^run=[0-9a-f-]+ attempt=([0-9a-f-]+)", output, re.MULTILINE)
    assert match, output
    return match.group(1)


def read_report(env):
    from pyhive import hive
    conn = hive.connect(host=env.get("KYUUBI_HOST", "127.0.0.1"), port=int(env.get("KYUUBI_PORT", "10009")),
                        username=env["KYUUBI_USER"], password=env["DBT_ENV_SECRET_KYUUBI_DIRECT_PASSWORD"],
                        auth="LDAP", configuration={
                            "kyuubi.engine.profile.id": env["KYUUBI_ENGINE_PROFILE_ID"],
                            "spark.sql.defaultCatalog": env.get("KYUUBI_DEFAULT_CATALOG", "lakehouse"),
                        })
    try:
        cursor = conn.cursor()
        try:
            cursor.execute("SET spark.app.id")
            interactive_app = cursor.fetchone()[1]
            cursor.execute("REFRESH TABLE " + env["KYUUBI_DBT_TEST_SCHEMA"] + ".managed_report")
            cursor.execute("SELECT * FROM " + env["KYUUBI_DBT_TEST_SCHEMA"] + ".managed_report")
            return interactive_app, cursor.fetchall()
        finally:
            cursor.close()
    finally:
        conn.close()


def test_managed_sql_python_share_job_not_interactive_and_cleanup(managed_project):
    project, env, api = managed_project
    baseline = subprocess.run(["dbt", "run", "--select", "+managed_report", "--project-dir", str(project),
                               "--profiles-dir", str(project)], env=env, capture_output=True, text=True, timeout=600)
    assert baseline.returncode == 0, baseline.stdout + baseline.stderr
    interactive_app, baseline_rows = read_report(env)
    assert baseline_rows[0][0] == baseline_rows[0][1] == interactive_app
    initial = api.request("GET", "/engine-profiles/" + env["KYUUBI_ENGINE_PROFILE_ID"] + "/engine")
    result = subprocess.run(command(project, env, create_job(api, env, "+managed_report")),
                            env=env, capture_output=True, text=True, timeout=600)
    assert result.returncode == 0, result.stdout + result.stderr
    attempt = attempt_from(result.stdout)
    final = wait_released(api, attempt)
    assert final["workloadState"] == "SUCCEEDED"
    assert final["allocationId"] != initial["allocationId"]
    after_app, rows = read_report(env)
    assert after_app == interactive_app  # Interactive engine still works after JOB cleanup.
    assert rows[0][0] == rows[0][1] != interactive_app
    assert rows[0][2] == rows[0][3] == env.get("KYUUBI_EXPECTED_EFFECTIVE_USER", env["KYUUBI_USER"])
    print("P7B evidence: interactive_app={} job_app={} attempt={} allocation={} cleanup={}".format(
        interactive_app, rows[0][0], attempt, final["allocationId"], final["cleanupState"]))
    for artifact in (project / "artifacts").rglob("*"):
        if artifact.is_file():
            assert env["KYUUBI_MANAGED_THRIFT_PASSWORD"].encode() not in artifact.read_bytes()


def test_managed_model_failure_releases_job(managed_project):
    project, env, api = managed_project
    result = subprocess.run(command(project, env, create_job(api, env, "managed_failure")),
                            env=env, capture_output=True, text=True, timeout=600)
    assert result.returncode != 0
    final = wait_released(api, attempt_from(result.stdout))
    assert final["workloadState"] == "FAILED"
    assert final["exitCode"] != 0


def test_sigterm_cancels_job_and_returns_143(managed_project):
    project, env, api = managed_project
    process = subprocess.Popen(command(project, env, create_job(api, env, "managed_slow")),
                               env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    attempt = None
    try:
        # Wrapper flushes the durable identity before executing dbt.
        first = process.stdout.readline()
        attempt = attempt_from(first)
        deadline = time.monotonic() + 180
        while time.monotonic() < deadline:
            state = api.request("GET", "/dbt-job-attempts/" + attempt)
            if state.get("allocationState") == "ACTIVE":
                break
            assert process.poll() is None, process.stdout.read()
            time.sleep(1)
        else:
            pytest.fail("Scheduled engine did not become ACTIVE")
        process.send_signal(signal.SIGTERM)
        output, _ = process.communicate(timeout=60)
        assert process.returncode == 143, first + output
        final = wait_released(api, attempt)
        assert final["workloadState"] == "CANCELED"
    finally:
        if process.poll() is None:
            process.terminate()
            process.communicate(timeout=60)
        if attempt:
            try:
                api.request("POST", "/dbt-job-attempts/" + attempt + ":cancel", {})
            except RuntimeError:
                pass
