#!/usr/bin/env bash
# Makes sure the companion release for an app release exists and prints its tag.
#
#   engines-release.sh <app tag V*.*.*> <commit sha>
#
# From the release after V1.0.6 on, the downloadable engine programs (MaximusEngine-*.so.gz, MaximusEngines.json),
# the corresponding-source archives (*-source.tar.gz) and the Windows engine ZIPs are published on a companion
# release, tag engines-<app tag> (engines-V1.0.7 for V1.0.7). It is a published prerelease and never "Latest", so
# releases/latest, the Android update check and the Windows update check (which skips prereleases) keep pointing at
# the app release, while every asset on it stays downloadable at
# https://github.com/<repo>/releases/download/engines-<app tag>/<asset>, the URLs the apps pin by SHA-256.
#
# Used by release.yml (Android) and windows-desktop.yml (publish job); whichever runs first creates it. Needs GH_TOKEN
# with contents: write and GITHUB_REPOSITORY.
set -euo pipefail

app_tag="${1:?app tag}"
sha="${2:?commit sha}"
repo="${GITHUB_REPOSITORY:?GITHUB_REPOSITORY}"
[[ "$app_tag" =~ ^V[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "::error::bad app tag $app_tag" >&2; exit 1; }
[[ "$sha" =~ ^[0-9a-f]{40}$ ]] || { echo "::error::bad commit sha $sha" >&2; exit 1; }
tag="engines-$app_tag"
title="Engines for $app_tag"
notes="$(printf 'Engine downloads and corresponding-source archives for MAXIMUS VPN %s.\n\nThis is not an app release: install the app from https://github.com/%s/releases/tag/%s. The apps download the engines here on demand and accept a file only when its size and SHA-256 match the pins inside the signed app.' "$app_tag" "$repo" "$app_tag")"

if ! gh release view "$tag" --repo "$repo" >/dev/null 2>&1; then
  # The other workflow may create it at the same moment; then the create fails and the view below succeeds.
  gh release create "$tag" --repo "$repo" --target "$sha" --title "$title" --notes "$notes" --prerelease --latest=false >&2 ||
    gh release view "$tag" --repo "$repo" >/dev/null
fi
# Published (draft assets cannot be downloaded without a token), prerelease and not Latest, every time.
gh release edit "$tag" --repo "$repo" --title "$title" --notes "$notes" --draft=false --prerelease --latest=false >/dev/null
state="$(gh release view "$tag" --repo "$repo" --json isDraft,isPrerelease --jq '"\(.isDraft) \(.isPrerelease)"')"
[ "$state" = "false true" ] || { echo "::error::$tag must be a published prerelease (draft prerelease: $state)" >&2; exit 1; }
latest="$(gh api "repos/$repo/releases/latest" --jq .tag_name 2>/dev/null || true)"
[ "$latest" != "$tag" ] || { echo "::error::$tag became the Latest release" >&2; exit 1; }
echo "$tag"
