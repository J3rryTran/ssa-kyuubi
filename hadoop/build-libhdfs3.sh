#!/usr/bin/env bash
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements. See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License. You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

set -euo pipefail

revision=e9d43144f7e947e071bba48871af9da354d177d0
archive_sha256=9413cf0956fdf970f1260c24ebfb5b5782c14e40e45c23b563616d3450fbb86d
build_root=$(mktemp -d)
trap 'rm -rf -- "$build_root"' EXIT

printf 'Downloading pinned HAWQ source for libhdfs3 (up to 30 minutes per attempt)\n' >&2
curl --fail --silent --show-error --location --retry 3 \
    --connect-timeout 15 --max-time 1800 --speed-limit 1024 --speed-time 60 \
    "https://codeload.github.com/apache/hawq/tar.gz/$revision" \
    --output "$build_root/hawq.tar.gz"
printf '%s  %s\n' "$archive_sha256" "$build_root/hawq.tar.gz" | sha256sum --check -
tar -xzf "$build_root/hawq.tar.gz" -C "$build_root"
source_root="$build_root/hawq-$revision"
hdfs3_source="$source_root/depends/libhdfs3"

# Configure the production library independently of upstream's test executables.
sed -i \
    -e '/FIND_PACKAGE(GoogleTest REQUIRED)/d' \
    -e '/INCLUDE_DIRECTORIES(${GoogleTest_INCLUDE_DIR})/d' \
    -e '/LINK_LIBRARIES(${GoogleTest_LIBRARIES})/d' \
    -e '/ADD_SUBDIRECTORY(mock)/d' \
    -e '/ADD_SUBDIRECTORY(test)/d' \
    "$hdfs3_source/CMakeLists.txt"
# Keep the resulting binary portable across amd64 cluster nodes.
sed -i 's/ -mcpu=native//g' "$hdfs3_source/CMake/Options.cmake"
sed -i 's/-dumpversion/-dumpfullversion/g' "$hdfs3_source/CMake/Platform.cmake"
# The crc32l instruction consumes a 32-bit source operand.
sed -i 's/_mm_crc32_u32(uint32_t crc, uint64_t value)/_mm_crc32_u32(uint32_t crc, uint32_t value)/' \
    "$hdfs3_source/src/common/HWCrc32c.cpp"
cmake -S "$hdfs3_source" -B "$build_root/build" -DENABLE_SSE=OFF
cmake --build "$build_root/build" --target libhdfs3-shared -j 4

mkdir -p /opt/hdfs3/lib /opt/hdfs3/licenses
cp -a "$build_root"/build/src/libhdfs3.so* /opt/hdfs3/lib/
cp "$source_root/LICENSE" "$source_root/NOTICE" /opt/hdfs3/licenses/
printf '%s\n' "$revision" > /opt/hdfs3/SOURCE_REVISION
