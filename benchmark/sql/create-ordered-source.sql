-- Deterministic ordered-key benchmark source table.
--
-- A UUIDv4-format primary key with a useful (created_at, id) unique index: the
-- shape the ordered_key strategy exists for. Run by benchmark/setup.sh with
-- :schema, :source_table, :rows and :index set. The :index variable must stay on
-- one line: a psql variable is only substituted when the name follows the colon
-- with no whitespace. :rows must be at least 1 (guarded below so direct use is
-- safe too).
\set ON_ERROR_STOP on

-- One transaction: a failure after the DROP leaves the previous fixture intact
-- instead of a partially created table (see create-source.sql).
BEGIN;

-- Reject an empty fixture before any DDL (see create-source.sql). psql does not
-- substitute variables inside a dollar-quoted body, so pass the value through a
-- transaction-local setting.
SELECT pg_catalog.set_config('benchmark.rows', :'rows', true);
DO $guard$
BEGIN
    IF pg_catalog.current_setting('benchmark.rows')::bigint < 1 THEN
        RAISE EXCEPTION 'rows must be at least 1: %',
            pg_catalog.current_setting('benchmark.rows');
    END IF;
END
$guard$;

CREATE SCHEMA IF NOT EXISTS :"schema";

COMMENT ON SCHEMA :"schema" IS
    'Benchmark fixture schema for the synthetic sweep.';

DROP TABLE IF EXISTS :"schema".:"source_table";

CREATE TABLE :"schema".:"source_table"
(
    id         uuid        PRIMARY KEY,
    created_at timestamptz NOT NULL,
    payload    text        NOT NULL
);

COMMENT ON TABLE :"schema".:"source_table" IS
    'Benchmark fixture: deterministic UUIDv4-keyed rows with a (created_at, id) order.';
COMMENT ON COLUMN :"schema".:"source_table".id IS
    'Deterministic UUIDv4-format primary key derived from the row number.';
COMMENT ON COLUMN :"schema".:"source_table".created_at IS
    'Deterministic timestamp; ten consecutive rows share one value, so id breaks ties.';
COMMENT ON COLUMN :"schema".:"source_table".payload IS
    'Deterministic payload derived from the row number.';

-- The UUID is deterministic: md5 of the row number with the version (4) and
-- variant (8) nibbles set, so a refresh reproduces the table exactly.
INSERT INTO :"schema".:"source_table" (id, created_at, payload)
SELECT pg_catalog.overlay(
               pg_catalog.overlay(pg_catalog.md5(g::text), '4', 13, 1),
               '8', 17, 1)::uuid,
       timestamptz '2020-01-01 00:00:00+00'
           + ((g - 1) / 10) * interval '1 second',
       pg_catalog.md5(g::text)
FROM pg_catalog.generate_series(1, :'rows'::bigint) AS g;

-- Build the index once after the bulk load: maintaining it row by row during
-- the INSERT costs more than one sorted build.
CREATE UNIQUE INDEX :"index"
    ON :"schema".:"source_table" (created_at, id);

COMMENT ON INDEX :"schema".:"index" IS
    'The ordered-key index: (created_at, id), with id as the tiebreaker.';

-- Refresh planner statistics (see create-source.sql).
ANALYZE :"schema".:"source_table";

COMMIT;
