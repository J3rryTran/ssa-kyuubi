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

import pytest
from dbt_common.exceptions import DbtRuntimeError

from dbt.adapters.kyuubi.connections import KyuubiCredentials


def credentials(parameters):
    values = {
        "schema": "dbt",
        "host": "kyuubi",
        "port": 10009,
        "user": "dbt-runner",
        "method": "thrift",
        "auth": "NONE",
        "server_side_parameters": parameters,
    }
    # dbt-core supplies the remaining dataclass fields through defaults. Constructing from the
    # dictionary keeps this test aligned with profiles.yml parsing rather than a Thrift mock.
    return KyuubiCredentials.from_dict(values)


def test_local_invocation_uses_interactive_without_unbound_run_id():
    result = credentials({"kyuubi.engine.profile.id": "profile-a"})
    assert "kyuubi.engine.profile.run.id" not in result.server_side_parameters


def test_unbound_run_id_is_rejected():
    with pytest.raises(DbtRuntimeError, match="Unbound run IDs"):
        credentials({"kyuubi.engine.profile.id": "profile-a", "kyuubi.engine.profile.run.id": "old"})


def test_managed_invocation_preserves_complete_binding_for_all_connections():
    parameters = {
        "kyuubi.engine.profile.id": "profile-a",
        "kyuubi.engine.profile.run.id": "run-a",
        "kyuubi.compute.attempt.id": "attempt-a",
        "kyuubi.compute.allocation.id": "allocation-a",
        "kyuubi.compute.binding.id": "binding-a",
        "kyuubi.compute.binding.token": "secret-a",
    }

    result = credentials(dict(parameters))

    assert result.server_side_parameters == {
        **parameters,
        "spark.sql.ansi.enabled": "false",
    }


def test_partial_managed_binding_is_rejected_before_open_session():
    with pytest.raises(DbtRuntimeError, match="Managed Kyuubi compute configuration is incomplete"):
        credentials(
            {
                "kyuubi.engine.profile.id": "profile-a",
                "kyuubi.compute.allocation.id": "allocation-a",
            }
        )

def test_wrapper_environment_is_shared_by_sql_and_python_credentials(monkeypatch):
    environment = {
        "KYUUBI_MANAGED_MODE": "1",
        "KYUUBI_ENGINE_PROFILE_ID": "profile-a",
        "KYUUBI_MANAGED_RUN_ID": "run-a",
        "KYUUBI_MANAGED_ATTEMPT_ID": "attempt-a",
        "KYUUBI_MANAGED_ALLOCATION_ID": "allocation-a",
        "KYUUBI_MANAGED_BINDING_ID": "binding-a",
        "KYUUBI_MANAGED_BINDING_TOKEN": "private-binding",
        "KYUUBI_MANAGED_RUNNER_USER": "runner",
        "KYUUBI_MANAGED_EFFECTIVE_USER": "alice",
        "KYUUBI_MANAGED_THRIFT_PASSWORD": "private-password",
    }
    for key, value in environment.items():
        monkeypatch.setenv(key, value)
    result = KyuubiCredentials.from_dict({
        "schema": "dbt", "host": "kyuubi", "method": "thrift", "auth": "LDAP",
        "server_side_parameters": {"kyuubi.engine.profile.id": "profile-a"},
    })
    assert result.user == "runner"
    assert result.password == "private-password"
    assert result.query_retries == 0
    assert result.server_side_parameters["kyuubi.session.proxy.user"] == "alice"
    assert result.server_side_parameters["kyuubi.compute.binding.token"] == "private-binding"
    assert result.server_side_parameters["kyuubi.compute.allocation.id"] == "allocation-a"
    assert "private" not in repr(result)
    assert "server_side_parameters" not in result._connection_keys()

    from dbt.adapters.kyuubi import python_submissions
    captured = []
    monkeypatch.setattr(python_submissions.hive, "connect", lambda **kw: captured.append(kw))
    helper = python_submissions.KyuubiThriftPythonJobHelper(
        {"config": {"materialized": "table"}}, result)
    helper._connect()
    assert captured[0]["configuration"] == result.server_side_parameters
    assert captured[0]["username"] == "runner"
    assert captured[0]["password"] == "private-password"


def test_managed_environment_cannot_fallback_to_interactive(monkeypatch):
    monkeypatch.setenv("KYUUBI_MANAGED_MODE", "1")
    monkeypatch.delenv("KYUUBI_MANAGED_BINDING_TOKEN", raising=False)
    with pytest.raises(DbtRuntimeError, match="environment is incomplete"):
        credentials({"kyuubi.engine.profile.id": "profile-a"})
