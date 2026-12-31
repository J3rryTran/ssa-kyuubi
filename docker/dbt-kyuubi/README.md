<!--

Licensed to the Apache Software Foundation (ASF) under one or more
contributor license agreements.  See the NOTICE file distributed with
this work for additional information regarding copyright ownership.
The ASF licenses this file to You under the Apache License, Version 2.0
(the "License"); you may not use this file except in compliance with
the License.  You may obtain a copy of the License at

   http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.

-->

# dbt-kyuubi standalone 0.2.0

Python >=3.10; dbt Core >=1.12,<1.13; dbt-spark[PyHive]==1.10.3.
Reference runtime: Spark 3.5.5 / Python 3.10 / Java 17; the CLI can use Python 3.12.
Dependencies are pinned but **not yet validated on standalone**.

- Direct CLI: uses a Profile ID, no unbound run ID; the Gateway reuses the interactive engine.
- Managed CLI: the Notebook workload API issues a JOB binding; SQL and Python share one allocation.
- Python tables default to Iceberg. The incremental registry supports merge, append,
  insert_overwrite and microbatch, and validation keeps the unique_key, partition_by, event_time,
  begin, batch_size and schema change rules.
- Packages come only from the Spark image for now; there is no persistent environment build yet.
- Not guaranteed: Delta runtime, Python views/ephemeral models, managed OIDC/Thrift, and every
  managed command.
- Inheriting from dbt-spark does not by itself mean production support.

~~~bash
python -m pip install -e 'docker/dbt-kyuubi[test]'
python -m pytest docker/dbt-kyuubi/tests/unit -vv
~~~

Integration tests need a real Kyuubi, Spark and Iceberg. Run `test_managed_compute.py` only with
`KYUUBI_MANAGED_E2E=1` and test credentials ready. Never run the fixtures against production data.
