#!/usr/bin/env bash
# Temporary: checks a SNAPSHOT in the Central Portal snapshot repository. Do not merge.
# It reads only public data: the snapshot files and the public key on keys.openpgp.org.
#
# Checks:
#   1. maven-metadata.xml for the version exists, and its latest snapshot is from this run.
#   2. The jar, sources jar, javadoc jar and pom are there (Maven Central needs them for a release).
#   3. Each file has a .asc signature made with the release key.
#   4. The pom has the fields that Maven Central needs for a release.
set -euo pipefail

VERSION="${1:?usage: verify-snapshot.sh <version ending in -SNAPSHOT>}"
REPO_URL="${SNAPSHOT_REPO_URL:-https://central.sonatype.com/repository/maven-snapshots}"
GROUP_PATH="co/elastic/support"
ARTIFACT="diagnostics"
EXPECTED_FPR="09262A6CF56B5C17D507090E2B614069CD4C1C49"
KEY_URL="https://keys.openpgp.org/vks/v1/by-fingerprint/${EXPECTED_FPR}"

case "$VERSION" in
  *-SNAPSHOT) ;;
  *) echo "Version must end in -SNAPSHOT: $VERSION" >&2; exit 2 ;;
esac

WORK_DIR=$(mktemp -d)
export GNUPGHOME="$WORK_DIR/gnupg"
cleanup() {
  gpgconf --kill all >/dev/null 2>&1 || true
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT
mkdir -m 700 "$GNUPGHOME"

failures=0
ok() { echo "OK: $*"; }
fail() { echo "FAIL: $*"; failures=$((failures + 1)); }

fetch() {
  curl -fsS --retry 3 --retry-delay 5 -o "$2" "$1"
}

base="$REPO_URL/$GROUP_PATH/$ARTIFACT/$VERSION"
echo "--- :mag: Snapshot metadata: $base/maven-metadata.xml"
if ! fetch "$base/maven-metadata.xml" "$WORK_DIR/maven-metadata.xml"; then
  echo "^^^ +++"
  echo "FAIL: no maven-metadata.xml for $VERSION"
  exit 1
fi

# Prints one line per file: "<classifier or -> <extension> <value>".
# Fails if the latest snapshot is older than MAX_AGE_MINUTES, or if a file is
# not from the latest snapshot, so that a re-run cannot pass on older files.
if ! python3 -I - "$WORK_DIR/maven-metadata.xml" "$VERSION" "${MAX_AGE_MINUTES:-60}" > "$WORK_DIR/files.txt" <<'PY'
import sys
import xml.etree.ElementTree as ET
from datetime import datetime, timedelta, timezone

path, version, max_age = sys.argv[1], sys.argv[2], int(sys.argv[3])
root = ET.parse(path).getroot()
timestamp = root.findtext("versioning/snapshot/timestamp", "")
build = root.findtext("versioning/snapshot/buildNumber", "")
if not timestamp or not build:
    sys.exit("FAIL: no snapshot timestamp or buildNumber in maven-metadata.xml")
expected = f"{version[:-len('-SNAPSHOT')]}-{timestamp}-{build}"
print(f"latest snapshot: {expected}", file=sys.stderr)

age = datetime.now(timezone.utc) - datetime.strptime(timestamp, "%Y%m%d.%H%M%S").replace(tzinfo=timezone.utc)
if age > timedelta(minutes=max_age):
    sys.exit(f"FAIL: the latest snapshot is {int(age.total_seconds() // 60)} minutes old (limit {max_age})")

bad = 0
for sv in root.iterfind("versioning/snapshotVersions/snapshotVersion"):
    ext = sv.findtext("extension", "")
    if ext.endswith(".asc"):
        continue
    value = sv.findtext("value", "")
    classifier = sv.findtext("classifier") or "-"
    if value != expected:
        print(f"FAIL: {classifier} {ext} is from {value}, not from {expected}", file=sys.stderr)
        bad += 1
        continue
    print(classifier, ext, value)
sys.exit(1 if bad else 0)
PY
then
  echo "^^^ +++"
  echo "FAIL: maven-metadata.xml is not from this upload"
  exit 1
fi
cat "$WORK_DIR/files.txt"

for want in "- jar" "sources jar" "javadoc jar" "- pom"; do
  if grep -q "^$want " "$WORK_DIR/files.txt"; then
    ok "file present: $want"
  else
    fail "file missing: $want"
  fi
done

echo "--- :key: Release public key"
if fetch "$KEY_URL" "$WORK_DIR/key.asc" && gpg --batch --quiet --import "$WORK_DIR/key.asc" 2>/dev/null; then
  ok "imported $EXPECTED_FPR from keys.openpgp.org"
else
  echo "^^^ +++"
  echo "FAIL: cannot import the public key from $KEY_URL"
  exit 1
fi

echo "--- :lock: Signatures"
while read -r classifier ext value; do
  name="$ARTIFACT-$value"
  [ "$classifier" != "-" ] && name="$name-$classifier"
  name="$name.$ext"
  if ! fetch "$base/$name" "$WORK_DIR/$name" || ! fetch "$base/$name.asc" "$WORK_DIR/$name.asc"; then
    fail "$name: file or .asc missing"
    continue
  fi
  status=$(gpg --batch --status-fd 1 --verify "$WORK_DIR/$name.asc" "$WORK_DIR/$name" 2>/dev/null || true)
  # GOODSIG: the key is not expired or revoked. VALIDSIG <signing key fpr> ... <primary key fpr>
  if echo "$status" | awk -v fpr="$EXPECTED_FPR" '
      $2 == "GOODSIG" { good = 1 }
      $2 == "VALIDSIG" && ($3 == fpr || $NF == fpr) { valid = 1 }
      END { exit !(good && valid) }'; then
    ok "$name: valid signature by $EXPECTED_FPR"
  else
    fail "$name: no valid signature by $EXPECTED_FPR"
  fi
done < "$WORK_DIR/files.txt"

echo "--- :page_facing_up: pom fields"
pom_value=$(awk '$1 == "-" && $2 == "pom" { print $3 }' "$WORK_DIR/files.txt" | head -n 1)
if [ -n "$pom_value" ] && [ -s "$WORK_DIR/$ARTIFACT-$pom_value.pom" ]; then
  if python3 -I - "$WORK_DIR/$ARTIFACT-$pom_value.pom" <<'PY'
import sys
import xml.etree.ElementTree as ET

ns = {"m": "http://maven.apache.org/POM/4.0.0"}
root = ET.parse(sys.argv[1]).getroot()
missing = [
    path for path in (
        "m:name", "m:description", "m:url",
        "m:licenses/m:license/m:name",
        "m:developers/m:developer",
        "m:scm/m:url", "m:scm/m:connection",
    )
    if root.find(path, ns) is None
]
for path in missing:
    print("missing in pom:", path.replace("m:", ""))
sys.exit(1 if missing else 0)
PY
  then
    ok "pom has name, description, url, license, developer and scm"
  else
    fail "pom misses fields that Maven Central needs for a release"
  fi
else
  fail "pom not downloaded"
fi

if [ "$failures" -gt 0 ]; then
  echo "^^^ +++"
  echo "$failures check(s) failed"
  exit 1
fi
echo "All snapshot checks passed for $VERSION"
