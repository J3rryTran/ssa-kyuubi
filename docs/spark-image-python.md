<!--
- Licensed to the Apache Software Foundation (ASF) under one or more
- contributor license agreements.  See the NOTICE file distributed with
- this work for additional information regarding copyright ownership.
- The ASF licenses this file to You under the Apache License, Version 2.0
- (the "License"); you may not use this file except in compliance with
- the License.  You may obtain a copy of the License at
-
-   http://www.apache.org/licenses/LICENSE-2.0
-
- Unless required by applicable law or agreed to in writing, software
- distributed under the License is distributed on an "AS IS" BASIS,
- WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
- See the License for the specific language governing permissions and
- limitations under the License.
-->

# Python in the Spark engine image

Notebook Python cells run **inside the Spark engine**, on the driver, through the worker Kyuubi
already ships (`kyuubi.operation.language=PYTHON`). The Kyuubi server itself contains no Python
interpreter, so everything a notebook can import has to be present in the **Spark image**.

The image is built by `bin/build-spark-image.sh`. Driver and executors run the same image, with
Python **3.11.18** on **Debian 12 (Bookworm)**, Java 17, and Spark running as user `spark`
(uid 185).

## 1. What the image contains

Two Spark versions are supported. `-V` selects one:

| | 3.5.5 (default) | 4.1.4 |
|---|---|---|
| Dockerfile | `docker/python-for-notebook/Dockerfile.spark-355` | `docker/python-for-notebook/Dockerfile.spark-414` |
| Spark home from | `apache/spark:3.5.5` | `apache/spark:4.1.4` |
| Extra jars from | `spark/pom-spark-355.xml` | `spark/pom-spark-414.xml` |
| Scala | 2.12 | 2.13 |
| Hive jars | 3.1.3 | 4.1.0 |
| Gluten (Velox bundle) | 1.8.0 | 1.8.0 |
| Default tag | `3.5.5-py311-bookworm-r1` | `4.1.4-py311-bookworm-r1` |

The build is multi-stage:

1. **jars**: Maven runs the pom and downloads the extra jars from Maven Central (Hive, Iceberg,
   hadoop-aws and AWS SDK, StarRocks, Solr, Calcite, GraalVM JS, OpenLineage, kafka-clients,
   Celeborn client).
   The Gluten tarball comes from `spark/fetch-apache.sh` (parallel, resumable, sha512-verified,
   kept in a BuildKit cache), and its `gluten-velox-bundle-*.jar` is added to the same set. Mirrors
   are tried in order: `dlcdn.apache.org`, `downloads.apache.org`, then `archive.apache.org` (the
   only one that keeps old releases). To force one mirror, pass
   `MVN_ARGS="-Dapache.mirrors=<mirror>"`.
2. **spark**: only `/opt/spark`, `entrypoint.sh` and `decom.sh` are taken from the official Spark
   image, not its OS, Java or Python. `R`, `data`, `examples`, `tests`, `bin/*.cmd`, `bin/sparkR`
   and `rocksdbjni-*.jar` are removed. The bundled Hive jars are replaced by the ones from the pom;
   `hive-storage-api` (and `hive-service-rpc` on 4.1.4) are kept. The entrypoint is patched so it
   does not switch user with `gosu`.
3. **hadoop**: `/opt/hadoop` (configuration and `lib/native`) is copied from the data-only image
   built by `build/build-hadoop-image.sh -r <registry> -v <hadoop version> -t <tag>`, which downloads the
   distribution through `hadoop/pom-hadoop-<version without dots>.xml`. Default
   `<registry>/hadoop:<hadoop.aws.version>` from the Spark pom (`3.3.4` for 3.5.5, `3.4.2` for
   4.1.4), override with `-H <image>`. The Hadoop image also carries `libhdfs3.so` in
   `lib/native`, built from a pinned Apache HAWQ revision by `hadoop/build-libhdfs3.sh` on Debian
   bookworm (the same OS as the final image), for native HDFS reads in Gluten/Velox.
4. **final**: `python:3.11.18-slim-bookworm` (digest-pinned), Java 17 from the Java base image,
   the Spark home, Kyuubi jars, Hadoop, and OS packages (`tini`, `krb5-user`, `procps`, ...,
   plus the libhdfs3 runtime: `libprotobuf32`, `libxml2`, `libgsasl18`, `libuuid1`, `libsnappy1v5`).

Gluten is always in `$SPARK_HOME/jars`, but it is **not enabled** by the image. Enabling it
(`spark.plugins`, off-heap memory, ...) is decided per engine at runtime.

If they have been built, the Kyuubi Spark AuthZ shaded jar and the Spark SQL engine jar of the
matching Scala version (`*_2.12-1.10.3.jar` for 3.5.5, `*_2.13-1.10.3.jar` for 4.1.4) are copied
into `$SPARK_HOME/jars`.

An early build step checks Debian `VERSION_ID=12`, `/usr/local/bin/python3.11` version 3.11.18
and working pip. A custom `PYTHON_IMAGE` must satisfy the same contract. The digest pin keeps the
base stable but does not pick up security updates by itself; refresh it deliberately.

## 2. Python libraries

`python-requirements.txt` is copied into the build context, but the Dockerfiles currently **do not
install it**. Only the standard library and pip are available until a `pip install` step is added.
When adding one, pass an internal mirror at build time instead of writing it into the Dockerfile:

```dockerfile
ARG PIP_INDEX_URL=
ARG PIP_TRUSTED_HOST=
COPY python-requirements.txt /tmp/python-requirements.txt
RUN /usr/local/bin/python3.11 -m pip install --no-cache-dir \
      ${PIP_INDEX_URL:+--index-url $PIP_INDEX_URL} \
      ${PIP_TRUSTED_HOST:+--trusted-host $PIP_TRUSTED_HOST} \
      -r /tmp/python-requirements.txt
```

Check each pinned package against Python 3.11 before enabling it.

`pyspark` must **not** be installed with pip. The engine puts `$SPARK_HOME/python` on the path, and
a pip-installed `pyspark` of a different version silently shadows it. Remove the `pyspark` pin from
`python-requirements.txt` before installing it.

## 3. Environment variables

The image sets:

```dockerfile
ENV PYSPARK_PYTHON=/usr/local/bin/python3.11
ENV PYSPARK_DRIVER_PYTHON=/usr/local/bin/python3.11
ENV MPLBACKEND=Agg
```

Driver and executors use one interpreter, so a version mismatch cannot fail the first UDF.
`MPLBACKEND=Agg` matters because the driver has no display; without it matplotlib picks an
interactive backend and the first plot call raises.

Other variables: `JAVA_HOME=/opt/java17`, `SPARK_HOME=/opt/spark`, `HADOOP_HOME=/opt/hadoop`,
`HADOOP_CONF_DIR` and `YARN_CONF_DIR` (`/opt/hadoop/conf`), `LD_LIBRARY_PATH=/opt/hadoop/lib/native`.
The image sets no `JAVA_TOOL_OPTIONS`: Java module options and Kerberos settings depend on the
cluster and come from the Helm chart, through `spark.kubernetes.driverEnv.JAVA_TOOL_OPTIONS` and
`spark.executorEnv.JAVA_TOOL_OPTIONS` in `sparkConf.sparkDefaults` (example in
`charts/kyuubi/values.yaml`).

## 4. Build and verify

Build the Hadoop image first, then the Spark image:

```bash
build/build-hadoop-image.sh -r <registry> -v 3.3.4 -t 3.3.4                 # for Spark 3.5.5
bin/build-spark-image.sh -r <registry> -i <image-name> -t <tag>             # Spark 3.5.5

build/build-hadoop-image.sh -r <registry> -v 3.4.2 -t 3.4.2                 # for Spark 4.1.4
bin/build-spark-image.sh -V 4.1.4 -r <registry> -i <image-name> -t <tag>    # Spark 4.1.4
```

| Option | Default | Description |
|---|---|---|
| `-r <registry>` | `docker.io/j3rrytran` | Registry |
| `-i <name>` | `spark-img` | Image name |
| `-V <version>` | `3.5.5` | `3.5.5` or `4.1.4` |
| `-t <tag>` | `<version>-py311-bookworm-r1` | Tag. Use a new tag rather than replacing a deployed one |
| `-S <image>` | `apache/spark:<version>` | Image to take `/opt/spark` from |
| `-H <image>` | `<registry>/hadoop:<hadoop.aws.version>` (3.3.4 / 3.4.2) | Image to take `/opt/hadoop` from |
| `-n` | off | `--no-cache` |

Extra Maven arguments can be passed with the `MVN_ARGS` environment variable.

Quick check of a built image:

```bash
docker run --rm --network none --entrypoint /bin/sh <registry>/<image-name>:<tag> -ec '
  . /etc/os-release; test "$VERSION_ID" = "12"
  /usr/local/bin/python3.11 -c "import sys; print(sys.version)"
  ls $SPARK_HOME/jars | grep -E "gluten-velox-bundle|hive-exec|iceberg-spark-runtime"
  id'
```

This only checks the image content. Before rollout, run a real Python cell and a Python UDF on
executors. Existing engines keep their old containers; only new engines use a new image.

## 5. Notes for whoever owns the Helm chart

These are chart-side, deliberately not changed in this repository.

- **Enable Arrow** so `toPandas()` does not go row by row:
  `spark.sql.execution.arrow.pyspark.enabled=true`
- **Remove the Python plumbing aimed at the server.** It has no effect now that the server has no
  interpreter: the `prepare-python-packages` init container, the emptyDir mounted over
  `/usr/local`, the `pipConfig` block, and
  `kyuubi.notebook.python.venv.system.site.packages`.
- **Warn users about `.toPandas()`.** It pulls the whole result into the driver. Tell people to
  `.limit()` first, especially before plotting.

## 6. What a notebook user can rely on

Behaviour below follows from the engine's worker (`execute_python.py`), not from configuration:

- **Variables persist across cells** in one notebook session, because the worker is a process the
  engine keeps for the life of the session. Restarting the session is what clears them.
- **`spark` is already bound.** No `SparkSession.builder` needed.
- **`print()` output and the last expression's value both arrive as one text block.** The worker
  merges stdout and stderr into `text/plain` before the server sees them, so a notebook cannot
  colour stderr differently for a Python cell - that distinction is lost in the engine, not here.
- **HTML rendering works** for anything exposing `_repr_html_`, such as a pandas DataFrame.
- **`%pip install <packages>` installs for this session only.** The packages land in a directory
  under the driver's working directory, not in site-packages, so a session restart or a lost
  driver takes them with it. Install order matters only within the session that ran it.
- **`%pip` installs on the DRIVER only.** Executors never see those packages, so a UDF that
  imports one will fail at runtime even though the same import works in a cell. Anything a UDF
  needs has to be baked into this image.
- **Only `install` is accepted.** `%pip freeze`, `%pip uninstall` and friends return an
  unsupported-syntax message; `!pip ...` returns a pointer to `%pip`, because the worker runs
  `exec()` and has no shell.
- **The mirror comes from the deployment**, through the spark confs
  `spark.kyuubi.notebook.pip.indexUrl` and `spark.kyuubi.notebook.pip.trustedHost` (plus
  `spark.kyuubi.notebook.pip.timeout`, default 300s). When they are unset pip uses its own
  defaults. An `http://` index with no trusted host is refused by pip itself, and the cell shows
  pip's own message.
- **Plots need the magic.** The worker captures a figure when the cell ends with

  ```python
  %matplot plt
  ```

  A bare `plt.show()` produces nothing, because `Agg` draws to a buffer nobody reads. If automatic
  capture is wanted instead, it belongs in the engine's worker, not in the notebook server.

