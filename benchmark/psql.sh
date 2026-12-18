#!/bin/sh
# Open a psql session against the benchmark database.
#
# Connects through `docker exec` to the dedicated benchmark container
# (BENCH_CONTAINER / BENCH_DB / BENCH_DB_USER from config.env), so no host psql
# or connection string is needed. Any arguments are passed to psql:
#
#   benchmark/psql.sh                       # interactive session
#   benchmark/psql.sh -c "SELECT 1"         # run one command
#   benchmark/psql.sh -f some.sql           # run a host file
#   benchmark/psql.sh < some.sql            # run SQL from stdin
#
# The container cannot see host paths, so a -f/--file path is read here and
# streamed into the container's psql as `-f -`. Recognised spellings include
# `-f FILE`, `--file FILE`, `-fFILE`, `--file=FILE`, the unambiguous long
# abbreviation `--fil`, and grouped short options ending in f (`-qAtf FILE`,
# `-qAtfFILE`). Only one host file per call; `-f -` itself is passed through so
# psql reads the caller's stdin. All other arguments are passed through
# unchanged, in order.
#
# Usage: benchmark/psql.sh [psql arguments...]

set -eu

here="$(cd "$(dirname "$0")" && pwd)"
. "$here/config.env"
# Optional personal overrides, kept out of git (copy config.local.env.example).
# BENCH_IGNORE_LOCAL_CONFIG=1 skips them, so benchmark/smoke.sh is not affected
# by a developer's personal sweep.
if [ -f "$here/config.local.env" ] && [ "${BENCH_IGNORE_LOCAL_CONFIG:-0}" != 1 ]; then
    . "$here/config.local.env"
fi

command -v docker >/dev/null 2>&1 || {
    echo "docker is required but was not found on PATH" >&2
    exit 1
}
# The binary existing does not mean the daemon is reachable: without this, an
# unreachable daemon looks like a stopped container.
docker info >/dev/null 2>&1 || {
    echo "the docker daemon is not reachable" >&2
    exit 1
}

# Rewrite a host `-f FILE` into `-f -`, fed from that file below. The arguments
# are rebuilt in place; the loop processes exactly the original count, while the
# rewritten copies are appended.
host_file=""
arg_count=$#
arg_index=0
while [ "$arg_index" -lt "$arg_count" ]; do
    arg="$1"
    shift
    case "$arg" in
        -f|--file|--fil)
            # Look ahead only into the ORIGINAL arguments: rewritten copies are
            # appended to the end, so $# counts those too and would let a copy
            # (for example an earlier -c) be mistaken for this option's file.
            [ "$((arg_index + 1))" -lt "$arg_count" ] || {
                echo "$arg needs a file" >&2
                exit 2
            }
            case "$1" in
                '')
                    echo "$arg needs a file" >&2
                    exit 2
                    ;;
                -)
                    set -- "$@" -f -
                    ;;
                *)
                    [ -z "$host_file" ] || {
                        echo "only one -f/--file host file is supported" >&2
                        exit 2
                    }
                    host_file="$1"
                    set -- "$@" -f -
                    ;;
            esac
            shift
            arg_index=$((arg_index + 2))
            ;;
        --file=*|--fil=*)
            file_arg="${arg#*=}"
            case "$file_arg" in
                '')
                    echo "$arg needs a file" >&2
                    exit 2
                    ;;
                -)
                    set -- "$@" -f -
                    ;;
                *)
                    [ -z "$host_file" ] || {
                        echo "only one -f/--file host file is supported" >&2
                        exit 2
                    }
                    host_file="$file_arg"
                    set -- "$@" -f -
                    ;;
            esac
            arg_index=$((arg_index + 1))
            ;;
        -f-)
            # psql reads stdin itself.
            set -- "$@" -f -
            arg_index=$((arg_index + 1))
            ;;
        -f?*)
            file_arg="${arg#-f}"
            [ -z "$host_file" ] || {
                echo "only one -f/--file host file is supported" >&2
                exit 2
            }
            host_file="$file_arg"
            set -- "$@" -f -
            arg_index=$((arg_index + 1))
            ;;
        -[!-]?*)
            # A grouped short-option cluster such as `-qAtf FILE` or
            # `-qAtfFILE`. Walk the cluster to find whether `f` is an option:
            # an earlier option that takes an argument consumes the remainder,
            # so e.g. `-cSELECT` is not a file option.
            cluster="${arg#-}"
            prefix="-"
            file_arg=""
            found_file=0
            consume_next=0
            while [ -n "$cluster" ]; do
                ch="${cluster%"${cluster#?}"}"
                rest="${cluster#?}"
                case "$ch" in
                    c|d|F|h|L|o|p|P|R|T|U|v)
                        # This option consumes the rest of the cluster (or the
                        # next argument) as its value, so no later character is
                        # an option.
                        cluster=""
                        ;;
                    f)
                        found_file=1
                        if [ -n "$rest" ]; then
                            file_arg="$rest"
                        else
                            consume_next=1
                        fi
                        cluster=""
                        ;;
                    *)
                        prefix="${prefix}${ch}"
                        cluster="$rest"
                        ;;
                esac
            done
            if [ "$found_file" = 1 ]; then
                if [ "$consume_next" = 1 ]; then
                    [ "$((arg_index + 1))" -lt "$arg_count" ] || {
                        echo "$arg needs a file" >&2
                        exit 2
                    }
                    file_arg="$1"
                fi
                case "$file_arg" in
                    '')
                        echo "$arg needs a file" >&2
                        exit 2
                        ;;
                    -)
                        ;;
                    *)
                        [ -z "$host_file" ] || {
                            echo "only one -f/--file host file is supported" >&2
                            exit 2
                        }
                        host_file="$file_arg"
                        ;;
                esac
                [ "$prefix" = "-" ] || set -- "$@" "$prefix"
                set -- "$@" -f -
                if [ "$consume_next" = 1 ]; then
                    shift
                    arg_index=$((arg_index + 2))
                else
                    arg_index=$((arg_index + 1))
                fi
            else
                set -- "$@" "$arg"
                arg_index=$((arg_index + 1))
            fi
            ;;
        *)
            set -- "$@" "$arg"
            arg_index=$((arg_index + 1))
            ;;
    esac
done

# One inspect: it exits non-zero when the container is missing, and prints
# nothing when it is stopped, so the combined check covers both cases without a
# second docker round trip or a gap between the two.
if [ "$(docker inspect -f '{{.State.Running}}' "$BENCH_CONTAINER" 2>/dev/null)" != "true" ]; then
    echo "benchmark container $BENCH_CONTAINER is not running; run benchmark/setup.sh first" >&2
    exit 1
fi

# Allocate a TTY only when both stdin and stdout are terminals. `docker exec -it`
# allocates a PTY for stdout too, so redirecting output would otherwise get CRLF
# line endings and psql's interactive formatting.
if [ -n "$host_file" ]; then
    [ -r "$host_file" ] && [ ! -d "$host_file" ] || {
        echo "no such readable SQL file: $host_file" >&2
        exit 2
    }
    # No TTY: the SQL comes from the file, and psql must not think stdout is a
    # terminal either.
    exec docker exec -i "$BENCH_CONTAINER" psql -U "$BENCH_DB_USER" -d "$BENCH_DB" "$@" \
        < "$host_file"
fi

if [ -t 0 ] && [ -t 1 ]; then
    exec docker exec -it "$BENCH_CONTAINER" psql -U "$BENCH_DB_USER" -d "$BENCH_DB" "$@"
else
    exec docker exec -i "$BENCH_CONTAINER" psql -U "$BENCH_DB_USER" -d "$BENCH_DB" "$@"
fi
