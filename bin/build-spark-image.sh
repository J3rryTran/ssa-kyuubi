#!/usr/bin/env bash

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
CONTEXT_DIR="$PROJECT_ROOT/docker/python-for-notebook"

# Default values
REGISTRY="docker.io/j3rrytran"
IMAGE_NAME="spark-img"
SPARK_VERSION="3.5.5"
TAG=""
SPARK_IMAGE=""
HADOOP_IMAGE=""
NO_CACHE=""

usage() {
    cat <<EOF
Usage: $0 [options]

Options:
  -r <registry>      Docker registry (default: docker.io/j3rrytran)
  -i <name>          Image name (default: spark-img)
  -V <version>       Spark version: 3.5.5 or 4.1.4 (default: 3.5.5)
  -t <tag>           Image tag (default: <version>-py311-bookworm-r1)
  -S <image>         Spark image to copy /opt/spark from (default: apache/spark:<version>);
                     the extra jars + Gluten from spark/pom-spark-<355|414>.xml are added to its jars/
  -H <image>         Hadoop image to copy /opt/hadoop from (default: <registry>/hadoop:<hadoop version>,
                     where <hadoop version> is hadoop.aws.version in the Spark pom: 3.3.4 for 3.5.5,
                     3.4.2 for 4.1.4; build it with build/build-hadoop-image.sh -v <hadoop version>)
  -n                 Build with --no-cache
  --help             Show this help

EOF
}

require_value() {
    if [[ $# -lt 2 || -z "$2" || "$2" == -* ]]; then
        echo "Missing value for $1" >&2
        exit 1
    fi
}

while [[ $# -gt 0 ]]; do
    case $1 in
        -r) require_value "$@"; REGISTRY="$2"; shift 2 ;;
        -i) require_value "$@"; IMAGE_NAME="$2"; shift 2 ;;
        -V) require_value "$@"; SPARK_VERSION="$2"; shift 2 ;;
        -t) require_value "$@"; TAG="$2"; shift 2 ;;
        -S) require_value "$@"; SPARK_IMAGE="$2"; shift 2 ;;
        -H) require_value "$@"; HADOOP_IMAGE="$2"; shift 2 ;;
        -n) NO_CACHE="--no-cache"; shift ;;
        --help) usage; exit 0 ;;
        *) echo "Unknown option: $1"; usage; exit 1 ;;
    esac
done

case "$SPARK_VERSION" in
    3.5.5) POM_FILE="pom-spark-355.xml"; DOCKERFILE="Dockerfile.spark-355"; SCALA_BINARY="2.12" ;;
    4.1.4) POM_FILE="pom-spark-414.xml"; DOCKERFILE="Dockerfile.spark-414"; SCALA_BINARY="2.13" ;;
    *) echo "Unsupported Spark version: $SPARK_VERSION (use 3.5.5 or 4.1.4)" >&2; exit 1 ;;
esac
TAG="${TAG:-${SPARK_VERSION}-py311-bookworm-r1}"
SPARK_IMAGE="${SPARK_IMAGE:-apache/spark:${SPARK_VERSION}}"

IMAGE="${REGISTRY}/${IMAGE_NAME}:${TAG}"
HADOOP_VERSION="$(sed -n 's:.*<hadoop.aws.version>\(.*\)</hadoop.aws.version>.*:\1:p' \
    "$PROJECT_ROOT/spark/$POM_FILE")"
if [[ -z "$HADOOP_VERSION" && -z "$HADOOP_IMAGE" ]]; then
    echo "hadoop.aws.version not found in spark/$POM_FILE; pass -H <image>" >&2
    exit 1
fi
HADOOP_IMAGE="${HADOOP_IMAGE:-${REGISTRY}/hadoop:${HADOOP_VERSION}}"

# Create temporary build context
BUILD_CONTEXT="$(mktemp -d)"
cleanup() {
    # This directory is created by mktemp above, never a source/runtime directory.
    rm -rf -- "$BUILD_CONTEXT"
}
trap cleanup EXIT

# Copy Dockerfile and requirements to build context
cp "$CONTEXT_DIR/$DOCKERFILE" "$BUILD_CONTEXT/"
cp "$CONTEXT_DIR/python-requirements.txt" "$BUILD_CONTEXT/"
mkdir -p "$BUILD_CONTEXT/kyuubi-jars" "$BUILD_CONTEXT/spark-pom"
cp "$PROJECT_ROOT/spark/$POM_FILE" "$PROJECT_ROOT/spark/fetch-apache.sh" "$BUILD_CONTEXT/spark-pom/"

# Copy Kyuubi Spark Authz shaded jar if exists
AUTHZ_JAR="$PROJECT_ROOT/extensions/spark/kyuubi-spark-authz-shaded/target/kyuubi-spark-authz-shaded_${SCALA_BINARY}-1.10.3.jar"
if [[ -f "$AUTHZ_JAR" ]]; then
    echo "Using local Kyuubi Spark Authz: $AUTHZ_JAR"
    cp "$AUTHZ_JAR" "$BUILD_CONTEXT/kyuubi-jars/"
fi

# Copy Kyuubi Spark SQL Engine jar if exists
SQL_ENGINE_JAR="$PROJECT_ROOT/externals/kyuubi-spark-sql-engine/target/kyuubi-spark-sql-engine_${SCALA_BINARY}-1.10.3.jar"
if [[ -f "$SQL_ENGINE_JAR" ]]; then
    echo "Using local Kyuubi Spark SQL Engine: $SQL_ENGINE_JAR"
    cp "$SQL_ENGINE_JAR" "$BUILD_CONTEXT/kyuubi-jars/"
fi

echo "Building Spark image..."
echo "  Image: ${IMAGE}"
echo "  Spark: ${SPARK_IMAGE} + spark/${POM_FILE}"
echo "  Hadoop: ${HADOOP_IMAGE}"
echo ""

build_args=(build)
if [[ -n "$NO_CACHE" ]]; then build_args+=("$NO_CACHE"); fi

docker "${build_args[@]}" \
    --build-arg "PYTHON_IMAGE=python:3.11.18-slim-bookworm@sha256:ef56ae98435cc40d8a27020b0b32a9941515acd5840f0fba34858bb34dd362d1" \
    --build-arg "SPARK_IMAGE=$SPARK_IMAGE" \
    --build-arg "HADOOP_IMAGE=$HADOOP_IMAGE" \
    --build-arg "MVN_ARGS=${MVN_ARGS:-}" \
    -f "$BUILD_CONTEXT/$DOCKERFILE" \
    -t "$IMAGE" \
    "$BUILD_CONTEXT"

echo ""
echo "Build complete: ${IMAGE}"
