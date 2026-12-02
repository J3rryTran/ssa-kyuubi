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

import logging
import os
import re
from dataclasses import dataclass
from typing import List, Optional

from dbt.adapters.spark.connections import SparkConnectionManager, SparkCredentials
from dbt_common.exceptions import DbtRuntimeError


logger = logging.getLogger(__name__)

_QUOTED_IDENTIFIER = r"`(?:``|[^`])+`"
_PLAIN_IDENTIFIER = r"[A-Za-z_][A-Za-z0-9_$-]*"
_RELATION = (
    rf"(?:{_QUOTED_IDENTIFIER}|{_PLAIN_IDENTIFIER})"
    rf"(?:\.(?:{_QUOTED_IDENTIFIER}|{_PLAIN_IDENTIFIER}))*"
)
_RELATION_AFTER_SQL_KEYWORD = re.compile(
    rf"\b(?:from|table|using)\s+({_RELATION})",
    re.IGNORECASE,
)
_DBT_TEMP_IDENTIFIER = re.compile(r".+__dbt_tmp(?:_[A-Za-z0-9_]+)?$")
_RUN_ID_KEY = "kyuubi.engine.profile.run.id"
_MANAGED_COMPUTE_KEYS = {
    "kyuubi.engine.profile.id",
    _RUN_ID_KEY,
    "kyuubi.compute.attempt.id",
    "kyuubi.compute.allocation.id",
    "kyuubi.compute.binding.id",
    "kyuubi.compute.binding.token",
}
_MANAGED_COMPUTE_SELECTOR_KEYS = _MANAGED_COMPUTE_KEYS - {
    "kyuubi.engine.profile.id",
    _RUN_ID_KEY,
}


@dataclass
class KyuubiCredentials(SparkCredentials):
    """Standalone credentials: direct CLI is interactive; managed CLI preserves one JOB binding."""

    def __post_init__(self) -> None:
        super().__post_init__()
        parameters = self.server_side_parameters
        environment = {
            "kyuubi.engine.profile.id": "KYUUBI_ENGINE_PROFILE_ID",
            _RUN_ID_KEY: "KYUUBI_MANAGED_RUN_ID",
            "kyuubi.compute.attempt.id": "KYUUBI_MANAGED_ATTEMPT_ID",
            "kyuubi.compute.allocation.id": "KYUUBI_MANAGED_ALLOCATION_ID",
            "kyuubi.compute.binding.id": "KYUUBI_MANAGED_BINDING_ID",
            "kyuubi.compute.binding.token": "KYUUBI_MANAGED_BINDING_TOKEN",
        }
        managed_env = os.environ.get("KYUUBI_MANAGED_MODE") == "1"
        if not managed_env and any(os.environ.get(environment[key]) for key in _MANAGED_COMPUTE_SELECTOR_KEYS):
            raise DbtRuntimeError("Managed Kyuubi environment requires KYUUBI_MANAGED_MODE=1")
        if managed_env:
            required = list(environment.values()) + [
                "KYUUBI_MANAGED_RUNNER_USER",
                "KYUUBI_MANAGED_EFFECTIVE_USER",
                "KYUUBI_MANAGED_THRIFT_PASSWORD",
            ]
            if any(not os.environ.get(key, "").strip() for key in required):
                raise DbtRuntimeError("Managed Kyuubi environment is incomplete")
            if self.method != "thrift" or (self.auth or "").upper() != "LDAP":
                raise DbtRuntimeError("Managed Kyuubi requires method: thrift and auth: LDAP")
            for key, env_key in environment.items():
                value = os.environ[env_key]
                if key in parameters and parameters[key] != value:
                    raise DbtRuntimeError("Managed Kyuubi identity conflicts with the dbt target")
                parameters[key] = value
            effective = os.environ["KYUUBI_MANAGED_EFFECTIVE_USER"]
            for key in ("hive.server2.proxy.user", "kyuubi.session.proxy.user"):
                if key in parameters and parameters[key] != effective:
                    raise DbtRuntimeError("Managed Kyuubi effective user conflicts with the dbt target")
            parameters["kyuubi.session.proxy.user"] = effective
            self.user = os.environ["KYUUBI_MANAGED_RUNNER_USER"]
            self.password = os.environ["KYUUBI_MANAGED_THRIFT_PASSWORD"]
            # Retrying a lost SQL operation could repeat side effects. A workload retry is a new attempt.
            self.query_retries = 0
            self.connect_retries = 0
            self.retry_all = False
        selected = _MANAGED_COMPUTE_SELECTOR_KEYS.intersection(parameters)
        if selected:
            if any(not str(parameters.get(key, "")).strip() for key in _MANAGED_COMPUTE_KEYS):
                raise DbtRuntimeError("Managed Kyuubi compute configuration is incomplete")
            return
        if _RUN_ID_KEY in parameters:
            raise DbtRuntimeError("Unbound run IDs are unsupported; use the managed dbt wrapper")
        # A direct invocation sends Profile ID only. Gateway chooses/reuses its interactive allocation.

    def __repr__(self) -> str:
        return "KyuubiCredentials(credentials=REDACTED)"

    @property
    def type(self) -> str:
        return "kyuubi"


class KyuubiConnectionManager(SparkConnectionManager):
    TYPE = "kyuubi"

    @staticmethod
    def incremental_temp_relations(sql: str) -> List[str]:
        """Return safe relation tokens ending in dbt's incremental temporary suffix."""

        relations = []
        for match in _RELATION_AFTER_SQL_KEYWORD.finditer(sql):
            relation = match.group(1)
            identifier = relation.rsplit(".", 1)[-1]
            if identifier.startswith("`"):
                identifier = identifier[1:-1].replace("``", "`")
            if _DBT_TEMP_IDENTIFIER.fullmatch(identifier) and relation not in relations:
                relations.append(relation)
        return relations

    def _cleanup_incremental_temp_relations(self, sql: str) -> None:
        for relation in self.incremental_temp_relations(sql):
            try:
                super().execute("DROP TABLE IF EXISTS {}".format(relation))
            except BaseException:
                logger.warning(
                    "Could not clean up Python incremental temporary table %s",
                    relation,
                    exc_info=True,
                )

    def execute(
        self,
        sql: str,
        auto_begin: bool = False,
        fetch: bool = False,
        limit: Optional[int] = None,
    ):
        """Clean an incremental temporary source if SQL fails or is interrupted."""

        try:
            return super().execute(
                sql=sql,
                auto_begin=auto_begin,
                fetch=fetch,
                limit=limit,
            )
        except BaseException:
            self._cleanup_incremental_temp_relations(sql)
            raise
