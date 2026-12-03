#!/usr/bin/env bash
# Sets the docs' install examples to a release's version, before its release:prepare (RELEASING.md), so that the tag,
# the site and the client packages, whose READMEs are in the tag, show the version they install:
#
#   src/release/set-doc-versions.sh 3.2.2
#
# It replaces the last release's version (the latest tag v<version>) in the files below, then lists any other doc that
# still names it, to check by hand: a doc may name an old version on purpose.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"

version=${1:?usage: src/release/set-doc-versions.sh <version>, for example 3.2.2}
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "The version must be like 3.2.2, was '$version'" >&2; exit 1; }
previous=$(git describe --tags --abbrev=0 --match 'v[0-9]*.[0-9]*.[0-9]*') \
  || { echo "No release tag v<version> is reachable from HEAD: fetch the tags (git fetch --tags)" >&2; exit 1; }
previous=${previous#v}
[[ $previous != "$version" ]] || { echo "$version is the last release already" >&2; exit 1; }
[[ $(printf '%s\n' "$previous" "$version" | sort -V | tail -1) == "$version" ]] \
  || { echo "$version is older than the last release, $previous" >&2; exit 1; }

# The docs whose examples install a release
files=(
  docs/tutorial.md
  docs/modules/rawdata-client-bom.md
  docs/modules/rawdata-client-rust.md
  clients/python/README.md
  clients/rust/README.md
)

pattern="(?<![0-9.])${previous//./\\.}(?![0-9])" # the version alone, not part of a longer one
for file in "${files[@]}"; do
  perl -pi -e "s/$pattern/$version/g" "$file"
done
echo "Set $previous to $version in:"
printf '  %s\n' "${files[@]}"

# RELEASING.md's example versions and the CHANGELOG name releases on purpose
excluded=(':!CHANGELOG.md' ':!RELEASING.md' ':!site/')
for file in "${files[@]}"; do
  excluded+=(":!$file")
done
if git grep --untracked -q -P "$pattern" -- '*.md' "${excluded[@]}"; then
  echo "Other docs that name $previous, to check by hand:"
  git grep --untracked -n -P "$pattern" -- '*.md' "${excluded[@]}" | sed 's/^/  /'
fi
