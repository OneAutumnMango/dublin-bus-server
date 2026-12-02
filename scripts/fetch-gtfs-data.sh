#!/usr/bin/env bash
#
# Downloads the static TFI/NTA GTFS feed and filters it down to the stops served by
# the operators covered by the GTFS-Realtime API (Dublin Bus, Bus Éireann, Go-Ahead
# Ireland, Luas, Irish Rail), writing a compact JSON resource the server bundles and reads at startup.
#
#   ./scripts/fetch-gtfs-data.sh          # fetch + filter (re-run to refresh)
#   ./scripts/fetch-gtfs-data.sh --check  # report whether the resource is present
#   ./scripts/fetch-gtfs-data.sh --no-shapes    # skip route geometry (much smaller bundle)
#   ./scripts/fetch-gtfs-data.sh --no-patterns  # skip per-route stop sequences
#
# No API key needed - this is the free static GTFS zip.

set -euo pipefail

readonly REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# Overridable (the server checks the same URL for republishes); keep the default in step with ServerConfig.
readonly GTFS_URL="${GTFS_ZIP_URL:-https://www.transportforireland.ie/transitData/Data/GTFS_Realtime.zip}"
OUT_FILE="${GTFS_STATIC_PATH:-$REPO_ROOT/src/main/resources/gtfs_static.json}"
readonly AGENCY_NAME_PATTERN="${GTFS_AGENCY_PATTERN:-Dublin Bus|Bus.?Éireann|Bus.?Eireann|Go.?Ahead|LUAS|Irish Rail}"

CHECK_ONLY=0
FILTER_FLAGS=()

if [[ -t 1 ]]; then
  C_RESET=$'\033[0m'; C_INFO=$'\033[36m'; C_OK=$'\033[32m'; C_ERR=$'\033[31m'
else
  C_RESET=''; C_INFO=''; C_OK=''; C_ERR=''
fi

info() { printf '%s==>%s %s\n' "$C_INFO" "$C_RESET" "$*"; }
ok()   { printf '%s  ok%s %s\n' "$C_OK" "$C_RESET" "$*"; }
die()  { printf '%s err%s %s\n' "$C_ERR" "$C_RESET" "$*" >&2; exit 1; }

usage() { sed -n '2,12p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0; }

while [[ $# -gt 0 ]]; do
  case "$1" in
    --check)        CHECK_ONLY=1 ;;
    --no-shapes)    FILTER_FLAGS+=(--no-shapes) ;;
    --no-patterns)  FILTER_FLAGS+=(--no-patterns) ;;
    --out)          OUT_FILE="${2:?--out needs a path}"; shift ;;
    -h|--help)      usage ;;
    *)              die "unknown option: $1 (try --help)" ;;
  esac
  shift
done

if (( CHECK_ONLY )); then
  # Look at the header only: parsing the whole bundle with json.load needs ~3GB of RAM.
  [[ -s "$OUT_FILE" ]] && head -c 12 "$OUT_FILE" | grep -q '^{"version"' \
    && ok "$(du -h "$OUT_FILE" | cut -f1) bundle in $OUT_FILE" \
    || { echo "missing or not a bundle: $OUT_FILE"; exit 1; }
  exit 0
fi

command -v python3 >/dev/null 2>&1 || die "python3 is required"
command -v unzip >/dev/null 2>&1 || die "unzip is required"

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

info "Downloading static GTFS"
curl -fsSL --progress-bar -D "$TMP_DIR/headers" -o "$TMP_DIR/gtfs.zip" "$GTFS_URL"

info "Extracting"
unzip -q -o "$TMP_DIR/gtfs.zip" -d "$TMP_DIR/gtfs" \
  agency.txt routes.txt trips.txt stop_times.txt stops.txt shapes.txt \
  calendar.txt calendar_dates.txt
rm -f "$TMP_DIR/gtfs.zip"  # no longer needed; frees ~120MB of temp space (and page cache)

info "Filtering to $AGENCY_NAME_PATTERN (this reads ~700MB, give it a minute)"
mkdir -p "$(dirname "$OUT_FILE")"
# nice: when the server runs this itself, live requests should win over the filter for CPU.
summary="$(nice -n 10 python3 "$REPO_ROOT/scripts/filter_gtfs.py" \
  "$TMP_DIR/gtfs" "$OUT_FILE" "$AGENCY_NAME_PATTERN" "${FILTER_FLAGS[@]+"${FILTER_FLAGS[@]}"}")"
echo "$summary"

# The filter reports what it wrote ("stops=N ..."); re-parsing the ~300MB bundle here would cost ~3GB of RAM.
count="$(sed -n 's/^stops=\([0-9][0-9]*\) .*/\1/p' <<<"$summary")"
(( ${count:-0} > 0 )) || die "filter produced no stops - check AGENCY_NAME_PATTERN against $TMP_DIR/gtfs/agency.txt"
ok "wrote $(du -h "$OUT_FILE" | cut -f1) to $OUT_FILE"

# Remember which published version this bundle came from; the server compares it with the live ETag to
# notice a republish. Taken from this download's own headers (the last block, if redirected) so a
# republish between a check and the download cannot be missed. No ETag: drop any stale record.
etag="$(tr -d '\r' < "$TMP_DIR/headers" | awk 'tolower($1) == "etag:" { sub(/^[^:]*: */, ""); v = $0 } END { print v }')"
if [[ -n "$etag" ]]; then
  printf '%s\n' "$etag" > "$OUT_FILE.etag.tmp" && mv "$OUT_FILE.etag.tmp" "$OUT_FILE.etag"
else
  rm -f "$OUT_FILE.etag"
fi
