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
Tham chiếu Spark 3.5.5 / Python runtime 3.10 / Java 17; CLI có thể dùng Python 3.12.
Dependency đã pin, **chưa nghiệm thu trên standalone**.

- Direct CLI: Profile ID, không unbound run ID; Gateway reuse interactive.
- Managed CLI: Notebook workload API cấp JOB binding; SQL/Python cùng allocation.
- Python table mặc định Iceberg; incremental registry có merge/append/insert_overwrite/microbatch.
  Giữ điều kiện unique_key/partition_by/event_time/begin/batch_size/schema change trong validation.
- Chỉ package trong Spark image đợt này, chưa persistent env build.
- Không cam kết Delta runtime, Python view/ephemeral, managed OIDC/Thrift hoặc mọi command managed.
- Không suy ra production support chỉ từ kế thừa dbt-spark.

~~~bash
python -m pip install -e '/root/kyuubi-standalone-compute/docker/dbt-kyuubi[test]'
python -m pytest /root/kyuubi-standalone-compute/docker/dbt-kyuubi/tests/unit -vv
~~~

Test integration cần Kyuubi/Spark/Iceberg thật. Chỉ chạy test_managed_compute.py khi bật
KYUUBI_MANAGED_E2E=1 và chuẩn bị credentials test. Không chạy fixture trên dữ liệu production.
Xem [P7b handoff](../../plans/P7B_STANDALONE_COMPUTE_HANDOFF.md) về migration/API/Helm/E2E và CLI.
