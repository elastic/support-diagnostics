#!/usr/bin/env bash
# Stops the Maven Central publish unless tag v<version> points at the commit of this build.
# Thus Maven Central gets the same commit as the GitHub release.
set -euo pipefail
# Fail instead of waiting at a password prompt.
export GIT_TERMINAL_PROMPT=0

# The repo is public, so the HTTPS lookup needs no credentials. "origin" (the checkout
# remote) is the fallback if the agent cannot use HTTPS.
REMOTES=("https://github.com/elastic/support-diagnostics.git" "origin")

version=$(sed -n 's/^version=//p' gradle.properties)
if [ -z "$version" ]; then
  echo "^^^ +++"
  echo "No version in gradle.properties."
  exit 1
fi
tag="v${version}"
head=$(git rev-parse HEAD)

missing() {
  echo "^^^ +++"
  echo "Tag ${tag} does not exist. Publish the GitHub release ${tag} from commit ${head}, then retry this step."
  exit 1
}

# Read the tag from the remote: the build checked out the code before the release tag was made.
# For an annotated tag, the "^{}" line gives the commit.
refs=""
found=false
for remote in "${REMOTES[@]}"; do
  set +e
  refs=$(git ls-remote --exit-code --tags "$remote" "refs/tags/${tag}" "refs/tags/${tag}^{}")
  rc=$?
  set -e
  case "$rc" in
    0) found=true; break ;;
    2) missing ;;
    *) echo "Cannot read the tags of ${remote} (git exit code ${rc})." ;;
  esac
done
if [ "$found" != true ]; then
  echo "^^^ +++"
  echo "Cannot read tag ${tag} from any remote."
  exit 1
fi

tagged=$(awk -v ref="refs/tags/${tag}^{}" '$2 == ref { print $1 }' <<< "$refs")
if [ -z "$tagged" ]; then
  tagged=$(awk -v ref="refs/tags/${tag}" '$2 == ref { print $1 }' <<< "$refs")
fi
# ls-remote also matches refs such as refs/tags/x/refs/tags/<tag>; those do not count.
[ -n "$tagged" ] || missing

if [ "$tagged" != "$head" ]; then
  echo "^^^ +++"
  echo "Tag ${tag} points at ${tagged}, but this build is ${head}."
  echo "Unblock the main build of ${tagged}, or bump the version in gradle.properties for a new release."
  exit 1
fi
echo "Tag ${tag} points at this commit (${head})."
