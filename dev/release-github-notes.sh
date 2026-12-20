#!/usr/bin/env bash
# Print the GitHub Release notes of a tag: docs/releases/<tag>.md, then a Changes list with the
# title of every pull request merged since the previous release tag, without the release PRs.
# Usage: release-github-notes.sh <tag>. Needs the history and tags of the checkout.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
tag=$1
cat "docs/releases/$tag.md"
range=$tag
if previous="$(git describe --tags --abbrev=0 --match 'v[0-9]*.[0-9]*.[0-9]*' "$tag^" 2>/dev/null)"; then
  range="$previous..$tag"
fi
changes="$(git log --first-parent --format=%s "$range" | grep -E ' \(#[0-9]+\)$' | grep -vE '^Prepare release ' || true)"
if [[ -n "$changes" ]]; then
  printf '\n## Changes\n\n'
  while IFS= read -r line; do printf -- '- %s\n' "$line"; done <<< "$changes"
fi
