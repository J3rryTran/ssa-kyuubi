#!/usr/bin/env bash

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
CONTEXT_DIR="$PROJECT_ROOT/docker/python-for-notebook"

# Default values
REGISTRY="docker.io/j3rrytran"
IMAGE_NAME="spark-img"
TAG="3.5.5-py310-bookworm-r1"
SPARK_HOME=""
HADOOP_HOME=""
NO_CACHE=""
GLUTEN_PRESENT=false
GLUTEN_JAR=""
TAG_EXPLICIT=false

usage() {
    cat <<EOF
Usage: $0 [options]

Options:
  -r <registry>      Docker registry (default: docker.io/j3rrytran)
  -i <name>          Image name (default: spark-img)
  -t <tag>           Image tag (default: 3.5.5-py310-bookworm-r1;
                     with --gluten: 3.5.5-py310-bookworm-gluten1.6.0-r1)
  -s <path>          Path to local Spark distribution (required)
  -d <path>          Path to local Hadoop binary (optional)
  -n                 Build with --no-cache
  --gluten           Package the pinned Gluten/Velox candidate (does not enable the plugin)
  --gluten-jar <path> Use a local candidate JAR; implies --gluten, checksum is still required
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
        -t) require_value "$@"; TAG="$2"; TAG_EXPLICIT=true; shift 2 ;;
        -s) require_value "$@"; SPARK_HOME="$2"; shift 2 ;;
        -d) require_value "$@"; HADOOP_HOME="$2"; shift 2 ;;
        -n) NO_CACHE="--no-cache"; shift ;;
        --gluten) GLUTEN_PRESENT=true; shift ;;
        --gluten-jar) require_value "$@"; GLUTEN_JAR="$2"; GLUTEN_PRESENT=true; shift 2 ;;
        --help) usage; exit 0 ;;
        *) echo "Unknown option: $1"; usage; exit 1 ;;
    esac
done

if [[ -z "$SPARK_HOME" || ! -d "$SPARK_HOME/jars" ]]; then
    echo "-s must point to a local Spark distribution with jars/; this Dockerfile does not download Spark" >&2
    exit 1
fi
if [[ "$GLUTEN_PRESENT" == true && "$TAG_EXPLICIT" == false ]]; then
    TAG="3.5.5-py310-bookworm-gluten1.6.0-r1"
fi
IMAGE="${REGISTRY}/${IMAGE_NAME}:${TAG}"

# Create temporary build context
BUILD_CONTEXT="$(mktemp -d)"
cleanup() {
    # This directory is created by mktemp above, never a source/runtime directory.
    rm -rf -- "$BUILD_CONTEXT"
}
trap cleanup EXIT

# Copy Dockerfile and requirements to build context
cp "$CONTEXT_DIR/Dockerfile.spark-py310" "$BUILD_CONTEXT/"
cp "$CONTEXT_DIR/python-requirements.txt" "$BUILD_CONTEXT/"
cp "$CONTEXT_DIR/build-libhdfs3.sh" "$BUILD_CONTEXT/"
cp -R "$CONTEXT_DIR/gluten" "$BUILD_CONTEXT/gluten-tools"
mkdir -p "$BUILD_CONTEXT/gluten-jars"

# Copy Spark if local path provided
if [[ -n "$SPARK_HOME" ]]; then
    if [[ ! -d "$SPARK_HOME" ]]; then
        echo "Error: Spark path not found: $SPARK_HOME"
        exit 1
    fi
    echo "Using local Spark: $SPARK_HOME"
    cp -r "$SPARK_HOME" "$BUILD_CONTEXT/spark"
fi

# Copy Hadoop if local path provided
if [[ -n "$HADOOP_HOME" ]]; then
    if [[ ! -d "$HADOOP_HOME" ]]; then
        echo "Error: Hadoop path not found: $HADOOP_HOME"
        exit 1
    fi
    # Accept either a Hadoop home (e.g. /path/hadoop/3.3.4) or the lib/native dir itself.
    HADOOP_NATIVE_SRC="$HADOOP_HOME"
    if [[ -d "$HADOOP_NATIVE_SRC/lib/native" ]]; then
        HADOOP_NATIVE_SRC="$HADOOP_NATIVE_SRC/lib/native"
    fi
    echo "Using local Hadoop native: $HADOOP_NATIVE_SRC"
    mkdir -p "$BUILD_CONTEXT/hadoop/lib/native"
    cp -a "$HADOOP_NATIVE_SRC/." "$BUILD_CONTEXT/hadoop/lib/native/"
fi
# COPY hadoop/ in the Dockerfile needs the directory even without -d.
mkdir -p "$BUILD_CONTEXT/hadoop"

# Copy Kyuubi Spark Authz shaded jar if exists
AUTHZ_JAR="$PROJECT_ROOT/extensions/spark/kyuubi-spark-authz-shaded/target/kyuubi-spark-authz-shaded_2.12-1.10.3.jar"
if [[ -f "$AUTHZ_JAR" ]]; then
    echo "Using local Kyuubi Spark Authz: $AUTHZ_JAR"
    mkdir -p "$BUILD_CONTEXT/spark/jars"
    cp "$AUTHZ_JAR" "$BUILD_CONTEXT/spark/jars/"
fi

# Copy Kyuubi Spark SQL Engine jar if exists
SQL_ENGINE_JAR="$PROJECT_ROOT/externals/kyuubi-spark-sql-engine/target/kyuubi-spark-sql-engine_2.12-1.10.3.jar"
if [[ -f "$SQL_ENGINE_JAR" ]]; then
    echo "Using local Kyuubi Spark SQL Engine: $SQL_ENGINE_JAR"
    mkdir -p "$BUILD_CONTEXT/spark/jars"
    cp "$SQL_ENGINE_JAR" "$BUILD_CONTEXT/spark/jars/"
fi

if [[ "$GLUTEN_PRESENT" == true ]]; then
    command -v python3 >/dev/null || { echo "Python 3 is required to verify the pinned bundle" >&2; exit 1; }
    python3 "$CONTEXT_DIR/gluten/package_gluten.py" verify-spark --spark-home "$BUILD_CONTEXT/spark"
    stage_args=(stage --destination "$BUILD_CONTEXT/gluten-jars")
    if [[ -n "$GLUTEN_JAR" ]]; then stage_args+=(--jar "$GLUTEN_JAR"); fi
    python3 "$CONTEXT_DIR/gluten/package_gluten.py" "${stage_args[@]}"
fi

echo "Building Spark image..."
echo "  Image: ${IMAGE}"
echo "  Spark: ${SPARK_HOME}"
echo "  Hadoop: ${HADOOP_HOME:-no local Hadoop native overlay}"
echo "  Gluten packaged: ${GLUTEN_PRESENT}; plugin remains OFF by default"
echo ""

build_args=(build)
if [[ -n "$NO_CACHE" ]]; then build_args+=("$NO_CACHE"); fi
if [[ "$GLUTEN_PRESENT" == true ]]; then build_args+=(--platform linux/amd64); fi
if [[ -n "$HADOOP_HOME" ]]; then
    build_args+=(--build-arg HADOOP_PRESENT=true)
fi

docker "${build_args[@]}" \
    --build-arg "PYTHON_IMAGE=python:3.10-slim-bookworm@sha256:5be5aaecb962a41567bc8041f1e9e3432cb085b037fe057f9a562630b2e4b370" \
    --build-arg "GLUTEN_PRESENT=$GLUTEN_PRESENT" \
    -f "$BUILD_CONTEXT/Dockerfile.spark-py310" \
    -t "$IMAGE" \
    "$BUILD_CONTEXT"

echo ""
echo "Build complete: ${IMAGE}"
