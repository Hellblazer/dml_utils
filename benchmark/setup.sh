#!/bin/sh
# Create (or refresh) the dedicated benchmark database.
#
# Starts a PostgreSQL container from the custom image with max_worker_processes
# raised enough for the thread sweep, applies the dml_utils changelog to it, then
# creates the deterministic synthetic source table and the throwaway target
# table. The bigint-keyed source is a plain heap, so it supports both the
# primary_key and blocks chunking strategies; a second UUIDv4-keyed source with a
# (created_at, id) unique index supports ordered_key. A range-partitioned copy of
# the bigint-keyed source supports partition-wise primary_key/blocks, and a
# hash-partitioned copy of the UUIDv4 source supports partition-wise ordered_key.
# The default workload (an INSERT into the target) leaves the source read-only,
# which blocks requires. The benchmark server also preloads pg_stat_statements
# with planning tracked, and creates the extension in the benchmark database, so
# run.sh can optionally collect planning/WAL/horizon statistics.
# Safe to re-run; pass --refresh to drop the container and its data volume first
# (required after changing the server settings or the image).
#
# Usage: benchmark/setup.sh [--refresh]

set -eu

here="$(cd "$(dirname "$0")" && pwd)"
repo_root="$(cd "$here/.." && pwd)"
. "$here/config.env"
# Optional personal overrides, kept out of git (copy config.local.env.example).
# BENCH_IGNORE_LOCAL_CONFIG=1 skips them, so benchmark/smoke.sh is not affected
# by a developer's personal sweep.
if [ -f "$here/config.local.env" ] && [ "${BENCH_IGNORE_LOCAL_CONFIG:-0}" != 1 ]; then
    . "$here/config.local.env"
fi

# Derive and validate the effective configuration only now: doing it in config.env
# would ignore a config.local.env override (for example BENCH_PK_COLUMNS=4).
bench_derive
bench_validate || exit 2

usage() {
    echo "usage: $0 [--refresh]" >&2
}

refresh=0
for arg in "$@"; do
    case "$arg" in
        --refresh) refresh=1 ;;
        -h|--help) usage; exit 0 ;;
        *) echo "unknown argument: $arg" >&2; usage; exit 2 ;;
    esac
done

# Only ever remove resources in the benchmark namespace: the names come from
# config.env/config.local.env, and a typo must not destroy an unrelated volume.
for _name in "$BENCH_CONTAINER" "$BENCH_VOLUME" "$BENCH_NETWORK"; do
    case "$_name" in
        dml_utils_benchmark*) ;;
        *)
            echo "refusing to manage '$_name': not a benchmark resource" >&2
            exit 1
            ;;
    esac
done

command -v docker >/dev/null 2>&1 || {
    echo "docker is required but was not found on PATH" >&2
    exit 1
}

# The custom image carries the roles, plpgsql_check and pg_background; build it
# if it is missing.
if ! docker image inspect "$BENCH_IMAGE" >/dev/null 2>&1; then
    echo "image $BENCH_IMAGE not found; building it ..." >&2
    "$repo_root/scripts/build-postgres-image.sh" "postgres:${BENCH_IMAGE##*:}"
fi

docker network inspect "$BENCH_NETWORK" >/dev/null 2>&1 \
    || docker network create "$BENCH_NETWORK" >/dev/null

if [ "$refresh" = 1 ]; then
    echo "removing container $BENCH_CONTAINER and volume $BENCH_VOLUME" >&2
    # Only "not present" is acceptable here: a volume still in use by another
    # container would otherwise be kept silently and the "refreshed" database
    # would mount the old data.
    if docker container inspect "$BENCH_CONTAINER" >/dev/null 2>&1; then
        docker rm -f "$BENCH_CONTAINER" >/dev/null
    fi
    if docker volume inspect "$BENCH_VOLUME" >/dev/null 2>&1; then
        docker volume rm "$BENCH_VOLUME" >/dev/null
    fi
fi

if ! docker inspect "$BENCH_CONTAINER" >/dev/null 2>&1; then
    echo "starting $BENCH_CONTAINER ($BENCH_IMAGE) ..." >&2
    # The trailing `postgres -c ...` overrides the image CMD, so the server runs
    # with the settings a reproducible sweep needs.
    # Publish a host port only when one was configured for inspection. The
    # scripts talk through docker exec, and a published port makes concurrent
    # benchmark/smoke stacks collide on the fixed port.
    port_arg=""
    if [ -n "${BENCH_HOST_PORT:-}" ]; then
        port_arg="-p 127.0.0.1:${BENCH_HOST_PORT}:5432"
    fi
    docker run -d --name "$BENCH_CONTAINER" --network "$BENCH_NETWORK" \
        -e POSTGRES_DB="$BENCH_DB" \
        -e POSTGRES_USER="$BENCH_DB_USER" \
        -e POSTGRES_PASSWORD="$BENCH_DB_USER" \
        $port_arg \
        -v "${BENCH_VOLUME}:/var/lib/postgresql/data" \
        "$BENCH_IMAGE" \
        postgres -c max_worker_processes="$BENCH_MAX_WORKER_PROCESSES" \
        -c shared_buffers="$BENCH_SHARED_BUFFERS" \
        -c max_connections="$BENCH_MAX_CONNECTIONS" \
        -c shared_preload_libraries=pg_stat_statements \
        -c pg_stat_statements.track=all \
        -c pg_stat_statements.track_planning=on >/dev/null
else
    # The container is reused only when it matches the effective config. Image,
    # server settings, volume, network and published port are applied only in the
    # docker run branch; comparing them here stops a changed config from
    # benchmarking the old server (and silently attributing results to it).
    config_mismatch=""
    actual_image="$(docker inspect -f '{{.Config.Image}}' "$BENCH_CONTAINER" 2>/dev/null || true)"
    [ "$actual_image" = "$BENCH_IMAGE" ] || config_mismatch="image"
    # The tag can be reused by a rebuild: the running container keeps the old
    # image id, so comparing the tag alone would silently benchmark stale code.
    image_id="$(docker image inspect -f '{{.Id}}' "$BENCH_IMAGE" 2>/dev/null || true)"
    container_image_id="$(docker inspect -f '{{.Image}}' "$BENCH_CONTAINER" 2>/dev/null || true)"
    [ "$container_image_id" = "$image_id" ] \
        || config_mismatch="${config_mismatch:+$config_mismatch, }image was rebuilt"
    expected_cmd="postgres -c max_worker_processes=$BENCH_MAX_WORKER_PROCESSES -c shared_buffers=$BENCH_SHARED_BUFFERS -c max_connections=$BENCH_MAX_CONNECTIONS -c shared_preload_libraries=pg_stat_statements -c pg_stat_statements.track=all -c pg_stat_statements.track_planning=on"
    actual_cmd="$(docker inspect -f '{{join .Config.Cmd " "}}' "$BENCH_CONTAINER" 2>/dev/null || true)"
    [ "$actual_cmd" = "$expected_cmd" ] \
        || config_mismatch="${config_mismatch:+$config_mismatch, }server settings"
    actual_mounts="$(docker inspect -f '{{range .Mounts}}{{.Name}}:{{.Destination}} {{end}}' "$BENCH_CONTAINER" 2>/dev/null || true)"
    case "$actual_mounts" in
        *"$BENCH_VOLUME:/var/lib/postgresql/data "*) ;;
        *) config_mismatch="${config_mismatch:+$config_mismatch, }volume" ;;
    esac
    actual_network="$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$BENCH_CONTAINER" 2>/dev/null || true)"
    [ "$actual_network" = "$BENCH_NETWORK" ] \
        || config_mismatch="${config_mismatch:+$config_mismatch, }network"
    actual_port="$(docker port "$BENCH_CONTAINER" 5432 2>/dev/null || true)"
    if [ -n "$BENCH_HOST_PORT" ]; then
        [ "$actual_port" = "127.0.0.1:$BENCH_HOST_PORT" ] \
            || config_mismatch="${config_mismatch:+$config_mismatch, }published port"
    else
        [ -z "$actual_port" ] \
            || config_mismatch="${config_mismatch:+$config_mismatch, }published port"
    fi
    if [ -n "$config_mismatch" ]; then
        echo "container $BENCH_CONTAINER does not match the current config ($config_mismatch); run setup.sh --refresh" >&2
        exit 2
    fi
    if ! docker start "$BENCH_CONTAINER" >/dev/null 2>&1 \
        || [ "$(docker inspect -f '{{.State.Running}}' "$BENCH_CONTAINER" 2>/dev/null)" != "true" ]; then
        echo "could not start the existing container $BENCH_CONTAINER" >&2
        docker logs "$BENCH_CONTAINER" >&2 || true
        exit 1
    fi
fi

# Talk to the container through docker exec, so no host client is needed.
psql_run() {
    docker exec "$BENCH_CONTAINER" psql -U "$BENCH_DB_USER" -d "$BENCH_DB" "$@"
}
psql_stdin() {
    docker exec -i "$BENCH_CONTAINER" psql -U "$BENCH_DB_USER" -d "$BENCH_DB" "$@"
}

# The image's entrypoint starts a temporary server for its init scripts, stops
# it, then starts the real server. A psql check can succeed against the
# temporary server and then hit "the database system is shutting down" (seen on
# CI), so wait for the entrypoint to report that init is complete before polling
# psql. A reused container has that line in its logs already, so the wait passes
# immediately.
echo "waiting for postgres ..." >&2
init_deadline=$(( $(date +%s) + 120 ))
while ! docker logs "$BENCH_CONTAINER" 2>&1 | grep -q "PostgreSQL init process complete"; do
    if [ "$(docker inspect -f '{{.State.Running}}' "$BENCH_CONTAINER" 2>/dev/null)" != "true" ]; then
        echo "postgres container exited during init" >&2
        docker logs "$BENCH_CONTAINER" >&2 || true
        exit 1
    fi
    if [ "$(date +%s)" -ge "$init_deadline" ]; then
        echo "postgres did not finish its init scripts" >&2
        docker logs "$BENCH_CONTAINER" >&2 || true
        exit 1
    fi
    sleep 1
done
ready=0
for _ in $(seq 1 90); do
    if psql_run -At -c 'SELECT 1' >/dev/null 2>&1; then
        ready=1
        break
    fi
    sleep 1
done
[ "$ready" = 1 ] || { echo "postgres did not become ready" >&2; exit 1; }

# The benchmark container preloads pg_stat_statements; create the extension so
# run.sh can collect planning/call statistics when BENCH_COLLECT_STATS=1. It is
# idempotent, so re-running setup.sh refreshes the extension as well.
psql_run -q -v ON_ERROR_STOP=1 -c "CREATE EXTENSION IF NOT EXISTS pg_stat_statements"

# Install ddl_utils first: dml_utils assumes it is present in the same database,
# and dml_utils_data migrations call its DDL helpers. The versioned ddl_utils
# Maven artifact is unpacked into the build output at initialize.
module_dir="$repo_root/dml_utils"
ddl_utils_changelog_dir="$module_dir/target/classes/db/changelog-install/ddl-utils/db/changelog"
if [ ! -f "$ddl_utils_changelog_dir/db.changelog-master.xml" ]; then
    echo "unpacking the ddl_utils changelog ..." >&2
    (cd "$repo_root" && ./mvnw -q -pl dml_utils -am initialize)
fi
[ -f "$ddl_utils_changelog_dir/db.changelog-master.xml" ] || {
    echo "ddl_utils changelog is missing; run ./mvnw -pl dml_utils -am initialize" >&2
    exit 1
}
# The caller role and its membership are prerequisites for every ddl_utils
# helper, and both statements are idempotent, so run them on every invocation. A
# marker check used to skip them, which silently accepted a database whose
# membership had been lost (for example after BENCH_OWNER_USER changed).
psql_run -q -v ON_ERROR_STOP=1 -c \
    "DO \$\$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'ddl_utils_caller') THEN CREATE ROLE ddl_utils_caller; END IF; END \$\$;"
psql_run -q -v ON_ERROR_STOP=1 -c "GRANT ddl_utils_caller TO $BENCH_OWNER_USER"

# Run a Liquibase container command with bounded retries. The image downloads
# the PostgreSQL JDBC driver via `lpm add postgresql --global` on every
# invocation, and a transient download/checksum failure would otherwise abort
# setup. Each attempt uses a fresh --rm container and the changelog update is
# idempotent, so a retry is safe; real changelog errors still fail after the
# bounded attempts with their diagnostics.
run_liquibase_with_retry() {
    _liquibase_attempt=1
    while :; do
        if docker run --rm "$@"; then
            unset _liquibase_attempt
            return 0
        fi
        if [ "$_liquibase_attempt" -ge 3 ]; then
            echo "liquibase failed after $_liquibase_attempt attempts" >&2
            unset _liquibase_attempt
            return 1
        fi
        echo "liquibase attempt $_liquibase_attempt/3 failed (the JDBC driver download can fail transiently); retrying in 2 seconds ..." >&2
        sleep 2
        _liquibase_attempt=$((_liquibase_attempt + 1))
    done
}

# Install ddl_utils first: dml_utils assumes it is present in the same database,
# and dml_utils_data migrations call its DDL helpers. Liquibase skips changesets
# it has already applied, so run update unconditionally: a single routine's
# presence does not prove the changelog finished, and a stale schema would
# otherwise be benchmarked silently.
echo "installing ddl_utils ..." >&2
run_liquibase_with_retry --network "$BENCH_NETWORK" \
    -e LIQUIBASE_COMMAND_PASSWORD="$BENCH_OWNER_PASSWORD" \
    -v "$ddl_utils_changelog_dir:/liquibase/ddl-utils-changelog" \
    "$BENCH_LIQUIBASE_IMAGE" sh -c \
    "lpm add postgresql --global && liquibase \
        --url=jdbc:postgresql://${BENCH_CONTAINER}:5432/${BENCH_DB} \
        --username=${BENCH_OWNER_USER} \
        --changelog-file=ddl-utils-changelog/db.changelog-master.xml \
        --liquibase-schema-name=liquibase \
        --database-changelog-table-name=ddl_utils_databasechangelog \
        --database-changelog-lock-table-name=ddl_utils_databasechangeloglock \
        update"

# Apply the dml_utils changelog (the routines are what we benchmark), also
# unconditionally: Liquibase skips applied changesets and picks up new ones.
echo "applying the changelog ..." >&2
changelog_dir="$repo_root/dml_utils/src/main/resources/db/changelog"
run_liquibase_with_retry --network "$BENCH_NETWORK" \
    -e LIQUIBASE_COMMAND_PASSWORD="$BENCH_OWNER_PASSWORD" \
    -v "$changelog_dir:/liquibase/changelog" \
    "$BENCH_LIQUIBASE_IMAGE" sh -c \
    "lpm add postgresql --global && liquibase \
        --url=jdbc:postgresql://${BENCH_CONTAINER}:5432/${BENCH_DB} \
        --username=${BENCH_OWNER_USER} \
        --changelog-file=changelog/db.changelog-master.xml \
        --liquibase-schema-name=liquibase \
        --database-changelog-table-name=${BENCH_DB}_databasechangelog \
        --database-changelog-lock-table-name=${BENCH_DB}_databasechangeloglock \
        update"

# Build the primary-key SQL fragments from BENCH_PK_COLUMNS, the number of key
# columns (1 to 4; all bigint, named k1..kN). The row number g maps to a unique
# key tuple by base-mod digits: with p columns and modulus m = ceil(rows^(1/p)),
# the i-th column is ((g - 1) / m^(p-i)) % m + 1, so m^p >= rows makes the tuples
# unique.
case "$BENCH_PK_COLUMNS" in
    1|2|3|4) ;;
    *)
        echo "BENCH_PK_COLUMNS must be 1, 2, 3 or 4: $BENCH_PK_COLUMNS" >&2
        exit 2
        ;;
esac
case "$BENCH_ROWS" in
    ''|*[!0-9]*)
        echo "BENCH_ROWS must be a positive integer: $BENCH_ROWS" >&2
        exit 2
        ;;
esac
[ "$BENCH_ROWS" -gt 0 ] || {
    echo "BENCH_ROWS must be positive: $BENCH_ROWS" >&2
    exit 2
}
case "$BENCH_PARTITIONED_LEAVES" in
    ''|*[!0-9]*)
        echo "BENCH_PARTITIONED_LEAVES must be a positive integer: $BENCH_PARTITIONED_LEAVES" >&2
        exit 2
        ;;
esac
[ "$BENCH_PARTITIONED_LEAVES" -gt 0 ] || {
    echo "BENCH_PARTITIONED_LEAVES must be positive: $BENCH_PARTITIONED_LEAVES" >&2
    exit 2
}
case "$BENCH_THREADS_TO" in
    ''|*[!0-9]*)
        echo "BENCH_THREADS_TO must be a non-negative integer: $BENCH_THREADS_TO" >&2
        exit 2
        ;;
esac
case "$BENCH_MAX_WORKER_PROCESSES" in
    ''|*[!0-9]*)
        echo "BENCH_MAX_WORKER_PROCESSES must be a non-negative integer: $BENCH_MAX_WORKER_PROCESSES" >&2
        exit 2
        ;;
esac
[ "$BENCH_MAX_WORKER_PROCESSES" -ge "$BENCH_THREADS_TO" ] || {
    echo "BENCH_MAX_WORKER_PROCESSES ($BENCH_MAX_WORKER_PROCESSES) must be at least BENCH_THREADS_TO ($BENCH_THREADS_TO)" >&2
    exit 2
}
# PostgreSQL folds an unquoted schema name to lower case; the SQL below quotes
# the exact configured name, so compare the folded value.
_bench_schema_lower="$(printf '%s' "$BENCH_SCHEMA" | tr 'A-Z' 'a-z')"
case "$_bench_schema_lower" in
    ''|public|pg_catalog|information_schema)
        echo "refusing to create benchmark fixtures in schema '$BENCH_SCHEMA'" >&2
        exit 2
        ;;
esac
unset _bench_schema_lower
# Every fixture name must be distinct: a target that collides with a source
# would make create-target.sql drop the freshly populated source and turn the
# benchmark into a self-insert, and two sources or two targets with one name
# would silently replace each other as the scripts run.
_fixture_names="$BENCH_SOURCE_TABLE $BENCH_ORDERED_SOURCE_TABLE $BENCH_PARTITIONED_SOURCE_TABLE $BENCH_PARTITIONED_ORDERED_SOURCE_TABLE $BENCH_TARGET_TABLE $BENCH_ORDERED_TARGET_TABLE $BENCH_PARTITIONED_TARGET_TABLE $BENCH_PARTITIONED_ORDERED_TARGET_TABLE"
_duplicates="$(printf '%s\n' $_fixture_names | sort | uniq -d)"
if [ -n "$_duplicates" ]; then
    echo "benchmark fixture names must be distinct; duplicated: $(printf '%s' "$_duplicates" | tr '\n' ' ')" >&2
    exit 2
fi
# The partitioned scripts also create <source>_p0..<source>_pN-1 leaves; any
# fixture with one of those names would be dropped or would block the leaf
# creation, depending on the order.
for _name in $_fixture_names; do
    case "$_name" in
        "$BENCH_PARTITIONED_SOURCE_TABLE"_p*|"$BENCH_PARTITIONED_ORDERED_SOURCE_TABLE"_p*)
            _leaf_suffix="${_name##*_p}"
            case "$_leaf_suffix" in
                ''|*[!0-9]*) ;;
                *)
                    echo "benchmark fixture '$_name' collides with a generated partition leaf" >&2
                    exit 2
                    ;;
            esac
            ;;
    esac
done
unset _fixture_names _duplicates _name _leaf_suffix _e _j
pk_count="$BENCH_PK_COLUMNS"
# m such that m^pk_count >= rows, by bisection: a linear scan is O(rows) for a
# one-column key (the default). The power is clamped because mid^pk_count can
# exceed the 64-bit range for a large midpoint.
pk_lo=1
pk_hi="$BENCH_ROWS"
while [ "$pk_lo" -lt "$pk_hi" ]; do
    pk_mid=$(( (pk_lo + pk_hi) / 2 ))
    pk_power=1
    _i=0
    while [ "$_i" -lt "$pk_count" ]; do
        # Check before multiplying: pk_mid^pk_count can exceed the 64-bit range
        # and wrap to a small/negative value, which would accept the wrong half.
        if [ "$pk_power" -gt $(( BENCH_ROWS / pk_mid )) ]; then
            pk_power="$BENCH_ROWS"
            break
        fi
        pk_power=$((pk_power * pk_mid))
        _i=$((_i + 1))
    done
    if [ "$pk_power" -ge "$BENCH_ROWS" ]; then
        pk_hi="$pk_mid"
    else
        pk_lo=$((pk_mid + 1))
    fi
done
pk_mod="$pk_lo"
# The first key column repeats every m^(p-1) rows, so the number of distinct k1
# values is ceil(rows / m^(p-1)) -- not m, which setup used to compare against.
k1_div=1
_i=1
while [ "$_i" -lt "$pk_count" ]; do
    k1_div=$((k1_div * pk_mod))
    _i=$((_i + 1))
done
k1_values=$(( (BENCH_ROWS + k1_div - 1) / k1_div ))
# The leaves are cut from 1..k1_values (the largest k1 the generator produces),
# so one leaf per distinct value is the most that can be non-empty. Passing
# pk_mod (the modulus, an upper bound) would cut leaves over values no row
# reaches and make the last leaves empty for a multi-column key.
if [ "$BENCH_PARTITIONED_LEAVES" -gt "$k1_values" ]; then
    echo "BENCH_PARTITIONED_LEAVES ($BENCH_PARTITIONED_LEAVES) exceeds the $k1_values distinct k1 values for $BENCH_ROWS rows" >&2
    exit 2
fi
unset _i
pk_def=""
pk_key=""
pk_exprs=""
pk_i=0
while [ "$pk_i" -lt "$pk_count" ]; do
    pk_i=$((pk_i + 1))
    pk_name="k$pk_i"
    pk_def="${pk_def:+$pk_def, }$pk_name bigint"
    pk_key="${pk_key:+$pk_key, }$pk_name"
    pk_div=1
    _e=$((pk_count - pk_i))
    _j=0
    while [ "$_j" -lt "$_e" ]; do
        pk_div=$((pk_div * pk_mod))
        _j=$((_j + 1))
    done
    pk_exprs="${pk_exprs:+$pk_exprs, }((g - 1) / $pk_div) % $pk_mod + 1"
done

# Deterministic source data, then the throwaway target.
echo "creating benchmark tables ($BENCH_ROWS source rows, $BENCH_PK_COLUMNS-column key) ..." >&2
psql_stdin -v ON_ERROR_STOP=1 \
    -v schema="$BENCH_SCHEMA" \
    -v source_table="$BENCH_SOURCE_TABLE" \
    -v rows="$BENCH_ROWS" \
    -v pk_def="$pk_def" \
    -v pk_key="$pk_key" \
    -v pk_exprs="$pk_exprs" \
    -f - < "$here/sql/create-source.sql"
psql_stdin -v ON_ERROR_STOP=1 \
    -v schema="$BENCH_SCHEMA" \
    -v target_table="$BENCH_TARGET_TABLE" \
    -v pk_def="$pk_def" \
    -f - < "$here/sql/create-target.sql"

# The ordered-key variant: a UUIDv4-keyed source with a (created_at, id) unique
# index, and its throwaway target.
echo "creating ordered-key benchmark tables ($BENCH_ROWS source rows) ..." >&2
psql_stdin -v ON_ERROR_STOP=1 \
    -v schema="$BENCH_SCHEMA" \
    -v source_table="$BENCH_ORDERED_SOURCE_TABLE" \
    -v rows="$BENCH_ROWS" \
    -v index="$BENCH_ORDERED_INDEX" \
    -f - < "$here/sql/create-ordered-source.sql"
psql_stdin -v ON_ERROR_STOP=1 \
    -v schema="$BENCH_SCHEMA" \
    -v target_table="$BENCH_ORDERED_TARGET_TABLE" \
    -f - < "$here/sql/create-ordered-target.sql"

# The partition-wise variant: a range-partitioned copy of the bigint-keyed
# source with BENCH_PARTITIONED_LEAVES leaves, and its throwaway target.
echo "creating partition-wise benchmark tables ($BENCH_ROWS source rows, $BENCH_PARTITIONED_LEAVES leaves) ..." >&2
psql_stdin -v ON_ERROR_STOP=1 \
    -v schema="$BENCH_SCHEMA" \
    -v source_table="$BENCH_PARTITIONED_SOURCE_TABLE" \
    -v rows="$BENCH_ROWS" \
    -v pk_def="$pk_def" \
    -v pk_key="$pk_key" \
    -v pk_exprs="$pk_exprs" \
    -v leaves="$BENCH_PARTITIONED_LEAVES" \
    -v k1_max="$k1_values" \
    -f - < "$here/sql/create-partitioned-source.sql"
psql_stdin -v ON_ERROR_STOP=1 \
    -v schema="$BENCH_SCHEMA" \
    -v target_table="$BENCH_PARTITIONED_TARGET_TABLE" \
    -v pk_def="$pk_def" \
    -f - < "$here/sql/create-target.sql"

# The partition-wise ordered_key variant: a hash-partitioned copy of the
# UUIDv4-keyed ordered fixture with BENCH_PARTITIONED_LEAVES leaves and its own
# (created_at, id) unique index, plus its throwaway target.
echo "creating partition-wise ordered-key benchmark tables ($BENCH_ROWS source rows, $BENCH_PARTITIONED_LEAVES leaves) ..." >&2
psql_stdin -v ON_ERROR_STOP=1 \
    -v schema="$BENCH_SCHEMA" \
    -v source_table="$BENCH_PARTITIONED_ORDERED_SOURCE_TABLE" \
    -v rows="$BENCH_ROWS" \
    -v index="$BENCH_PARTITIONED_ORDERED_INDEX" \
    -v leaves="$BENCH_PARTITIONED_LEAVES" \
    -f - < "$here/sql/create-partitioned-ordered-source.sql"
psql_stdin -v ON_ERROR_STOP=1 \
    -v schema="$BENCH_SCHEMA" \
    -v target_table="$BENCH_PARTITIONED_ORDERED_TARGET_TABLE" \
    -f - < "$here/sql/create-ordered-target.sql"

# dml_utils_lib.populate_migration_boundaries is SECURITY DEFINER: it writes the
# run metadata as the owner, and its boundary query scans the driving table in
# that definer context. The fixture schema is created outside the
# Liquibase-managed schemas by the benchmark's superuser, so the owner needs
# explicit USAGE and SELECT or the boundary scan fails with "permission denied
# for schema benchmark". Only the source is read there; the per-chunk workload
# runs SECURITY INVOKER as the benchmark user.
psql_stdin -q -v ON_ERROR_STOP=1 \
    -v schema="$BENCH_SCHEMA" \
    -v source_table="$BENCH_SOURCE_TABLE" \
    -v ordered_source="$BENCH_ORDERED_SOURCE_TABLE" \
    -v partitioned_source="$BENCH_PARTITIONED_SOURCE_TABLE" \
    -v partitioned_ordered_source="$BENCH_PARTITIONED_ORDERED_SOURCE_TABLE" \
    -v owner="$BENCH_OWNER_USER" \
    -f - <<'SQL'
GRANT USAGE ON SCHEMA :"schema" TO :"owner";
GRANT SELECT ON :"schema".:"source_table" TO :"owner";
GRANT SELECT ON :"schema".:"ordered_source" TO :"owner";
GRANT SELECT ON :"schema".:"partitioned_source" TO :"owner";
GRANT SELECT ON :"schema".:"partitioned_ordered_source" TO :"owner";
SQL

# A partition-wise boundary scan reads each leaf, and the definer needs SELECT on
# every one of them.
psql_stdin -q -v ON_ERROR_STOP=1 \
    -v schema="$BENCH_SCHEMA" \
    -v partitioned_source="$BENCH_PARTITIONED_SOURCE_TABLE" \
    -v partitioned_ordered_source="$BENCH_PARTITIONED_ORDERED_SOURCE_TABLE" \
    -v owner="$BENCH_OWNER_USER" \
    -f - <<'SQL'
SELECT pg_catalog.format('GRANT SELECT ON %I.%I TO %I',
                         n.nspname, c.relname, :'owner')
FROM (VALUES (pg_catalog.format('%I.%I', :'schema', :'partitioned_source')),
             (pg_catalog.format('%I.%I', :'schema', :'partitioned_ordered_source'))) AS parents(rel)
         CROSS JOIN LATERAL pg_catalog.pg_partition_tree(parents.rel::regclass) AS leaf
         JOIN pg_catalog.pg_class c ON c.oid = leaf.relid
         JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
WHERE leaf.isleaf
\gexec
SQL

echo "benchmark database ready: $BENCH_CONTAINER / $BENCH_DB" >&2
