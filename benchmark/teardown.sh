#!/bin/sh
# Remove the benchmark container, its data volume and its network, reclaiming the
# disk space. Results on the host (benchmark/results/) are not touched. Recreate
# the database later with benchmark/setup.sh.
#
# Usage: benchmark/teardown.sh

set -eu

here="$(cd "$(dirname "$0")" && pwd)"
. "$here/config.env"
# Optional personal overrides, kept out of git (copy config.local.env.example).
# BENCH_IGNORE_LOCAL_CONFIG=1 skips them, so benchmark/smoke.sh is not affected
# by a developer's personal sweep.
if [ -f "$here/config.local.env" ] && [ "${BENCH_IGNORE_LOCAL_CONFIG:-0}" != 1 ]; then
    . "$here/config.local.env"
fi

usage() {
    echo "usage: $0" >&2
}

for arg in "$@"; do
    case "$arg" in
        -h|--help) usage; exit 0 ;;
        *)
            echo "unknown argument: $arg" >&2
            usage
            exit 2
            ;;
    esac
done

# Only ever remove resources in the benchmark namespace; the shared guard keeps
# setup.sh and teardown.sh in lockstep and uses ${VAR:-} so set -u does not abort
# with a cryptic "unbound variable" before it can explain the problem.
bench_validate_resource_names || exit 1

command -v docker >/dev/null 2>&1 || {
    echo "docker is required but was not found on PATH" >&2
    exit 1
}
# The binary existing does not mean the daemon is reachable: without this, every
# removal fails silently and the script still claims success.
docker info >/dev/null 2>&1 || {
    echo "the docker daemon is not reachable" >&2
    exit 1
}

status=0

# Remove directly rather than inspect-then-remove: a concurrent teardown or
# setup --refresh can remove the resource between the two calls. Only Docker's
# "no such"/"not found" diagnostic means the resource was already absent; any
# other failure (daemon unreachable, volume in use, permission denied) keeps
# status non-zero and reports the underlying message.
remove_resource() {
    _rr_kind="$1"
    _rr_name="$2"
    shift 2
    if _rr_error="$(docker "$@" 2>&1)"; then
        echo "removed $_rr_kind $_rr_name" >&2
    else
        _rr_lower="$(printf '%s' "$_rr_error" | tr 'A-Z' 'a-z')"
        case "$_rr_lower" in
            *"no such"*|*"not found"*)
                echo "$_rr_kind $_rr_name was not present" >&2
                ;;
            *)
                echo "failed to remove $_rr_kind $_rr_name: $_rr_error" >&2
                status=1
                ;;
        esac
        unset _rr_lower
    fi
    unset _rr_kind _rr_name _rr_error
}

remove_resource container "$BENCH_CONTAINER" rm -f "$BENCH_CONTAINER"
remove_resource volume "$BENCH_VOLUME" volume rm "$BENCH_VOLUME"
remove_resource network "$BENCH_NETWORK" network rm "$BENCH_NETWORK"

exit "$status"
