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
already ships (`kyuubi.operation.language=PYTHON`). The Kyuubi server itself no longer contains a
Python interpreter, so everything a notebook can import has to be present in the **Spark image**.

This repository builds that image with `bin/build-spark-image.sh` and
`docker/python-for-notebook/Dockerfile.spark-py310`. The runtime contract is Python **3.10**
on both the driver and executors, with **Debian 12 (Bookworm)** as the base. The default output
tag is `3.5.5-py310-bookworm-r1`.

## 1. Interpreter and libraries

The Dockerfile and build script select the same digest-pinned base:

```text
python:3.10-slim-bookworm@sha256:5be5aaecb962a41567bc8041f1e9e3432cb085b037fe057f9a562630b2e4b370
```

On 2026-11-19 the public registry index and selected child/config content hashes were verified
directly. The linux/amd64 child is
`sha256:db6ee5170ebce0f4d165af242e8e77addc08bd9ffc37e8b1815752cf027aa4f8`, and its image config
reports Python 3.10.22. The pinned index prevents future tag changes from silently changing the
base. A digest pin does not automatically pick up security updates; refresh it deliberately and
repeat verification when maintaining this image.

An early build check requires Debian `VERSION_ID=12`, `/usr/local/bin/python3.10` and working
pip before installing OS dependencies. Direct Docker builds with a custom `PYTHON_IMAGE` must
still satisfy this contract. Changing the Spark base does not change the host OS or the
Gateway/Notebook base images. The Java stage remains unchanged.

This selects the distro for the Gluten/Velox PoC. The optional `--gluten`/`--gluten-jar` builder
flags now package a pinned candidate in a private directory, without enabling the plugin.
They do not certify the native loader or replace the deployed Spark image. Native dependencies
and OFF/ON workloads still need testing. OS packages installed later by apt are not
snapshot-pinned by the base digest.

Python 3.10 reached upstream end-of-life in October 2026; compatibility with the existing
deployment is not a claim of production security support. See the
[Python lifecycle](https://devguide.python.org/versions/).

The scientific-package installation block is currently **commented out** in the Dockerfile.
Changing the interpreter does not install or certify the packages in `python-requirements.txt`.
Some historical pins may require newer Python or may be unavailable on the configured index;
audit their `Requires-Python` metadata and dependencies before enabling that block. A package
version such as `matplotlib==3.11.1` is not the Python interpreter version and must not be
mechanically changed to `3.10`.

**Installing behind an internal mirror.** Pass the address at build time rather than writing it
into the Dockerfile, so the same file works in every environment:

```dockerfile
ARG PIP_INDEX_URL=
ARG PIP_TRUSTED_HOST=
RUN /usr/local/bin/python3.10 -m pip install --no-cache-dir \
      ${PIP_INDEX_URL:+--index-url $PIP_INDEX_URL} \
      ${PIP_TRUSTED_HOST:+--trusted-host $PIP_TRUSTED_HOST} \
      pandas numpy pyarrow matplotlib
```

Empty build args fall back to pip's defaults, which is what an environment that reaches the index
directly wants.

`pyspark` itself must **not** be installed with pip. The engine puts `$SPARK_HOME/python` on the
path, and a pip-installed `pyspark` of a different version silently shadows it.

## 2. Environment variables

Driver and executors run the same image, so setting these once keeps both sides on one interpreter
— a mismatch fails the job at the first UDF rather than at build time:

```dockerfile
ENV PYSPARK_PYTHON=/usr/local/bin/python3.10
ENV PYSPARK_DRIVER_PYTHON=/usr/local/bin/python3.10
ENV MPLBACKEND=Agg
```

`MPLBACKEND=Agg` matters because the driver has no display; without it matplotlib picks an
interactive backend and the first plot call raises.

## 3. Build and verify

Source checks and Task 1 offline tests (no Docker daemon, downloads or native loading):

```bash
bash -n bin/build-spark-image.sh
grep -n 'PYTHON_IMAGE=' bin/build-spark-image.sh docker/python-for-notebook/Dockerfile.spark-py310
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover \
  -s docker/python-for-notebook/tests -p 'test_gluten_packaging.py' -v
```

The Spark home starts from `/opt/spark` of the official image `apache/spark:3.5.5-java17-python3` (override with
`-S <image>`); `spark/pom-spark-355.xml` then swaps the Hive 2.3.9 jars for Hive 3.1.3 and adds Gluten and the other
extra jars. Only `/opt/spark` (and `entrypoint.sh`, `decom.sh`) is taken from that image, not its OS, Java or Python.
`-s` below overrides it with a local Spark home. Hadoop (`/opt/hadoop`, incl. `lib/native`) is copied from the
data-only Hadoop image built by `build/build-hadoop-image.sh -r <registry>` (default `<registry>/hadoop:3.3.4`,
override with `-H <image>`). The Gluten tarball comes from `https://archive.apache.org/dist` via
`spark/fetch-apache.sh` (parallel, resumable, sha512-verified, kept in a BuildKit cache). To assemble the Spark home
locally from an unpacked Spark distribution:

```bash
build/apache-maven-3.9.11/bin/mvn -f spark/pom-spark-355.xml clean package \
  -Dspark.dist.dir=/path/to/spark-3.5.5-bin-hadoop3   # -> spark/target/spark-home
```

Build a new Spark image without replacing an existing tag:

```bash
export SPARK_TAG="3.5.5-py310-bookworm-$(date +%Y%m%d%H%M%S)"
bash bin/build-spark-image.sh \
  -r localhost -i kyuubi-spark-engine -t "$SPARK_TAG" \
  -s /root/kyuubi-custom/spark/target/spark-home

docker run --rm --network none \
  --entrypoint /bin/sh \
  "localhost/kyuubi-spark-engine:$SPARK_TAG" \
  -ec '. /etc/os-release; test "$ID" = "debian"; test "$VERSION_ID" = "12"; \
       printf "%s\n" "$PRETTY_NAME"; \
       /usr/local/bin/python3.10 -c "import sys; assert sys.version_info[:2] == (3, 10), sys.version; print(sys.version)"'
```

Use local Spark/Hadoop paths appropriate to your environment. This only builds/verifies the
Spark image; import and update the configured Spark image reference explicitly when ready.
Existing engines keep their old containers; new engines must be started to use the new image.
No Kyuubi distribution, Gateway image or Notebook image rebuild is required solely for this
interpreter change. Before rollout, also verify a real Python cell and a Python UDF on executors;
the version command above is not an executor integration test.

For the optional Gluten candidate, build/native/local/Kubernetes smoke commands are in the
[Task 1 handoff](../plans/TASK1_ENGINE_PROFILE_GLUTEN_VELOX_HANDOFF.md). Without an explicit
tag, `--gluten` selects `3.5.5-py310-bookworm-gluten1.6.0-r1`, separate from the plain default.
Keep an existing vanilla image for comparison. This task does not change the image USER or
WORKDIR and does not add UID 185; optional non-root testing uses `--user nobody --workdir /tmp`.

## 4. Notes for whoever owns the Helm chart

These are chart-side, deliberately not changed in this repository.

- **Enable Arrow** so `toPandas()` does not go row by row:
  `spark.sql.execution.arrow.pyspark.enabled=true`
- **Remove the Python plumbing aimed at the server.** It has no effect now that the server has no
  interpreter: the `prepare-python-packages` init container, the emptyDir mounted over
  `/usr/local`, the `pipConfig` block, and
  `kyuubi.notebook.python.venv.system.site.packages`.
- **Warn users about `.toPandas()`.** It pulls the whole result into the driver. Tell people to
  `.limit()` first, especially before plotting.

## 5. What a notebook user can rely on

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

