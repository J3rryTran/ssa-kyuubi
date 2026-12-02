#!/usr/bin/env bash
#
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# Read a mounted Secret, not an environment variable or JVM argument.
set +x
set +a
set -euo pipefail
umask 077

fail() {
  printf '%s\n' 'JDBC authentication configuration is unavailable; Gateway was not started.' >&2
  exit 1
}

[[ $# -ge 4 && $3 == -- ]] || fail
source_conf=$1
password_file=$2
shift 3
[[ -r "$source_conf/kyuubi-defaults.conf" && -r "$password_file" ]] || fail

# Reject NUL, embedded newlines and whitespace; accept one optional terminal LF.
# This is the PostgreSQL reader password, NOT the logical Gateway SA secret.
unset password
password=
if IFS= read -r -d '' password < "$password_file"; then
  fail
fi
password=${password%$'\n'}
valid_password() {
  local LC_ALL=C
  [[ "$1" =~ ^[!-~]{1,4096}$ ]]
}
valid_password "$password" || fail

# /dev/shm is the container's tmpfs; no PVC/fsGroup ownership changes are needed.
runtime_conf=$(mktemp -d /dev/shm/kyuubi-jdbc-conf.XXXXXXXX) || fail
chmod 0700 "$runtime_conf"
for source_file in "$source_conf"/*; do
  [[ -f "$source_file" ]] || continue
  [[ ${source_file##*/} != with-jdbc-auth.sh ]] || continue
  cp -L -- "$source_file" "$runtime_conf/"
  chmod 0600 "$runtime_conf/${source_file##*/}"
done

# Java Properties needs literal backslashes escaped. Other accepted characters
# are safe inside a value after '='. Never eval or expand file/query contents.
password=${password//\\/\\\\}
printf '\nkyuubi.authentication.jdbc.password=%s\n' "$password" \
  >> "$runtime_conf/kyuubi-defaults.conf"
unset password password_file
export KYUUBI_CONF_DIR="$runtime_conf"
exec "$@"
