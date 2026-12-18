#!/usr/bin/env bash
# Shell tests for the Maven retry entry points, using a stubbed ./mvnw.
#
# Each case builds a throwaway repository tree containing the two entry points,
# the shared harness and a stub ./mvnw that logs its arguments and plays back
# one status/output pair per attempt. No Maven, Docker or network access.
#
# Run: bash .github/scripts/maven-retry-test.sh
set -euo pipefail

# The entry points validate settings.xml's credentials before invoking Maven.
export GITHUB_ACTOR=test-actor
export GITHUB_TOKEN=test-token

here="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

failures=0
checks=0
out=""
status=0

fail() {
    failures=$((failures + 1))
    printf 'FAIL: %s\n' "$*" >&2
}

pass() {
    checks=$((checks + 1))
}

# assert_status EXPECTED MESSAGE
assert_status() {
    if [ "$status" -eq "$1" ]; then
        pass
    else
        fail "$2 (expected exit $1, got $status)"
        printf '%s\n' "$out" | sed 's/^/    | /' >&2
    fi
}

# assert_contains TEXT MESSAGE
assert_contains() {
    if grep -Fq -- "$1" <<<"$out"; then
        pass
    else
        fail "$2 (output does not contain '$1')"
        printf '%s\n' "$out" | sed 's/^/    | /' >&2
    fi
}

# assert_not_contains TEXT MESSAGE
assert_not_contains() {
    if grep -Fq -- "$1" <<<"$out"; then
        fail "$2 (output contains '$1')"
        printf '%s\n' "$out" | sed 's/^/    | /' >&2
    else
        pass
    fi
}

# assert_calls REPO EXPECTED MESSAGE
assert_calls() {
    local count
    count="$(cat "$1/state/count" 2>/dev/null || echo 0)"
    if [ "$count" -eq "$2" ]; then
        pass
    else
        fail "$3 (expected $2 Maven call(s), got $count)"
    fi
}

# assert_argv REPO ATTEMPT MESSAGE -- EXPECTED_LINE...
# The stub logs PWD= then one ARG= line per argument, in order.
assert_argv() {
    local repo="${1:-}" attempt="${2:-}" message="${3:-assert_argv}"
    if [ "$#" -lt 4 ] || [ "${4:-}" != "--" ]; then
        fail "$message (assert_argv requires REPO ATTEMPT MESSAGE -- EXPECTED_LINE...)"
        return
    fi
    shift 4
    local file="$repo/state/call-$attempt.argv"
    local expected actual diff
    expected="$(mktemp "$work/expected.argv.XXXXXX")"
    actual="$(mktemp "$work/actual.argv.XXXXXX")"
    diff="$(mktemp "$work/argv.diff.XXXXXX")"
    printf '%s\n' "$@" > "$expected"
    if [ -f "$file" ]; then
        cat "$file" > "$actual"
    else
        : > "$actual"
    fi
    if diff -u "$expected" "$actual" > "$diff"; then
        pass
    else
        fail "$message (argv differs)"
        sed 's/^/    | /' "$diff" >&2
    fi
    rm -f -- "$expected" "$actual" "$diff"
}

# make_repo NAME -> prints the new repository root
make_repo() {
    local dir="$work/$1"
    mkdir -p "$dir/.github/scripts" "$dir/state"
    cp "$here/maven-retry-lib.sh" "$here/maven-verify-retry.sh" \
        "$here/maven-release-retry.sh" "$here/settings.xml" "$dir/.github/scripts/"
    cat > "$dir/mvnw" <<'STUB'
#!/usr/bin/env bash
# Stub ./mvnw: log the call, replay this attempt's output and exit its status.
set -u
state="$STUB_STATE"
n=$(( $(cat "$state/count" 2>/dev/null || echo 0) + 1 ))
printf '%s\n' "$n" > "$state/count"
{
    printf 'PWD=%s\n' "$PWD"
    for arg in "$@"; do
        printf 'ARG=%s\n' "$arg"
    done
} > "$state/call-$n.argv"
if [ -f "$state/attempt-$n.output" ]; then
    cat "$state/attempt-$n.output"
fi
status=0
if [ -f "$state/attempt-$n.status" ]; then
    status="$(cat "$state/attempt-$n.status")"
fi
exit "$status"
STUB
    chmod +x "$dir/mvnw"
    printf '%s\n' "$dir"
}

# run_in CWD REPO SCRIPT [ARGS...] -> sets out and status
run_in() {
    local cwd="$1"
    shift
    local dir="$1" script="$2"
    shift 2
    out=""
    status=0
    out="$(cd "$cwd" && STUB_STATE="$dir/state" "$dir/.github/scripts/$script" "$@" 2>&1)" || status=$?
}

# run REPO SCRIPT [ARGS...] -> sets out and status
run() {
    local dir="$1" script="$2"
    shift 2
    run_in "$PWD" "$dir" "$script" "$@"
}

# attempt_status REPO ATTEMPT STATUS
attempt_status() {
    printf '%s\n' "$3" > "$1/state/attempt-$2.status"
}

# attempt_output REPO ATTEMPT TEXT
attempt_output() {
    printf '%s\n' "$3" > "$1/state/attempt-$2.output"
}

fatal_line='FATAL:  the database system is starting up'

# 1. A successful build runs once and exits 0.
dir="$(make_repo success)"
run "$dir" maven-verify-retry.sh
assert_status 0 "verify: success exits 0"
assert_calls "$dir" 1 "verify: success runs Maven once"
assert_not_contains "Transient" "verify: success does not print the retry notice"
assert_argv "$dir" 1 "verify: success forwards the goals" -- \
    "PWD=$dir" \
    "ARG=--batch-mode" \
    "ARG=-s" \
    "ARG=$dir/.github/scripts/settings.xml" \
    "ARG=clean" \
    "ARG=verify"

# 1b. A successful attempt that happens to print the transient marker is not
# retried: the marker only matters after a failure.
dir="$(make_repo success-with-marker)"
attempt_status "$dir" 1 0
attempt_output "$dir" 1 "$fatal_line"
run "$dir" maven-verify-retry.sh
assert_status 0 "verify: success with a marker exits 0"
assert_calls "$dir" 1 "verify: success with a marker is not retried"
assert_not_contains "Transient" "verify: success with a marker does not print the retry notice"

# 2. A non-transient failure is reported once with Maven's own status.
dir="$(make_repo failure)"
attempt_status "$dir" 1 7
attempt_output "$dir" 1 "BUILD FAILURE"
run "$dir" maven-verify-retry.sh
assert_status 7 "verify: non-transient failure propagates the status"
assert_calls "$dir" 1 "verify: non-transient failure is not retried"
assert_not_contains "Transient" "verify: non-transient failure does not print the retry notice"

# 3. The startup race retries once and succeeds.
dir="$(make_repo transient)"
attempt_status "$dir" 1 1
attempt_output "$dir" 1 "$fatal_line"
attempt_status "$dir" 2 0
run "$dir" maven-verify-retry.sh
assert_status 0 "verify: transient then success exits 0"
assert_calls "$dir" 2 "verify: transient then success retries exactly once"
assert_contains "Transient PostgreSQL container startup race; retrying the build once." \
    "verify: transient then success prints the retry notice"

# 4. Two transient failures report the second attempt's status.
dir="$(make_repo transient-twice)"
attempt_status "$dir" 1 1
attempt_output "$dir" 1 "$fatal_line"
attempt_status "$dir" 2 3
attempt_output "$dir" 2 "$fatal_line"
run "$dir" maven-verify-retry.sh
assert_status 3 "verify: transient twice propagates the second status"
assert_calls "$dir" 2 "verify: transient twice retries only once"

# 5. The port-wait timeout is the other accepted transient marker.
dir="$(make_repo port-wait)"
attempt_status "$dir" 1 1
attempt_output "$dir" 1 "Timed out waiting for container port to open"
attempt_status "$dir" 2 0
run "$dir" maven-verify-retry.sh
assert_status 0 "verify: port-wait timeout then success exits 0"
assert_calls "$dir" 2 "verify: port-wait timeout is retried"

# 6. Arguments are forwarded verbatim, including values with spaces.
dir="$(make_repo arguments)"
run "$dir" maven-verify-retry.sh "-Dmessage=a b" "-Dempty="
assert_status 0 "verify: arguments exit 0"
assert_argv "$dir" 1 "verify: arguments with spaces stay one argument" -- \
    "PWD=$dir" \
    "ARG=--batch-mode" \
    "ARG=-s" \
    "ARG=$dir/.github/scripts/settings.xml" \
    "ARG=clean" \
    "ARG=verify" \
    "ARG=-Dmessage=a b" \
    "ARG=-Dempty="

# 7. The entry point works from another directory and builds the repository.
# The repository and the caller's directory have distinct names: reusing one name
# would land the caller inside the repo and make the PWD assertion trivial.
dir="$(make_repo elsewhere-repo)"
mkdir -p "$work/elsewhere"
run_in "$work/elsewhere" "$dir" maven-verify-retry.sh
assert_status 0 "verify: runs from another directory"
assert_argv "$dir" 1 "verify: runs from another directory builds the repo root" -- \
    "PWD=$dir" \
    "ARG=--batch-mode" \
    "ARG=-s" \
    "ARG=$dir/.github/scripts/settings.xml" \
    "ARG=clean" \
    "ARG=verify"

# 7b. A failing harness report_failure hook must not replace Maven's status:
# the entry points run with errexit, so the harness has to swallow the hook's
# failure. The synthetic script exercises the harness's hook handling directly.
dir="$(make_repo hook-failure)"
attempt_status "$dir" 1 7
attempt_output "$dir" 1 "BUILD FAILURE"
cat > "$dir/.github/scripts/hook-failure.sh" <<'EOS'
#!/usr/bin/env bash
set -euo pipefail
. "$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)/maven-retry-lib.sh"
run_build() { "$repo_root/mvnw" --batch-mode clean verify "$@"; }
report_failure() { echo "diagnostics failed" >&2; return 9; }
maven_retry_run build "$@"
EOS
chmod +x "$dir/.github/scripts/hook-failure.sh"
run "$dir" hook-failure.sh
assert_status 7 "harness: a failing report_failure hook keeps Maven's status"
assert_calls "$dir" 1 "harness: a failing hook does not retry"
assert_contains "diagnostics failed" "harness: the failing hook's diagnostics are printed"

# 8. The release entry point deploys at the end of the reactor.
dir="$(make_repo release-goals)"
run "$dir" maven-release-retry.sh
assert_status 0 "release: success exits 0"
assert_argv "$dir" 1 "release: deploys with deployAtEnd" -- \
    "PWD=$dir" \
    "ARG=--batch-mode" \
    "ARG=-s" \
    "ARG=$dir/.github/scripts/settings.xml" \
    "ARG=clean" \
    "ARG=deploy" \
    "ARG=-DdeployAtEnd=true"

# 8b. Workflow-provided arguments are forwarded verbatim after the goals.
dir="$(make_repo release-args)"
run "$dir" maven-release-retry.sh "-Drevision=1.2.3" "-Dpostgres.image=dml-utils-postgres:17-alpine"
assert_status 0 "release: extra arguments exit 0"
assert_argv "$dir" 1 "release: extra arguments are forwarded verbatim" -- \
    "PWD=$dir" \
    "ARG=--batch-mode" \
    "ARG=-s" \
    "ARG=$dir/.github/scripts/settings.xml" \
    "ARG=clean" \
    "ARG=deploy" \
    "ARG=-DdeployAtEnd=true" \
    "ARG=-Drevision=1.2.3" \
    "ARG=-Dpostgres.image=dml-utils-postgres:17-alpine"

# 9. A 409 on the final failure explains the immutable package version.
dir="$(make_repo release-409)"
attempt_status "$dir" 1 5
attempt_output "$dir" 1 "HTTP Status: 409"
run "$dir" maven-release-retry.sh
assert_status 5 "release: 409 propagates the status"
assert_calls "$dir" 1 "release: 409 is not a transient failure"
assert_contains "A package version already exists" "release: 409 explains the immutable version"
assert_contains "Delete the partial version or release a new version." \
    "release: 409 suggests the fix"

# 9b. An ordinary release failure must not print the 409 diagnostic.
dir="$(make_repo release-plain-failure)"
attempt_status "$dir" 1 7
attempt_output "$dir" 1 "BUILD FAILURE"
run "$dir" maven-release-retry.sh
assert_status 7 "release: plain failure propagates the status"
assert_calls "$dir" 1 "release: plain failure is not retried"
assert_not_contains "A package version already exists" \
    "release: plain failure does not print the 409 diagnostic"

# 9c. A release that fails transiently twice reports the second attempt's status.
dir="$(make_repo release-transient-twice)"
attempt_status "$dir" 1 1
attempt_output "$dir" 1 "$fatal_line"
attempt_status "$dir" 2 3
attempt_output "$dir" 2 "$fatal_line"
run "$dir" maven-release-retry.sh
assert_status 3 "release: transient twice propagates the second status"
assert_calls "$dir" 2 "release: transient twice retries only once"

# 10. The release retry notice names the release.
dir="$(make_repo release-transient)"
attempt_status "$dir" 1 1
attempt_output "$dir" 1 "$fatal_line"
attempt_status "$dir" 2 0
run "$dir" maven-release-retry.sh
assert_status 0 "release: transient then success exits 0"
assert_calls "$dir" 2 "release: transient then success retries once"
assert_contains "retrying the release once." "release: retry notice names the release"

# 11. A 409 after a transient retry still reports the package-version diagnostic.
dir="$(make_repo release-transient-409)"
attempt_status "$dir" 1 1
attempt_output "$dir" 1 "$fatal_line"
attempt_status "$dir" 2 5
attempt_output "$dir" 2 "HTTP Status: 409"
run "$dir" maven-release-retry.sh
assert_status 5 "release: transient then 409 propagates the final status"
assert_calls "$dir" 2 "release: transient then 409 retries once"
assert_contains "A package version already exists" "release: transient then 409 still explains 409"

# 12. Missing settings.xml credentials fail fast before Maven is invoked.
dir="$(make_repo missing-token)"
GITHUB_TOKEN= run "$dir" maven-verify-retry.sh
assert_status 1 "verify: missing GITHUB_TOKEN fails fast"
assert_calls "$dir" 0 "verify: missing GITHUB_TOKEN does not run Maven"
assert_contains "GITHUB_TOKEN" "verify: missing GITHUB_TOKEN names the variable"

dir="$(make_repo missing-actor)"
GITHUB_ACTOR= run "$dir" maven-release-retry.sh
assert_status 1 "release: missing GITHUB_ACTOR fails fast"
assert_calls "$dir" 0 "release: missing GITHUB_ACTOR does not run Maven"
assert_contains "GITHUB_ACTOR" "release: missing GITHUB_ACTOR names the variable"

# 13. Failure to create the attempt log fails fast.
dir="$(make_repo no-temp-log)"
TMPDIR="$work/does-not-exist" run "$dir" maven-verify-retry.sh
assert_status 1 "harness: mktemp failure fails fast"
assert_calls "$dir" 0 "harness: mktemp failure does not run Maven"
assert_contains "cannot create the Maven attempt log" "harness: mktemp failure explains the cause"

# 14. A missing LABEL argument is rejected with an actionable message.
dir="$(make_repo missing-label)"
cat > "$dir/.github/scripts/missing-label.sh" <<'EOS'
#!/usr/bin/env bash
set -euo pipefail
. "$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)/maven-retry-lib.sh"
run_build() { :; }
maven_retry_run
EOS
chmod +x "$dir/.github/scripts/missing-label.sh"
run "$dir" missing-label.sh
assert_status 1 "harness: missing LABEL argument fails fast"
assert_contains "LABEL argument is required" "harness: missing LABEL argument explains the cause"

# 15. A previously installed EXIT trap still runs after the harness cleanup.
dir="$(make_repo exit-trap)"
cat > "$dir/.github/scripts/exit-trap.sh" <<'EOS'
#!/usr/bin/env bash
set -euo pipefail
trap 'printf "entry point EXIT trap ran\n"' EXIT
. "$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)/maven-retry-lib.sh"
run_build() { "$repo_root/mvnw" --batch-mode clean verify "$@"; }
maven_retry_run build "$@"
EOS
chmod +x "$dir/.github/scripts/exit-trap.sh"
run "$dir" exit-trap.sh
assert_status 0 "harness: a prior EXIT trap keeps the run successful"
assert_calls "$dir" 1 "harness: a prior EXIT trap still runs Maven once"
assert_contains "entry point EXIT trap ran" "harness: a prior EXIT trap is chained"

# 16. Maven resolver's own 409 wording triggers the release diagnostic too.
dir="$(make_repo release-resolver-409)"
attempt_status "$dir" 1 6
attempt_output "$dir" 1 "Failed to deploy artifacts: status code: 409, reason phrase: Conflict (409)"
run "$dir" maven-release-retry.sh
assert_status 6 "release: resolver 409 propagates the status"
assert_contains "A package version already exists" "release: resolver 409 explains the immutable version"

if [ "$failures" -ne 0 ]; then
    printf '\n%d check(s) failed, %d passed\n' "$failures" "$checks" >&2
    exit 1
fi
printf '%d checks passed\n' "$checks"
