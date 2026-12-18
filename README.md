# ssa-kyuubi
Fork from https://github.com/apache/kyuubi.git

Version 1.10.3

## Build and publish

Run the following steps from the project root.

### 1. Create a binary package

Create a runnable binary package that includes the Kyuubi Web UI and uses external Spark, Flink, and Hive installations:

```bash
./build/dist --tgz --web-ui --spark-provided --flink-provided --hive-provided
```
If specfic version spark, flink, and hive use:
```bash
./build/dist --tgz --web-ui --spark-provided --flink-provided --hive-provided -Dspark.version=3.5.5 -Dhive.version=3.1.3
```

### 2. Build the Kyuubi đocker image

The following command creates:

```bash
./dist/bin/docker-image-tool.sh -r <name_repo_docker> -i ssa-kyuubi -t <tag> -b BASE_IMAGE=eclipse-temurin:17-jdk-focal build
```

## Test 
Localhost:

```bash
docker run --rm -p 10099:10099 IMAGES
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

## Push the Docker image

```bash
docker push <images>:<tag>
```
### The list of module added:
- OIDC Authentication
- Ranger Authorization
- Notebook + Python packages
