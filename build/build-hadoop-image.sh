#!/usr/bin/env bash
# Build the Hadoop images. The distribution is downloaded from archive.apache.org by
# hadoop/pom-hadoop-<version without dots>.xml (sha512-checked) inside the build:
#   default   -> Dockerfile.hadoop         whole /opt/hadoop, data-only (FROM scratch, no OS)
#   --native  -> Dockerfile.hadoop-native  only /opt/hadoop/lib/native (FROM scratch)

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
HADOOP_DIR="$PROJECT_ROOT/hadoop"

REGISTRY="docker.io/j3rrytran"
IMAGE_NAME=""
HADOOP_VERSION=""
TAG=""
NATIVE=false
NATIVE_DIR="/opt/hadoop/lib/native"
NO_CACHE=""

usage() {
    cat <<EOF
Usage: $0 [options]

Options:
  -r <registry>      Docker registry (default: docker.io/j3rrytran)
  -i <name>          Image name (default: hadoop, with --native: hadoop-native)
  -t <tag>           Image tag (required)
  -v <version>       Hadoop version, needs hadoop/pom-hadoop-<version without dots>.xml (required)
  --native [<path>]  Build the lib/native-only image instead of the whole distribution;
                     <path> = absolute dir inside the image for the libs
                     (default: /opt/hadoop/lib/native)
  -n                 Build with --no-cache
  --help             Show this help

Extra docker build args via env, e.g. DOCKER_BUILD_ARGS="--build-arg KEEP_STATIC=true"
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
        -t) require_value "$@"; TAG="$2"; shift 2 ;;
        -v) require_value "$@"; HADOOP_VERSION="$2"; shift 2 ;;
        --native)
            NATIVE=true
            if [[ $# -ge 2 && -n "$2" && "$2" != -* ]]; then NATIVE_DIR="$2"; shift; fi
            shift ;;
        -n) NO_CACHE="--no-cache"; shift ;;
        --help) usage; exit 0 ;;
        *) echo "Unknown option: $1"; usage; exit 1 ;;
    esac
done

if [[ -z "$HADOOP_VERSION" ]]; then
    echo "Missing Hadoop version: pass -v <version>" >&2
    usage
    exit 1
fi

POM_FILE="pom-hadoop-${HADOOP_VERSION//./}.xml"
if [[ ! -f "$HADOOP_DIR/$POM_FILE" ]]; then
    echo "No pom for Hadoop $HADOOP_VERSION: hadoop/$POM_FILE not found" >&2
    exit 1
fi

if [[ "$NATIVE" == true && "$NATIVE_DIR" != /* ]]; then
    echo "--native path must be absolute: $NATIVE_DIR" >&2
    exit 1
fi
NATIVE_DIR="${NATIVE_DIR%/}"
if [[ -z "$NATIVE_DIR" ]]; then
    echo "--native path cannot be /" >&2
    exit 1
fi

if [[ "$NATIVE" == true ]]; then
    DOCKERFILE="Dockerfile.hadoop-native"
    IMAGE_NAME="${IMAGE_NAME:-hadoop-native}"
else
    DOCKERFILE="Dockerfile.hadoop"
    IMAGE_NAME="${IMAGE_NAME:-hadoop}"
fi
if [[ -z "$TAG" ]]; then
    echo "Missing image tag: pass -t <tag>" >&2
    usage
    exit 1
fi
IMAGE="${REGISTRY}/${IMAGE_NAME}:${TAG}"

BUILD_CONTEXT="$(mktemp -d)"
cleanup() {
    rm -rf -- "$BUILD_CONTEXT"
}
trap cleanup EXIT
mkdir -p "$BUILD_CONTEXT/hadoop-pom"
cp "$HADOOP_DIR/$DOCKERFILE" "$HADOOP_DIR/build-libhdfs3.sh" "$BUILD_CONTEXT/"
cp "$HADOOP_DIR/$POM_FILE" "$PROJECT_ROOT/spark/fetch-apache.sh" "$BUILD_CONTEXT/hadoop-pom/"

echo "Building ${IMAGE} from hadoop/${DOCKERFILE} + hadoop/${POM_FILE}"
if [[ "$NATIVE" == true ]]; then echo "  native libs at: ${NATIVE_DIR}"; fi

build_args=(build)
if [[ -n "$NO_CACHE" ]]; then build_args+=("$NO_CACHE"); fi
# shellcheck disable=SC2206 # word splitting of extra args is intended
if [[ -n "${DOCKER_BUILD_ARGS:-}" ]]; then build_args+=(${DOCKER_BUILD_ARGS}); fi
if [[ "$NATIVE" == true ]]; then build_args+=(--build-arg "NATIVE_DIR=${NATIVE_DIR}"); fi

docker "${build_args[@]}" \
    --build-arg "POM_FILE=${POM_FILE}" \
    --build-arg "MVN_ARGS=${MVN_ARGS:-}" \
    -f "$BUILD_CONTEXT/$DOCKERFILE" \
    -t "$IMAGE" \
    "$BUILD_CONTEXT"

echo ""
echo "Build complete: ${IMAGE}"
