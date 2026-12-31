#!/usr/bin/env bash
# Resumable, parallel, sha512-verified download used by spark/pom-spark-*.xml.
#
# Apache hosts throttle each connection (archive.apache.org ~30 KB/s), so the file is split
# into byte ranges fetched over several connections. Each range resumes where it
# stopped, so a stalled connection or a re-run never starts from zero.
#
# Mirrors are tried in order. Some networks cannot reach every Apache host, so the next
# mirror is used when one cannot be reached; parts already fetched are kept.
#
# Usage: fetch-apache.sh <path> <sha512> <output-file> <connections> "<mirror> [<mirror>...]"
set -euo pipefail

REL_PATH="$1"
SHA512="$2"
OUT="$3"
CONNECTIONS="${4:-8}"
read -r -a MIRRORS <<< "${5:-https://dlcdn.apache.org}"
MAX_ROUNDS="${FETCH_MAX_ROUNDS:-200}"

verify() { echo "${SHA512}  $1" | sha512sum -c --status -; }

mkdir -p "$(dirname "$OUT")"
if [[ -f "$OUT" ]] && verify "$OUT"; then
    echo "[fetch] cached, sha512 OK: $OUT"
    exit 0
fi
rm -f "$OUT"
PARTS="${OUT}.parts"

fetch_part() {
    local url=$1 i=$2 start=$(( $2 * CHUNK )) end=$(( ($2 + 1) * CHUNK - 1 ))
    (( end >= SIZE )) && end=$(( SIZE - 1 ))
    local want=$(( end - start + 1 )) part="$PARTS/$i" have round=0
    touch "$part"
    while :; do
        have=$(stat -c %s "$part")
        (( have == want )) && return 0
        if (( have > want )); then : > "$part"; continue; fi
        (( ++round > MAX_ROUNDS )) && { echo "[fetch] part $i gave up" >&2; return 1; }
        # --speed-limit/--speed-time abort a stalled connection; the loop resumes it
        curl -sSL --connect-timeout 30 --speed-limit 1024 --speed-time 60 \
            -r "$(( start + have ))-$end" "$url" >> "$part" || sleep 5
    done
}

# Returns non-zero when this mirror cannot be used, so the caller tries the next one
download() {
    local url=$1 pids=() failed=0 n i done_bytes
    local code
    code=$(curl -sIL -o /dev/null -w '%{http_code}' --connect-timeout 15 --retry 2 "$url") || true
    if [[ "$code" != 200 ]]; then
        echo "[fetch] $url returned HTTP ${code:-none}" >&2
        return 1
    fi
    SIZE=$(curl -sSIL --connect-timeout 15 --retry 2 "$url" \
        | tr -d '\r' | awk 'tolower($1)=="content-length:" {n=$2} END {print n}') || true
    if [[ -z "$SIZE" || "$SIZE" -le 0 ]]; then
        echo "[fetch] cannot read size of $url" >&2
        return 1
    fi
    echo "[fetch] $url ($((SIZE / 1024 / 1024)) MB, $CONNECTIONS connections)"

    # Parts depend on the file, not the mirror, so they are reused across mirrors
    local stamp="$PARTS/source"
    if [[ ! -f "$stamp" || "$(cat "$stamp")" != "$REL_PATH $SIZE $CONNECTIONS" ]]; then
        rm -rf "$PARTS"
    fi
    mkdir -p "$PARTS"
    echo "$REL_PATH $SIZE $CONNECTIONS" > "$stamp"

    CHUNK=$(( (SIZE + CONNECTIONS - 1) / CONNECTIONS ))
    for (( i = 0; i < CONNECTIONS; i++ )); do
        (( i * CHUNK < SIZE )) || break
        fetch_part "$url" "$i" &
        pids+=($!)
    done

    # Progress line every 30 s while parts download
    while [[ -n "$(jobs -rp)" ]]; do
        sleep 30
        done_bytes=$(cat "$PARTS"/[0-9]* 2>/dev/null | wc -c)
        echo "[fetch] $((done_bytes / 1024 / 1024))/$((SIZE / 1024 / 1024)) MB"
    done

    for pid in "${pids[@]}"; do wait "$pid" || failed=1; done
    (( failed == 0 )) || { echo "[fetch] download failed: $url" >&2; return 1; }

    n=${#pids[@]}
    for (( i = 0; i < n; i++ )); do cat "$PARTS/$i"; done > "$OUT.tmp"
    if ! verify "$OUT.tmp"; then
        echo "[fetch] sha512 mismatch for $url; cached parts removed" >&2
        rm -rf "$OUT.tmp" "$PARTS"
        return 1
    fi
    mv "$OUT.tmp" "$OUT"
    rm -rf "$PARTS"
}

for mirror in "${MIRRORS[@]}"; do
    if download "${mirror%/}/$REL_PATH"; then
        echo "[fetch] done, sha512 OK: $OUT"
        exit 0
    fi
    echo "[fetch] mirror failed: $mirror" >&2
done
echo "[fetch] all mirrors failed for $REL_PATH: ${MIRRORS[*]}" >&2
exit 1
