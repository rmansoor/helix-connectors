#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 CrossWalk Data
# SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary
#
# Starts build.yml on a branch after a release (CWBA-1367) and tries up to 3 times, waiting between the tries
# (CWBA-1438). The bot's release commits start no workflow of their own, and one `gh workflow run` got an HTTP 500 from
# GitHub (sqlite/v0.2.0), which left main untested.
#
#   scripts/dispatch-build.sh <branch> <connector-id> <version>
#
# Exits 1 when all tries fail. The tag and the release exist by then, so the job summary ($GITHUB_STEP_SUMMARY) tells the
# operator to dispatch build.yml on the branch by hand. DISPATCH_WAITS ("15 45" by default) is the seconds to wait
# after the first and second try. DISPATCH_CMD (default "gh workflow run build.yml") is for the tests.
set -uo pipefail

branch=${1:?usage: dispatch-build.sh <branch> <connector-id> <version>}
id=${2:?connector id}
version=${3:?version}
read -r -a waits <<< "${DISPATCH_WAITS:-15 45}"
read -r -a cmd <<< "${DISPATCH_CMD:-gh workflow run build.yml}"
tries=$((${#waits[@]} + 1))

for ((n = 1; n <= tries; n++)); do
  if "${cmd[@]}" --ref "$branch"; then
    echo "build.yml started on $branch (try $n of $tries)"
    exit 0
  fi
  if ((n < tries)); then
    echo "::warning::build.yml did not start on $branch (try $n of $tries); trying again in ${waits[n-1]} s"
    sleep "${waits[n-1]}"
  fi
done

echo "::error::build.yml could not be started on $branch after $tries tries. $id $version is tagged and released, but main is untested."
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  {
    echo "### Dispatch build.yml by hand"
    echo
    echo "**$id $version** is released (tag \`$id/v$version\` and the GitHub release exist), but \`build.yml\` could not be"
    echo "started on \`$branch\` after $tries tries, so the release commits are not tested. **Do not re-run this release.**"
    echo "Start the build by hand: Actions, build, Run workflow, branch \`$branch\`, or"
    echo
    echo "    gh workflow run build.yml --ref $branch"
  } >> "$GITHUB_STEP_SUMMARY"
fi
exit 1
