#!/usr/bin/env bash
# Builds the version in app/build.gradle.kts and publishes it on GitHub, where the app looks for updates.
# Needs the signing key (see README.md) and GitHub's own tool, logged in once with "gh auth login".
set -euo pipefail
cd "$(dirname "$0")"
stop() { echo "$1" >&2; exit 1; }

command -v gh > /dev/null || stop "Install GitHub's tool gh and run \"gh auth login\" first."
[ -f keystore.properties ] || stop "There's no keystore.properties, so the app can't be signed."
[ -z "$(git status --porcelain)" ] || stop "Commit your changes first."
version=$(sed -n 's/^ *versionName = "\(.*\)"$/\1/p' app/build.gradle.kts)
commit=$(git rev-parse HEAD)
gh api "repos/{owner}/{repo}/commits/$commit" --silent || stop "GitHub doesn't have the last commit. Push it first."

./gradlew :engine:test :app:testDebugUnitTest :app:assembleRelease
mkdir -p build
apk="build/ZaBu-$version.apk"
cp app/build/outputs/apk/release/app-release.apk "$apk"

# What's new, which the app shows too: the titles of the commits since the version before.
before=$(git log --format=%H --grep '^Raise the version to ' --skip 1 -1)
notes=$(git log --reverse --format='- %s' "$before..HEAD" | grep -v '^- Raise the version to ' || true)
gh release create "v$version" "$apk" --target "$commit" --title "ZaBu $version" --notes "$notes"
