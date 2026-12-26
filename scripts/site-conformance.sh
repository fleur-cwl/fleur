#!/usr/bin/env bash
#
# site-conformance.sh SITE_DIR - put the report of the latest Conformance run
# that passed on main into the built documentation site, as conformance/.
#
# GitHub deletes artifacts after 90 days; after that, the copy already on the
# site is kept. Needs `gh` with permission to read the repository's actions.
set -euo pipefail

site="${1:?usage: site-conformance.sh SITE_DIR}"
repo="${GITHUB_REPOSITORY:-fleur-cwl/fleur}"
live="${LIVE_REPORT_URL:-https://fleur-cwl.github.io/fleur/conformance/}"
tmp="$(mktemp)"
trap 'rm -f "$tmp"' EXIT

is_report() { grep -q '<title>Fleur CWL conformance</title>' "$tmp"; }

from_run() {
  local run artifact
  run="$(gh run list -R "$repo" --workflow conformance.yml --branch main --status success \
           -L 1 --json databaseId --jq '.[].databaseId')" && [[ -n "$run" ]] || return 1
  artifact="$(gh api "repos/$repo/actions/runs/$run/artifacts?name=report.html" \
                --jq '.artifacts[] | select(.expired | not) | .id')" && [[ -n "$artifact" ]] || return 1
  # uploaded unzipped, so despite its name this endpoint gives the HTML itself
  gh api "repos/$repo/actions/artifacts/$artifact/zip" > "$tmp" && is_report || return 1
  echo "conformance report: from run $run"
}

from_site() {
  curl -fsSL --retry 3 "$live" -o "$tmp" && is_report || return 1
  echo "conformance report: kept the one on the site"
}

if from_run || from_site; then
  mkdir -p "$site/conformance"
  cp "$tmp" "$site/conformance/index.html"
  chmod 644 "$site/conformance/index.html"
else
  # don't hold up the documentation for it
  echo "::warning::No conformance report found: the site is published without one"
fi
