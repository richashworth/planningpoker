#!/bin/sh
# Prints the version to stamp into a build that has no .git directory.
# Usage: resolve-version.sh <commit-sha>
# Never fails: a lookup problem yields 0.0.0-dev so it cannot block a deploy.
sha="$1"
repo="${VERSION_REPO:-https://github.com/richashworth/planningpoker.git}"

latest=$(GIT_TERMINAL_PROMPT=0 timeout 20 git ls-remote --tags --refs --sort=-v:refname "$repo" 'v*' | head -n 1)
tag_sha=$(printf '%s' "$latest" | cut -f1)
version=$(printf '%s' "$latest" | sed 's#.*refs/tags/v##')
version="${version:-0.0.0-dev}"

if [ -n "$sha" ] && [ "$sha" != "$tag_sha" ]; then
    version="$version+$(printf '%s' "$sha" | cut -c1-7)"
fi
echo "$version"
