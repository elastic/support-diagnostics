#!/usr/bin/env bash
# Temporary check: can this pipeline read the Maven Central secrets, do they work,
# and can it publish a signed SNAPSHOT to the Central snapshots repository?
# It publishes no release and prints no secret values.
set -euo pipefail
set +x

VAULT_PREFIX="kv/ci-shared/release-eng/team-release-secrets/support"
NAMESPACE="co.elastic.support"
ARTIFACT="diagnostics"
PUBLISHED_VERSION="9.3.1"
SNAPSHOTS_URL="https://central.sonatype.com/repository/maven-snapshots"
# Local tests can set CHECK_GRADLE_TASK to a task that does not upload.
GRADLE_TASK="${CHECK_GRADLE_TASK:-publishMavenJavaPublicationToOssrhSnapshotsRepository}"

WORK_DIR="$(mktemp -d)"
chmod 700 "$WORK_DIR"
GNUPG_DIR="$WORK_DIR/gnupg"
PASS_FILE="$WORK_DIR/pass"
SIGNING_FPR=""

cleanup() {
  gpgconf --homedir "$GNUPG_DIR" --kill all >/dev/null 2>&1 || true
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

failures=0
ok() { echo ":white_check_mark: $*"; }
warn() { echo ":warning: $*"; }
fail() {
  echo "^^^ +++"
  echo ":x: $*"
  failures=$((failures + 1))
}

# vault_get <args...>: "vault kv get" with retries, as the Buildkite Vault docs recommend.
vault_get() {
  local attempt
  for attempt in 1 2 3; do
    if vault kv get "$@"; then
      return 0
    fi
    echo "vault kv get failed (attempt $attempt of 3)" >&2
    sleep 5
  done
  return 1
}

# read_field <secret> <field>: prints one field of a secret.
read_field() {
  vault_get -field="$2" "$VAULT_PREFIX/$1"
}

# prop_escape <value>: escapes a value for a Java properties file.
# Every character that is not an ASCII letter or digit becomes \uXXXX (UTF-16).
# The value goes through stdin, so it is not on a command line.
prop_escape() {
  printf '%s' "$1" | python3 -I -c '
import sys
data = sys.stdin.buffer.read().decode("utf-8")
out = []
for ch in data:
    if ch.isascii() and ch.isalnum():
        out.append(ch)
    else:
        units = ch.encode("utf-16-be")
        out.extend("\\u%02x%02x" % (units[i], units[i + 1]) for i in range(0, len(units), 2))
sys.stdout.write("".join(out))
'
}

# write_auth_header <file> <scheme>: writes an Authorization header for the Portal token.
# curl reads it with "-H @file", so the token is not on a command line.
write_auth_header() {
  local user pass
  user="$(read_field maven_central username)" || return 1
  pass="$(read_field maven_central password)" || return 1
  (
    umask 077
    printf 'Authorization: %s %s\n' "$2" "$(printf '%s:%s' "$user" "$pass" | base64 | tr -d '\n')" >"$1"
  )
}

check_field_names() {
  local secret names
  for secret in maven_central gpg; do
    if names="$(vault_get -format=json "$VAULT_PREFIX/$secret" |
      python3 -c 'import json, sys; print(" ".join(sorted(json.load(sys.stdin)["data"]["data"])))')"; then
      ok "$VAULT_PREFIX/$secret fields: $names"
    else
      fail "Cannot read $VAULT_PREFIX/$secret"
    fi
  done
}

check_token() {
  local header="$WORK_DIR/bearer.hdr" body="$WORK_DIR/response.json" code
  write_auth_header "$header" Bearer || return 1

  # Read-only Publisher API call: is a version that already exists published?
  code="$(curl -sS -o "$body" -w '%{http_code}' --max-time 30 -H @"$header" \
    "https://central.sonatype.com/api/v1/publisher/published?namespace=$NAMESPACE&name=$ARTIFACT&version=$PUBLISHED_VERSION")" || return 1
  echo "Publisher API: HTTP $code $(head -c 200 "$body")"
  [[ "$code" == "200" ]] || return 1

  # Read-only OSSRH Staging API call, scoped to the namespace. Information only.
  code="$(curl -sS -o "$body" -w '%{http_code}' --max-time 30 -H @"$header" \
    "https://ossrh-staging-api.central.sonatype.com/manual/search/repositories?ip=any&profile_id=$NAMESPACE")" || code="error"
  if [[ "$code" == "200" ]]; then
    ok "OSSRH Staging API accepts the token for $NAMESPACE"
  else
    warn "OSSRH Staging API search for $NAMESPACE: HTTP $code (information only)"
  fi
}

check_gpg() {
  local key_file="$WORK_DIR/key.asc" data="$WORK_DIR/test.txt"
  local key_id expires fprs
  mkdir -m 700 "$GNUPG_DIR"

  if read_field gpg private_key >"$key_file" 2>/dev/null; then
    echo "Key source: field private_key"
  elif read_field gpg keyring | base64 -d >"$key_file"; then
    echo "Key source: field keyring"
  else
    echo "No private_key or keyring field"
    return 1
  fi
  gpg --homedir "$GNUPG_DIR" --batch --quiet --import "$key_file" || return 1
  (
    umask 077
    read_field gpg passphase >"$PASS_FILE"
  ) || return 1

  echo "support-diagnostics signing check" >"$data"
  gpg --homedir "$GNUPG_DIR" --batch --quiet --pinentry-mode loopback --passphrase-file "$PASS_FILE" \
    --detach-sign --output "$data.sig" "$data" || return 1
  gpg --homedir "$GNUPG_DIR" --batch --quiet --verify "$data.sig" "$data" || return 1
  ok "Signed and verified a test file"

  # The first fpr line is the primary key. The other fpr lines are subkeys.
  fprs="$(gpg --homedir "$GNUPG_DIR" --batch --with-colons --list-secret-keys | awk -F: '/^fpr:/ {print toupper($10)}')"
  SIGNING_FPR="$(head -n 1 <<<"$fprs")"
  expires="$(gpg --homedir "$GNUPG_DIR" --batch --with-colons --list-secret-keys | awk -F: '/^sec:/ {print $7; exit}')"
  key_id="$(read_field gpg key_id)" || return 1
  key_id="${key_id//[[:space:]]/}"
  key_id="${key_id#0x}"
  key_id="${key_id#0X}"
  key_id="${key_id^^}"
  echo "Fingerprint: $SIGNING_FPR"
  echo "key_id field: $key_id"
  if [[ -n "$expires" ]]; then
    echo "Expires: $(date -u -d "@$expires" +%Y-%m-%d)"
  else
    echo "Expires: never"
  fi
  if [[ ! "$key_id" =~ ^([0-9A-F]{8}|[0-9A-F]{16}|[0-9A-F]{40})$ ]]; then
    echo "The key_id field is not 8, 16 or 40 hex characters"
    return 1
  fi
  if [[ "$SIGNING_FPR" == *"$key_id" ]]; then
    echo "key_id matches the primary key"
  elif awk -v k="$key_id" 'substr($0, length($0) - length(k) + 1) == k {found = 1} END {exit !found}' <<<"$fprs"; then
    warn "key_id matches a subkey, not the primary key. Central verifies with the primary key."
  else
    echo "The key_id field does not match the key"
    return 1
  fi
}

# Central accepts keys from keyserver.ubuntu.com, keys.openpgp.org and pgp.mit.edu.
# Information only: a SNAPSHOT is not validated, so this does not stop the publish.
check_keyservers() {
  local code found=0
  code="$(curl -sS -o /dev/null -w '%{http_code}' --max-time 30 \
    "https://keys.openpgp.org/vks/v1/by-fingerprint/$SIGNING_FPR")" || code="error"
  echo "keys.openpgp.org: HTTP $code"
  [[ "$code" == "200" ]] && found=1
  code="$(curl -sS -o /dev/null -w '%{http_code}' --max-time 30 \
    "https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x$SIGNING_FPR")" || code="error"
  echo "keyserver.ubuntu.com: HTTP $code"
  [[ "$code" == "200" ]] && found=1
  ((found == 1))
}

publish_snapshot() {
  local base_version snapshot_version image user pass passphrase code
  local props="$WORK_DIR/gradle.properties" ring="$WORK_DIR/secring.gpg" log="$WORK_DIR/gradle.log"
  local header="$WORK_DIR/basic.hdr" meta="$WORK_DIR/maven-metadata.xml"

  base_version="$(awk -F= '$1 == "version" {print $2; exit}' gradle.properties)"
  snapshot_version="${base_version}-ci-check-SNAPSHOT"
  image="$(awk '$1 == "FROM" {print $2; exit}' Dockerfile.test)"
  echo "Version: $snapshot_version"
  echo "Gradle task: $GRADLE_TASK"
  echo "Image: $image"

  user="$(read_field maven_central username)" || return 1
  pass="$(read_field maven_central password)" || return 1
  passphrase="$(<"$PASS_FILE")"
  (
    umask 077
    gpg --homedir "$GNUPG_DIR" --batch --pinentry-mode loopback --passphrase-file "$PASS_FILE" \
      --export-secret-keys "$SIGNING_FPR" >"$ring" || exit 1
    u="$(prop_escape "$user")" || exit 1
    p="$(prop_escape "$pass")" || exit 1
    s="$(prop_escape "$passphrase")" || exit 1
    {
      printf 'ossrhUsername=%s\n' "$u"
      printf 'ossrhPassword=%s\n' "$p"
      printf 'signing.keyId=%s\n' "${SIGNING_FPR: -8}"
      printf 'signing.password=%s\n' "$s"
      printf 'signing.secretKeyRingFile=/secrets/secring.gpg\n'
    } >"$props" || exit 1
  ) || return 1
  if [[ ! -s "$ring" ]]; then
    echo "The secret key export is empty"
    return 1
  fi

  # Same JDK image as the tests. The checkout is copied in, so the build writes no root-owned files here.
  # shellcheck disable=SC2016 # $1 and $2 expand in the container shell.
  docker run --rm --user root \
    -v "$PWD:/src:ro" \
    -v "$props:/gradle-home/gradle.properties:ro" \
    -v "$ring:/secrets/secring.gpg:ro" \
    -e GRADLE_USER_HOME=/gradle-home \
    -e GRADLE_OPTS="-Xmx512m -XX:MaxMetaspaceSize=256m" \
    "$image" \
    sh -c 'mkdir -p /app && cp -a /src/. /app/ && cd /app && ./gradlew --no-daemon --console=plain "-Pversion=$1" "$2"' \
    sh "$snapshot_version" "$GRADLE_TASK" 2>&1 | tee "$log" || {
    echo "Gradle failed. On a 401/403 upload error, check that SNAPSHOTs are enabled for $NAMESPACE in the Central Portal."
    return 1
  }

  if grep -qx '> Task :signMavenJavaPublication' "$log"; then
    ok "Gradle signed the publication"
  else
    echo "Gradle did not sign the publication (task missing or SKIPPED)"
    return 1
  fi

  if [[ "$GRADLE_TASK" != *ToOssrhSnapshotsRepository ]]; then
    warn "Upload check skipped: $GRADLE_TASK does not upload"
    return 0
  fi
  write_auth_header "$header" Basic || return 1
  code="$(curl -sS -o "$meta" -w '%{http_code}' --max-time 30 -H @"$header" \
    "$SNAPSHOTS_URL/${NAMESPACE//.//}/$ARTIFACT/$snapshot_version/maven-metadata.xml")" || return 1
  echo "Snapshot metadata: HTTP $code"
  [[ "$code" == "200" ]] || return 1
  grep -o -E '<(timestamp|buildNumber|extension)>[^<]*' "$meta" | sed 's/^<//; s/>/: /' | sort -u
}

echo "--- :vault: Vault access"
check_field_names

echo "--- :key: Central Portal token"
if check_token; then
  ok "Central Portal token authenticates (the SNAPSHOT upload tests the publish rights)"
else
  fail "Central Portal token check failed"
fi

echo "--- :lock: GPG signing key"
if check_gpg; then
  ok "GPG key imports, signs and verifies"
  if check_keyservers; then
    ok "Public key is on a keyserver that Central uses"
  else
    warn "Public key not found on keys.openpgp.org or keyserver.ubuntu.com. A release would fail validation."
  fi
else
  fail "GPG key check failed"
fi

echo "--- :gradle: SNAPSHOT publish"
if ((failures > 0)); then
  fail "SNAPSHOT publish skipped: an earlier check failed"
elif publish_snapshot; then
  ok "SNAPSHOT publish works"
else
  fail "SNAPSHOT publish failed"
fi

echo "--- Result"
if ((failures > 0)); then
  echo ":x: $failures check(s) failed"
  exit 1
fi
ok "All checks passed"
