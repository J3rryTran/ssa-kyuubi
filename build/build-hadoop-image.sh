#!/usr/bin/env bash
# Build the Hadoop images from the local distribution in hadoop/<version>/:
#   default   -> Dockerfile.hadoop         whole /opt/hadoop, data-only (FROM scratch, no OS)
#   --native  -> Dockerfile.hadoop-native  only /opt/hadoop/lib/native (FROM scratch)
# The build context is the hadoop/ folder, so nothing is downloaded from Apache.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# Dockerfiles and the Hadoop distribution (hadoop/<version>/) live in the hadoop/ folder
HADOOP_DIR="$(cd "$SCRIPT_DIR/../hadoop" && pwd)"

REGISTRY="docker.io/j3rrytran"
IMAGE_NAME=""
HADOOP_VERSION="3.3.4"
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
  -t <tag>           Image tag (default: the Hadoop version)
  -v <version>       Hadoop version = folder hadoop/<version>/ (default: ${HADOOP_VERSION})
  --native [<path>]  Build the lib/native-only image instead of the whole distribution
                     (hadoop/<version>/ then only needs lib/native);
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

if [[ "$NATIVE" == true ]]; then
    # --native copies only lib/native, so the rest of the distribution is not needed
    if [[ ! -d "$HADOOP_DIR/$HADOOP_VERSION/lib/native" ]]; then
        echo "Hadoop native libs not found: $HADOOP_DIR/$HADOOP_VERSION/lib/native" >&2
        exit 1
    fi
    LFS_CHECK_FILE="$(find "$HADOOP_DIR/$HADOOP_VERSION/lib/native" -maxdepth 1 -type f \
        -name 'libhadoop.so*' | head -n 1)"
else
    if [[ ! -f "$HADOOP_DIR/$HADOOP_VERSION/bin/hadoop" ]]; then
        echo "Hadoop distribution not found: $HADOOP_DIR/$HADOOP_VERSION (expected bin/hadoop)" >&2
        exit 1
    fi
    LFS_CHECK_FILE="$HADOOP_DIR/$HADOOP_VERSION/share/hadoop/common/hadoop-common-$HADOOP_VERSION.jar"
fi
# Files tracked by Git LFS must be real files, not pointers (run: git lfs pull)
if [[ -n "$LFS_CHECK_FILE" ]] && head -c 100 "$LFS_CHECK_FILE" 2>/dev/null | grep -q "git-lfs"; then
    echo "Hadoop files are Git LFS pointers; run 'git lfs pull' first" >&2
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
TAG="${TAG:-$HADOOP_VERSION}"
IMAGE="${REGISTRY}/${IMAGE_NAME}:${TAG}"

echo "Building ${IMAGE} from hadoop/${DOCKERFILE} (local hadoop/${HADOOP_VERSION})"
if [[ "$NATIVE" == true ]]; then echo "  native libs at: ${NATIVE_DIR}"; fi

build_args=(build)
if [[ -n "$NO_CACHE" ]]; then build_args+=("$NO_CACHE"); fi
# shellcheck disable=SC2206 # word splitting of extra args is intended
if [[ -n "${DOCKER_BUILD_ARGS:-}" ]]; then build_args+=(${DOCKER_BUILD_ARGS}); fi
if [[ "$NATIVE" == true ]]; then build_args+=(--build-arg "NATIVE_DIR=${NATIVE_DIR}"); fi

docker "${build_args[@]}" \
    --build-arg "HADOOP_VERSION=${HADOOP_VERSION}" \
    -f "$HADOOP_DIR/$DOCKERFILE" \
    -t "$IMAGE" \
    "$HADOOP_DIR"

echo ""
echo "Build complete: ${IMAGE}"
