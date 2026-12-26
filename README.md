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

``` bash
build/build-hadoop-image.sh -r docker.io/<name_user>
bin/build-spark-image.sh -r docker.io/<name_user> -i <name_repo> -t <tag>
```

### Spark 4.1.4

``` bash
build/build-hadoop-image.sh -r docker.io/<name_user>
bin/build-spark-image.sh -V 4.1.4 -r docker.io/<name_user> -i <name_repo> -t <tag>
```

- `-V <version>`: Spark version, `3.5.5` (default) or `4.1.4`.
- `-t <tag>`: defaults to `<version>-py311-bookworm-r1`.

| | 3.5.5 | 4.1.4 |
|---|---|---|
| Spark image | `apache/spark:3.5.5` | `apache/spark:4.1.4` |
| Pom | `spark/pom-spark-355.xml` | `spark/pom-spark-414.xml` |
| Dockerfile | `docker/python-for-notebook/Dockerfile.spark-355` | `docker/python-for-notebook/Dockerfile.spark-414` |
| Scala | 2.12 | 2.13 |
| Hive jars | 3.1.3 | 4.1.0 |
| Gluten | 1.7.0 | 1.8.0 |
| Iceberg | 1.10.0 | 1.12.0 |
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
