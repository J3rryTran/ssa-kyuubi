# ssa-kyuubi
Fork from https://github.com/apache/kyuubi.git

Version 1.10.3

## Build and publish

Run the following steps from the project root.

### 1. Create a binary package

Create a runnable binary package that uses external Spark, Flink, and Hive installations (this fork
has no Web UI):

```bash
./build/dist --tgz --spark-provided --flink-provided --hive-provided
```
To pin specific Spark and Hive versions:
```bash
./build/dist --tgz --spark-provided --flink-provided --hive-provided -Dspark.version=3.5.5 -Dhive.version=3.1.3
```

### 2. Build the Kyuubi docker image

```bash
./dist/bin/docker-image-tool.sh -r <name_repo_docker> -i ssa-kyuubi -t <tag> -b BASE_IMAGE=eclipse-temurin:17-jdk-focal build
```

## Test 
Localhost:

```bash
docker run --rm -p 10099:10099 <image>:<tag>
```

Bash in images:
```bash
docker run -it --rm <image>:<tag> /bin/bash
```

Options:

- `-r`: Docker repository or registry namespace. For Docker Hub, use `docker.io/<username>`.
- `-i`: Docker image name. Defaults to `kyuubi` if omitted.
- `-t`: Docker image tag.
- `-b KEY=VALUE`: Docker build argument. This option can be specified multiple times.
- `-n`: Build the image without using the Docker build cache.
- `-u <uid>`: UID the Kyuubi process runs as inside the container (default `10009`).
- `-f <path>`: Dockerfile to build. Defaults to `docker/Dockerfile`.

Spark (`SPARK_HOME`) and Hadoop (`HADOOP_HOME`, native libraries, `LD_LIBRARY_PATH`) are not baked into the Kyuubi
image; the Helm chart sets them.

## Build spark

The Spark image is built by `bin/build-spark-image.sh`. It takes `/opt/spark` from the official
`apache/spark:<version>` image, not from the local `spark/spark-3.5.5-bin-hadoop3` folder, so the old
`-s <spark-home>` and `-d <hadoop-native>` options no longer exist. Build the Hadoop image first,
with the Hadoop version that matches the Spark version (see the table below):

``` bash
build/build-hadoop-image.sh -r docker.io/<name_user> -v <hadoop_version> -t <tag>
```

The Hadoop distribution is downloaded from the Apache mirrors (sha512-checked) by
`hadoop/pom-hadoop-<version without dots>.xml` (`hadoop-3.3.4.tar.gz`, `hadoop-3.4.2-lean.tar.gz`) and
trimmed: no source/test jars, minicluster, AWS/Azure/OpenStack SDKs, timelineservice or sls.
Both Hadoop images also get `libhdfs3.so` in `lib/native`, built by `hadoop/build-libhdfs3.sh`.
Mirrors are tried in order (`apache.mirrors`); override with
`MVN_ARGS="-Dapache.mirrors=<url> ..."`.

Python packages for the image go in `docker/python-for-notebook/python-requirements.txt`.

### Spark 3.5.5 (default)

``` bash
bin/build-spark-image.sh -r docker.io/<name_user> -i <image_name> -t <tag>
```

### Spark 4.1.4

``` bash
bin/build-spark-image.sh -V 4.1.4 -r docker.io/<name_user> -i <image_name> -t <tag>
```

Options:

- `-r <registry>`: registry, default `docker.io/j3rrytran`. Also used for the default Hadoop image.
- `-i <name>`: image name, default `spark-img`.
- `-V <version>`: Spark version, `3.5.5` (default) or `4.1.4`.
- `-t <tag>`: image tag, default `<version>-py311-bookworm-r1`.
- `-S <image>`: image to copy `/opt/spark` from, default `apache/spark:<version>`.
- `-H <image>`: image to copy `/opt/hadoop` from, default `<registry>/hadoop:<hadoop.aws.version>`
  read from the Spark pom (`3.3.4` for 3.5.5, `3.4.2` for 4.1.4).
- `-n`: build with `--no-cache`.

Removed from the official Spark image: `R`, `data`, `examples`, `tests`, `bin/*.cmd`, `bin/sparkR`,
`rocksdbjni-*.jar`, and the bundled Hive jars except `hive-storage-api` (and `hive-service-rpc` on
4.1.4). Without `rocksdbjni`, RocksDB-backed features (History Server disk store, RocksDB state store)
do not work in this image.

| | 3.5.5 | 4.1.4 |
|---|---|---|
| Spark image | `apache/spark:3.5.5` | `apache/spark:4.1.4` |
| Pom | `spark/pom-spark-355.xml` | `spark/pom-spark-414.xml` |
| Dockerfile | `docker/python-for-notebook/Dockerfile.spark-355` | `docker/python-for-notebook/Dockerfile.spark-414` |
| Scala | 2.12 | 2.13 |
| Hadoop image | `<registry>/hadoop:3.3.4` | `<registry>/hadoop:3.4.2` |
| Hive jars | 3.1.3 | 4.1.0 |
| Gluten | 1.8.0 | 1.8.0 |
| Iceberg | 1.10.0 | 1.12.0 |
| Celeborn client | `celeborn-client-spark-3-shaded_2.12` 0.7.0 | `celeborn-client-spark-4-shaded_2.13` 0.7.0 |
| hadoop-aws / AWS SDK | 3.3.4 / v1 1.12.262 | 3.4.2 / v2 2.29.52 |

For Spark 4.1.4 the Kyuubi Authz and SQL Engine jars are only added if built for Scala 2.13
(`*_2.13-1.10.3.jar`).

## Push the Docker image

```bash
docker push <images>:<tag>
```
## Fork-specific modules

- OIDC/JWT authentication (server and JDBC driver)
- Ranger authorization for Spark, including a StarRocks Ranger service
- Engine profile and managed compute REST API (`/api/v1/engine-profiles`, `/api/v1/compute/jobs`)
  for the standalone Notebook backend
- Spark images (3.5.5 and 4.1.4) with Python packages, Gluten and extra jars

Notebook and SQL Editor no longer run inside the Kyuubi server.
