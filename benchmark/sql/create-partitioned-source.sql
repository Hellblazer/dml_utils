-- Deterministic partition-wise benchmark source table.
--
-- A range-partitioned copy of the synthetic source: the same key tuples and
-- payloads as create-source.sql, split across :leaves leaves on the first key
-- column, so a partition-wise run has several comparable leaves to work
-- through. Run by benchmark/setup.sh with :schema, :source_table, :rows,
-- :pk_def, :pk_key, :pk_exprs, :leaves and :k1_max set. :k1_max is the largest
-- value of k1 that the deterministic key generator produces, so the leaves are
-- balanced. The :pk_def, :pk_key and :pk_exprs variables must each stay on one
-- line: a psql variable is only substituted when the name follows the colon
-- with no whitespace.
--
-- The first key column defined by :pk_def must be named k1: it is the partition
-- key. :leaves must be between 1 and :k1_max (the number of distinct k1 values
-- setup.sh computes), and :rows must be at least 1; setup.sh enforces both, and
-- the guard below keeps the script safe when it is run directly.
\set ON_ERROR_STOP on

-- One transaction: a failure after the DROP leaves the previous fixture intact
-- instead of a partially created table (see create-source.sql).
BEGIN;

-- Reject an empty fixture or an invalid leaf range before any DDL. psql does
-- not substitute variables inside a dollar-quoted body, so pass the values
-- through transaction-local settings.
SELECT pg_catalog.set_config('benchmark.rows', :'rows', true);
SELECT pg_catalog.set_config('benchmark.leaves', :'leaves', true);
SELECT pg_catalog.set_config('benchmark.k1_max', :'k1_max', true);
DO $guard$
BEGIN
    IF pg_catalog.current_setting('benchmark.rows')::bigint < 1 THEN
        RAISE EXCEPTION 'rows must be at least 1: %',
            pg_catalog.current_setting('benchmark.rows');
    END IF;
    IF pg_catalog.current_setting('benchmark.leaves')::bigint < 1 THEN
        RAISE EXCEPTION 'leaves must be at least 1: %',
            pg_catalog.current_setting('benchmark.leaves');
    END IF;
    IF pg_catalog.current_setting('benchmark.leaves')::bigint
        > pg_catalog.current_setting('benchmark.k1_max')::bigint THEN
        RAISE EXCEPTION 'leaves (%) must not exceed k1_max (%)',
            pg_catalog.current_setting('benchmark.leaves'),
            pg_catalog.current_setting('benchmark.k1_max');
    END IF;
END
$guard$;

CREATE SCHEMA IF NOT EXISTS :"schema";

COMMENT ON SCHEMA :"schema" IS
    'Benchmark fixture schema for the synthetic sweep.';

DROP TABLE IF EXISTS :"schema".:"source_table";

CREATE TABLE :"schema".:"source_table"
(
    :pk_def,
    payload text NOT NULL,
    PRIMARY KEY (:pk_key)
) PARTITION BY RANGE (k1);

COMMENT ON TABLE :"schema".:"source_table" IS
    'Benchmark fixture: the deterministic synthetic rows, range-partitioned by k1 for the partition-wise variant.';
COMMENT ON COLUMN :"schema".:"source_table".k1 IS
    'First key column; also the range partition key.';
COMMENT ON COLUMN :"schema".:"source_table".payload IS
    'Deterministic payload derived from the row number.';

-- Split 1..:k1_max into :leaves contiguous ranges. The last leaf ends at
-- MAXVALUE so it also catches any value above :k1_max.
SELECT pg_catalog.format(
               'CREATE TABLE %I.%I PARTITION OF %I.%I FOR VALUES FROM (%s) TO (%s)',
               :'schema', :'source_table' || '_p' || i,
               :'schema', :'source_table',
               lo,
               coalesce(hi::text, 'MAXVALUE'))
FROM (SELECT i,
             1 + (i::bigint * :'k1_max'::bigint) / :'leaves'::bigint AS lo,
             CASE
                 WHEN i = :'leaves'::integer - 1 THEN NULL
                 ELSE 1 + ((i + 1)::bigint * :'k1_max'::bigint) / :'leaves'::bigint
                 END                     AS hi
      FROM pg_catalog.generate_series(0, :'leaves'::integer - 1) AS i) AS bounds
ORDER BY i
\gexec

-- One comment per generated leaf, so the fixture is as self-describing as the
-- hand-written ones.
SELECT pg_catalog.format('COMMENT ON TABLE %I.%I IS %L',
                         :'schema', :'source_table' || '_p' || i,
                         'Benchmark fixture: range leaf ' || i || ' of ' || :'leaves'::text
                             || ' for the partition-wise variant.')
FROM pg_catalog.generate_series(0, :'leaves'::integer - 1) AS i
ORDER BY i
\gexec

-- The row number always yields the same key tuple and payload, so refreshing the
-- database reproduces the table exactly. :pk_exprs maps generate_series row g to
-- a unique key tuple.
INSERT INTO :"schema".:"source_table" (:pk_key, payload)
SELECT :pk_exprs,
       pg_catalog.md5(g::text)
FROM pg_catalog.generate_series(1, :'rows'::bigint) AS g;

-- Refresh planner statistics (see create-source.sql).
ANALYZE :"schema".:"source_table";
-- ANALYZE on the partitioned parent does not refresh the leaves, and the
-- partition-wise chunks are planned per leaf, so analyze each storage leaf too.
SELECT pg_catalog.format('ANALYZE %I.%I', n.nspname, c.relname)
FROM pg_catalog.pg_partition_tree(pg_catalog.format('%I.%I', :'schema', :'source_table')::regclass) AS leaf
         JOIN pg_catalog.pg_class AS c ON c.oid = leaf.relid
         JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
WHERE leaf.isleaf
\gexec

COMMIT;

