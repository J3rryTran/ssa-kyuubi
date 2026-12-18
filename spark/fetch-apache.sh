#!/usr/bin/env bash
# Resumable, parallel, sha512-verified download used by spark/pom-spark.xml.
#
# archive.apache.org throttles each connection (~30 KB/s), so the file is split
# into byte ranges fetched over several connections. Each range resumes where it
# stopped, so a stalled connection or a re-run never starts from zero.
#
# Usage: fetch-apache.sh <url> <sha512> <output-file> [connections]
set -euo pipefail

URL="$1"
SHA512="$2"
OUT="$3"
CONNECTIONS="${4:-8}"
MAX_ROUNDS="${FETCH_MAX_ROUNDS:-200}"

verify() { echo "${SHA512}  $1" | sha512sum -c --status -; }

mkdir -p "$(dirname "$OUT")"
if [[ -f "$OUT" ]] && verify "$OUT"; then
    echo "[fetch] cached, sha512 OK: $OUT"
    exit 0
fi
rm -f "$OUT"

SIZE=$(curl -sSIL --connect-timeout 30 --retry 5 "$URL" \
    | tr -d '\r' | awk 'tolower($1)=="content-length:" {n=$2} END {print n}')
if [[ -z "$SIZE" || "$SIZE" -le 0 ]]; then
    echo "[fetch] cannot read size of $URL" >&2
    exit 1
fi
echo "[fetch] $URL ($((SIZE / 1024 / 1024)) MB, $CONNECTIONS connections)"

PARTS="${OUT}.parts"
STAMP="$PARTS/source"
# Drop stale parts from another URL / connection count
if [[ ! -f "$STAMP" || "$(cat "$STAMP")" != "$URL $SIZE $CONNECTIONS" ]]; then
    rm -rf "$PARTS"
fi
mkdir -p "$PARTS"
echo "$URL $SIZE $CONNECTIONS" > "$STAMP"

CHUNK=$(( (SIZE + CONNECTIONS - 1) / CONNECTIONS ))

fetch_part() {
    local i=$1 start=$(( $1 * CHUNK )) end=$(( ($1 + 1) * CHUNK - 1 ))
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
            -r "$(( start + have ))-$end" "$URL" >> "$part" || sleep 5
    done
}

pids=()
for (( i = 0; i < CONNECTIONS; i++ )); do
    (( i * CHUNK < SIZE )) || break
    fetch_part "$i" &
    pids+=($!)
done

# Progress line every 30 s while parts download
while [[ -n "$(jobs -rp)" ]]; do
    sleep 30
    done_bytes=$(cat "$PARTS"/[0-9]* 2>/dev/null | wc -c)
    echo "[fetch] $((done_bytes / 1024 / 1024))/$((SIZE / 1024 / 1024)) MB"
done

failed=0
for pid in "${pids[@]}"; do wait "$pid" || failed=1; done
(( failed == 0 )) || { echo "[fetch] download failed: $URL" >&2; exit 1; }

n=${#pids[@]}
for (( i = 0; i < n; i++ )); do cat "$PARTS/$i"; done > "$OUT.tmp"
if ! verify "$OUT.tmp"; then
    echo "[fetch] sha512 mismatch for $URL; cached parts removed" >&2
    rm -rf "$OUT.tmp" "$PARTS"
    exit 1
fi
mv "$OUT.tmp" "$OUT"
rm -rf "$PARTS"
echo "[fetch] done, sha512 OK: $OUT"
