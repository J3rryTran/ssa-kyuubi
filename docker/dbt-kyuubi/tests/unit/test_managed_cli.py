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

import importlib.machinery
import importlib.util
import io
from pathlib import Path
import signal
from types import SimpleNamespace
from uuid import uuid4

import pytest


loader = importlib.machinery.SourceFileLoader(
    "standalone_managed_dbt", str(Path(__file__).resolve().parents[4] / "bin" / "kyuubi-managed-dbt"))
spec = importlib.util.spec_from_loader(loader.name, loader)
wrapper = importlib.util.module_from_spec(spec)
loader.exec_module(wrapper)


def launch():
    return {
        "runId": str(uuid4()), "attemptId": str(uuid4()), "allocationId": str(uuid4()),
        "profileId": str(uuid4()), "runnerUser": "runner", "effectiveUser": "alice",
        "bindingId": str(uuid4()), "bindingToken": "private-binding",
        "threads": 2, "heartbeatIntervalMillis": 1000,
        "commandArguments": ["build", "--select", "+model+"],
    }


def test_environment_never_leaks_api_credentials_or_requires_generated_profiles():
    data = launch()
    env = wrapper.launch_environment(data, {
        "KYUUBI_MANAGED_THRIFT_PASSWORD": "runner-secret",
        "KYUUBI_MANAGED_API_PASSWORD": "human-secret",
        "KYUUBI_MANAGED_API_BEARER_TOKEN": "human-token",
        "PATH": "/bin",
    })
    assert "KYUUBI_MANAGED_API_PASSWORD" not in env
    assert "KYUUBI_MANAGED_API_BEARER_TOKEN" not in env
    assert env["KYUUBI_MANAGED_MODE"] == "1"
    assert env["KYUUBI_MANAGED_ALLOCATION_ID"] == data["allocationId"]
    assert env["DBT_ENV_SECRET_KYUUBI_BINDING"] == "private-binding"
    assert env["DBT_ENV_SECRET_KYUUBI_PASSWORD"] == "runner-secret"
    assert env["DBT_ENV_SECRET_KYUUBI_DIRECT_PASSWORD"] == "runner-secret"
    assert env["KYUUBI_USER"] == "runner"


@pytest.mark.parametrize("change", [
    {"commandArguments": ["run", "--vars", "secret"]},
    {"threads": 0}, {"threads": True}, {"heartbeatIntervalMillis": 0},
    {"bindingToken": ""}, {"attemptId": "not-a-uuid"},
])
def test_invalid_launch_never_starts_dbt(change):
    with pytest.raises(wrapper.ApiError):
        wrapper.launch_environment({**launch(), **change}, {"KYUUBI_MANAGED_THRIFT_PASSWORD": "secret"})


def setup_main(monkeypatch, tmp_path, duplicate=False, unknown_complete=False):
    (tmp_path / "dbt_project.yml").write_text("name: test\nversion: '1'\n", encoding="utf-8")
    data = launch()
    data["state"] = "PREPARED"
    calls = []
    class Api:
        def __init__(self, base):
            pass
        def login(self):
            pass
        def request(self, method, path, body=None):
            calls.append((method, path, body))
            if path.endswith(":prepare-managed-cli"):
                return data
            if path.endswith(":launch"):
                if duplicate:
                    raise wrapper.ApiError("conflict", 409)
                return data
            if path.endswith(":complete"):
                if unknown_complete and sum(p.endswith(":complete") for _, p, _ in calls) == 1:
                    raise wrapper.ApiError("unknown")
                return {"workloadState": "SUCCEEDED", "cleanupState": "PENDING"}
            return {}
    args = SimpleNamespace(api_base="http://notebook/api/v1", job_id=str(uuid4()),
                           retry_attempt_id=None, client_request_id="stable-key",
                           project_dir=str(tmp_path))
    monkeypatch.setattr(wrapper, "NotebookApi", Api)
    monkeypatch.setattr(wrapper, "parse_args", lambda: args)
    monkeypatch.setenv("KYUUBI_MANAGED_THRIFT_PASSWORD", "secret")
    return calls


def test_duplicate_launch_does_not_run_or_cancel_winning_wrapper(monkeypatch, tmp_path):
    calls = setup_main(monkeypatch, tmp_path, duplicate=True)
    monkeypatch.setattr(wrapper, "execute_dbt", lambda *a: pytest.fail("Must not execute twice"))
    with pytest.raises(wrapper.ApiError, match="already claimed"):
        wrapper.main()
    assert not any(path.endswith(":cancel") for _, path, _ in calls)


def test_unknown_completion_retries_exact_payload_not_the_dbt_process(monkeypatch, tmp_path):
    calls = setup_main(monkeypatch, tmp_path, unknown_complete=True)
    executed = []
    def execute(*args):
        executed.append(True)
        return 0, "SUCCEEDED", None
    monkeypatch.setattr(wrapper, "execute_dbt", execute)
    assert wrapper.main() == 0
    completions = [body for _, path, body in calls if path.endswith(":complete")]
    assert len(executed) == 1
    assert len(completions) == 2
    assert completions[0] == completions[1]


@pytest.mark.parametrize("returncode, expected", [(0, "SUCCEEDED"), (2, "FAILED"), (-15, "FAILED")])
def test_child_exit_and_output_are_bounded_and_redacted(monkeypatch, tmp_path, capsys, returncode, expected):
    data = launch()
    monkeypatch.setenv("KYUUBI_MANAGED_THRIFT_PASSWORD", "runner-secret")
    commands = []
    class Process:
        pid = 123
        stdout = io.StringIO("private-binding runner-secret\n")
        returncode = None
        def poll(self):
            return self.returncode
        def wait(self, timeout=None):
            self.returncode = returncode
            return returncode
    def spawn(command, **kwargs):
        commands.append((command, kwargs))
        return Process()
    monkeypatch.setattr(wrapper.subprocess, "Popen", spawn)
    args = SimpleNamespace(artifacts_dir=str(tmp_path), project_dir=str(tmp_path),
                           profiles_dir=str(tmp_path), dbt_executable="dbt", target="scheduled")
    code, outcome, invocation = wrapper.execute_dbt(args, data, None, "/attempt")
    assert outcome == expected
    assert code == (143 if returncode == -15 else returncode)
    assert invocation is None
    output = capsys.readouterr().out
    assert "private-binding" not in output and "runner-secret" not in output
    command, options = commands[0]
    assert command[command.index("--threads") + 1] == "2"
    assert "--target-path" in command and "--log-path" in command
    assert options["start_new_session"] is True


def test_sigint_is_forwarded_to_group_and_recorded_as_cancel(monkeypatch, tmp_path):
    data = launch()
    monkeypatch.setenv("KYUUBI_MANAGED_THRIFT_PASSWORD", "runner-secret")
    sent = []
    class Process:
        pid = 456
        stdout = io.StringIO("")
        returncode = None
        def poll(self):
            return self.returncode
        def wait(self, timeout=None):
            signal.raise_signal(signal.SIGINT)
            self.returncode = -2
            return -2
    monkeypatch.setattr(wrapper.subprocess, "Popen", lambda *a, **k: Process())
    monkeypatch.setattr(wrapper.os, "killpg", lambda pid, sig: sent.append((pid, sig)))
    args = SimpleNamespace(artifacts_dir=str(tmp_path), project_dir=str(tmp_path),
                           profiles_dir=str(tmp_path), dbt_executable="dbt", target=None)
    code, outcome, _ = wrapper.execute_dbt(args, data, None, "/attempt")
    assert (code, outcome) == (130, "CANCELED")
    assert (456, signal.SIGINT) in sent

def test_heartbeat_failure_stops_process_group_and_cannot_report_success(monkeypatch, tmp_path):
    import subprocess
    import time
    data = launch()
    monkeypatch.setenv("KYUUBI_MANAGED_THRIFT_PASSWORD", "runner-secret")
    sent = []
    class Api:
        def request(self, *args):
            raise wrapper.ApiError("heartbeat rejected", 409)
    class Process:
        pid = 789
        stdout = io.StringIO("")
        returncode = None
        def poll(self):
            return self.returncode
        def wait(self, timeout=None):
            if sent:
                self.returncode = -15
                return -15
            time.sleep(0.01)
            raise subprocess.TimeoutExpired("fake-dbt", timeout)
    monkeypatch.setattr(wrapper.subprocess, "Popen", lambda *a, **k: Process())
    monkeypatch.setattr(wrapper.os, "killpg", lambda pid, sig: sent.append((pid, sig)))
    args = SimpleNamespace(artifacts_dir=str(tmp_path), project_dir=str(tmp_path),
                           profiles_dir=str(tmp_path), dbt_executable="dbt", target=None)
    code, outcome, _ = wrapper.execute_dbt(args, data, Api(), "/attempt")
    assert code != 0 and outcome == "FAILED"
    assert (789, signal.SIGTERM) in sent
