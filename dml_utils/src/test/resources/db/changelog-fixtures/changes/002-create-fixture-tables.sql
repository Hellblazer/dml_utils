CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_bigint
(
    id      bigint PRIMARY KEY,
    payload text
);

COMMENT ON TABLE dml_utils_fixtures.test_bigint IS
    'Fixture: a table with a single bigint primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_bigint.id IS
    'Fixture primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_bigint.payload IS
    'Fixture payload column.';

-- A second bigint-keyed table, for tests that must tell two driving tables
-- apart (for example resuming a run against a different table).
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_other
(
    id      bigint PRIMARY KEY,
    payload text
);

COMMENT ON TABLE dml_utils_fixtures.test_other IS
    'Fixture: a second table with a single bigint primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_other.id IS
    'Fixture primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_other.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_integer
(
    id      integer PRIMARY KEY,
    payload text
);

COMMENT ON TABLE dml_utils_fixtures.test_integer IS
    'Fixture: a table with a single integer primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_integer.id IS
    'Fixture primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_integer.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_smallint
(
    id      smallint PRIMARY KEY,
    payload text
);

COMMENT ON TABLE dml_utils_fixtures.test_smallint IS
    'Fixture: a table with a single smallint primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_smallint.id IS
    'Fixture primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_smallint.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_text
(
    id      text PRIMARY KEY,
    payload text
);

COMMENT ON TABLE dml_utils_fixtures.test_text IS
    'Fixture: a table with a single text primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_text.id IS
    'Fixture primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_text.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_uuid
(
    id      uuid PRIMARY KEY,
    payload text
);

COMMENT ON TABLE dml_utils_fixtures.test_uuid IS
    'Fixture: a table with a single uuid primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_uuid.id IS
    'Fixture primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_uuid.payload IS
    'Fixture payload column.';

-- The primary-key column is not named id, to prove the routines read the name
-- from the catalog.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_key
(
    key     bigint PRIMARY KEY,
    payload text
);

COMMENT ON TABLE dml_utils_fixtures.test_key IS
    'Fixture: a table whose primary key is named key, not id.';
COMMENT ON COLUMN dml_utils_fixtures.test_key.key IS
    'Fixture primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_key.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_no_pk
(
    id      bigint,
    payload text
);

COMMENT ON TABLE dml_utils_fixtures.test_no_pk IS
    'Fixture: a table without a primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_no_pk.id IS
    'Fixture id column.';
COMMENT ON COLUMN dml_utils_fixtures.test_no_pk.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_composite_pk
(
    a       bigint,
    b       bigint,
    payload text,
    PRIMARY KEY (a, b)
);

COMMENT ON TABLE dml_utils_fixtures.test_composite_pk IS
    'Fixture: a table with a composite primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_pk.a IS
    'Fixture primary-key part.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_pk.b IS
    'Fixture primary-key part.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_pk.payload IS
    'Fixture payload column.';

-- A two-column, mixed-kind primary key (bigint + text), to exercise a
-- heterogeneous key at the shortest composite arity.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_composite_mixed
(
    a       bigint,
    b       text,
    payload text,
    PRIMARY KEY (a, b)
);

COMMENT ON TABLE dml_utils_fixtures.test_composite_mixed IS
    'Fixture: a table with a two-column, mixed-kind primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_mixed.a IS
    'Fixture first primary-key column (bigint).';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_mixed.b IS
    'Fixture second primary-key column (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_mixed.payload IS
    'Fixture payload column.';

-- A two-column primary key whose text column uses an ICU collation, so the key
-- order differs from byte order (for example '_' sorts before letters and 'a'
-- before 'B'); proves the chunk predicate uses the column's collation rather
-- than assuming byte order.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_composite_collated
(
    a       bigint,
    b       text COLLATE "en-x-icu",
    payload text,
    PRIMARY KEY (a, b)
);

COMMENT ON TABLE dml_utils_fixtures.test_composite_collated IS
    'Fixture: a two-column primary key whose text column uses an ICU collation.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_collated.a IS
    'Fixture first primary-key column (bigint).';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_collated.b IS
    'Fixture second primary-key column (text, ICU-collated).';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_collated.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_numeric
(
    id      numeric PRIMARY KEY,
    payload text
);

COMMENT ON TABLE dml_utils_fixtures.test_numeric IS
    'Fixture: a table with a numeric primary key, which is not a supported key type.';
COMMENT ON COLUMN dml_utils_fixtures.test_numeric.id IS
    'Fixture primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_numeric.payload IS
    'Fixture payload column.';

-- A three-column primary key that mixes key kinds (integer, text, uuid), to
-- prove multi-column keys and heterogeneous kinds both work. The physical
-- column order (a, b, c) differs from the key order (b, a, c), so a routine
-- that reads column order instead of the index order would return the wrong
-- sequence; the key order is b (integer), a (text), c (uuid).
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_composite_three
(
    a       text    NOT NULL,
    b       integer NOT NULL,
    c       uuid    NOT NULL,
    payload text,
    PRIMARY KEY (b, a, c)
);

COMMENT ON TABLE dml_utils_fixtures.test_composite_three IS
    'Fixture: a table with a three-column, mixed-kind primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_three.b IS
    'Fixture first primary-key column (integer).';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_three.a IS
    'Fixture second primary-key column (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_three.c IS
    'Fixture third primary-key column (uuid).';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_three.payload IS
    'Fixture payload column.';

-- A two-column key whose second column is literally named id1, so the top-level
-- ORDER BY in populate_migration_boundaries would resolve the output alias id1
-- (the first key column) instead of the input column if the terminal scan were
-- built from raw column names rather than the idN aliases.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_composite_id1
(
    x       bigint,
    id1     bigint,
    payload text,
    PRIMARY KEY (x, id1)
);

COMMENT ON TABLE dml_utils_fixtures.test_composite_id1 IS
    'Fixture: a two-column key whose second column is named id1, to catch alias/column ORDER BY collisions.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_id1.x IS
    'Fixture first primary-key column.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_id1.id1 IS
    'Fixture second primary-key column, deliberately named id1.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_id1.payload IS
    'Fixture payload column.';

-- A four-column primary key that mixes every key kind except bytea (integer,
-- text, uuid, timestamptz), the supported maximum. As in test_composite_three the
-- physical column order (a, b, c, d) differs from the key order (b, a, d, c), so
-- a routine that reads column order instead of the index order returns the wrong
-- sequence.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_composite_four
(
    a       text        NOT NULL,
    b       integer     NOT NULL,
    c       uuid        NOT NULL,
    d       timestamptz NOT NULL,
    payload text,
    PRIMARY KEY (b, a, d, c)
);

COMMENT ON TABLE dml_utils_fixtures.test_composite_four IS
    'Fixture: a table with a four-column, mixed-kind primary key, the supported maximum.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_four.b IS
    'Fixture first primary-key column (integer).';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_four.a IS
    'Fixture second primary-key column (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_four.d IS
    'Fixture third primary-key column (timestamptz).';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_four.c IS
    'Fixture fourth primary-key column (uuid).';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_four.payload IS
    'Fixture payload column.';

-- Five primary-key columns, one more than the supported maximum.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_composite_five
(
    a       bigint,
    b       bigint,
    c       bigint,
    d       bigint,
    e       bigint,
    payload text,
    PRIMARY KEY (a, b, c, d, e)
);

COMMENT ON TABLE dml_utils_fixtures.test_composite_five IS
    'Fixture: a table with five primary-key columns, more than the supported maximum.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_five.a IS
    'Fixture primary-key part.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_five.b IS
    'Fixture primary-key part.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_five.c IS
    'Fixture primary-key part.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_five.d IS
    'Fixture primary-key part.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_five.e IS
    'Fixture primary-key part.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_five.payload IS
    'Fixture payload column.';

-- A partitioned table, to prove block chunking rejects a relation that has no
-- single physical heap (ctid is per-partition, and the parent has no storage).
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned
(
    id      bigint NOT NULL,
    payload text
) PARTITION BY RANGE (id);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned IS
    'Fixture: a partitioned table, which block chunking must reject.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned.id IS
    'Fixture partition key.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_p1 PARTITION OF dml_utils_fixtures.test_partitioned
    FOR VALUES FROM (0) TO (1000);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_p1 IS
    'Fixture: the first partition of test_partitioned.';

-- A partitioned parent with an index, to prove ordered-key resolution rejects a
-- relation that has no single physical heap or ordered storage of its own.
CREATE UNIQUE INDEX IF NOT EXISTS test_partitioned_id_idx
    ON dml_utils_fixtures.test_partitioned (id);

COMMENT ON INDEX dml_utils_fixtures.test_partitioned_id_idx IS
    'Fixture index on the partitioned parent, which ordered-key resolution must reject.';

-- A table with the index shapes the ordered-key resolver accepts and rejects.
-- The valid keys are (created_at, id) and (external_id); the other indexes each
-- violate one contract rule so a test can pin the corresponding rejection.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_ordered_key
(
    id             bigint                  NOT NULL,
    created_at     timestamptz             NOT NULL,
    external_id    uuid                    NOT NULL,
    label          text                    NOT NULL,
    collated_label text COLLATE "en-x-icu" NOT NULL,
    numeric_key    numeric                 NOT NULL,
    nullable_key   bigint,
    payload        text,
    PRIMARY KEY (id)
);

COMMENT ON TABLE dml_utils_fixtures.test_ordered_key IS
    'Fixture: a table with ordered-key indexes in both valid and invalid shapes.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key.id IS
    'Fixture primary key and second part of the (created_at, id) ordered key.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key.created_at IS
    'Fixture timestamptz column, the leading part of the (created_at, id) ordered key.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key.external_id IS
    'Fixture uuid column with a single-column unique index.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key.label IS
    'Fixture text column used by the partial, expression, non-unique, hash and opclass indexes.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key.collated_label IS
    'Fixture ICU-collated text column, used by the collation-mismatch index.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key.numeric_key IS
    'Fixture numeric column, an unsupported ordered-key type.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key.nullable_key IS
    'Fixture nullable bigint column, which cannot be an ordered-key column.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key.payload IS
    'Fixture payload column.';

CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_created_at_id_idx
    ON dml_utils_fixtures.test_ordered_key (created_at, id);

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_created_at_id_idx IS
    'Fixture: the valid two-column ordered key (timestamptz, bigint).';

CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_external_id_idx
    ON dml_utils_fixtures.test_ordered_key (external_id);

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_external_id_idx IS
    'Fixture: the valid single-column uuid ordered key.';

-- INCLUDE columns are not part of the key order, so this resolves to the same
-- two columns as test_ordered_key_created_at_id_idx.
CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_include_idx
    ON dml_utils_fixtures.test_ordered_key (created_at, id) INCLUDE (label);

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_include_idx IS
    'Fixture: a valid key with a non-key INCLUDE column that resolution must ignore.';

CREATE INDEX IF NOT EXISTS test_ordered_key_nonunique_idx
    ON dml_utils_fixtures.test_ordered_key (label);

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_nonunique_idx IS
    'Fixture: a non-unique index, which ordered-key resolution must reject.';

CREATE INDEX IF NOT EXISTS test_ordered_key_hash_idx
    ON dml_utils_fixtures.test_ordered_key USING hash (label);

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_hash_idx IS
    'Fixture: a hash index, which ordered-key resolution must reject.';

CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_expression_idx
    ON dml_utils_fixtures.test_ordered_key (pg_catalog.lower(label));

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_expression_idx IS
    'Fixture: an expression index, which ordered-key resolution must reject.';

CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_partial_idx
    ON dml_utils_fixtures.test_ordered_key (label) WHERE label <> '';

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_partial_idx IS
    'Fixture: a partial index, which ordered-key resolution must reject.';

CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_desc_idx
    ON dml_utils_fixtures.test_ordered_key (created_at DESC, id);

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_desc_idx IS
    'Fixture: a DESC index, which ordered-key resolution must reject.';

CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_nulls_first_idx
    ON dml_utils_fixtures.test_ordered_key (created_at NULLS FIRST, id);

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_nulls_first_idx IS
    'Fixture: a NULLS FIRST index, which ordered-key resolution must reject.';

CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_nullable_idx
    ON dml_utils_fixtures.test_ordered_key (nullable_key);

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_nullable_idx IS
    'Fixture: a unique index on a nullable column, which ordered-key resolution must reject.';

CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_four_idx
    ON dml_utils_fixtures.test_ordered_key (created_at, id, external_id, label);

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_four_idx IS
    'Fixture: the valid four-column ordered key (timestamptz, bigint, uuid, text), the supported maximum.';

CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_five_idx
    ON dml_utils_fixtures.test_ordered_key (created_at, id, external_id, label, collated_label);

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_five_idx IS
    'Fixture: a five-column index, more than the supported maximum.';

CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_collation_idx
    ON dml_utils_fixtures.test_ordered_key (collated_label COLLATE "C");

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_collation_idx IS
    'Fixture: an index whose collation differs from its column, which resolution must reject.';

CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_opclass_idx
    ON dml_utils_fixtures.test_ordered_key (label text_pattern_ops);

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_opclass_idx IS
    'Fixture: a non-default btree opclass, which ordered-key resolution must reject.';

CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_numeric_idx
    ON dml_utils_fixtures.test_ordered_key (numeric_key);

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_numeric_idx IS
    'Fixture: a unique index on an unsupported key type, which resolution must reject.';

-- The case ordered_key exists for: a random UUID primary key with a useful
-- time/ID order supplied by a separate unique index.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_ordered_key_uuid
(
    id         uuid PRIMARY KEY,
    created_at timestamptz NOT NULL,
    payload    text
);

COMMENT ON TABLE dml_utils_fixtures.test_ordered_key_uuid IS
    'Fixture: a UUIDv4 primary key with a (created_at, id) ordered key.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key_uuid.id IS
    'Fixture random-ish UUID primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key_uuid.created_at IS
    'Fixture timestamptz, the leading part of the ordered key.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key_uuid.payload IS
    'Fixture payload column.';

CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_uuid_created_at_id_idx
    ON dml_utils_fixtures.test_ordered_key_uuid (created_at, id);

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_uuid_created_at_id_idx IS
    'Fixture: the valid (timestamptz, uuid) ordered key.';

-- A natural text key whose primary-key index is itself the ordered key.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_ordered_key_text
(
    natural_key text PRIMARY KEY,
    payload     text
);

COMMENT ON TABLE dml_utils_fixtures.test_ordered_key_text IS
    'Fixture: a table whose natural text primary key orders the chunks.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key_text.natural_key IS
    'Fixture natural text primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key_text.payload IS
    'Fixture payload column.';

-- A single-column timestamptz ordered key with a separate surrogate primary key.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_ordered_key_timestamptz
(
    id         bigint PRIMARY KEY,
    created_at timestamptz NOT NULL,
    payload    text
);

COMMENT ON TABLE dml_utils_fixtures.test_ordered_key_timestamptz IS
    'Fixture: a separate unique timestamptz ordered key.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key_timestamptz.id IS
    'Fixture surrogate primary key, not the ordered key.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key_timestamptz.created_at IS
    'Fixture timestamptz, the unique ordered key.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key_timestamptz.payload IS
    'Fixture payload column.';

CREATE UNIQUE INDEX IF NOT EXISTS test_ordered_key_timestamptz_created_at_idx
    ON dml_utils_fixtures.test_ordered_key_timestamptz (created_at);

COMMENT ON INDEX dml_utils_fixtures.test_ordered_key_timestamptz_created_at_idx IS
    'Fixture: the valid single-column timestamptz ordered key.';

-- A single-column timestamptz primary key.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_timestamptz_pk
(
    created_at timestamptz PRIMARY KEY,
    payload    text
);

COMMENT ON TABLE dml_utils_fixtures.test_timestamptz_pk IS
    'Fixture: a table with a single timestamptz primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_timestamptz_pk.created_at IS
    'Fixture timestamptz primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_timestamptz_pk.payload IS
    'Fixture payload column.';

-- A composite (timestamptz, bigint) primary key.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_timestamptz_composite_pk
(
    created_at timestamptz NOT NULL,
    id         bigint      NOT NULL,
    payload    text,
    PRIMARY KEY (created_at, id)
);

COMMENT ON TABLE dml_utils_fixtures.test_timestamptz_composite_pk IS
    'Fixture: a table with a two-column (timestamptz, bigint) primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_timestamptz_composite_pk.created_at IS
    'Fixture first primary-key column (timestamptz).';
COMMENT ON COLUMN dml_utils_fixtures.test_timestamptz_composite_pk.id IS
    'Fixture second primary-key column (bigint).';
COMMENT ON COLUMN dml_utils_fixtures.test_timestamptz_composite_pk.payload IS
    'Fixture payload column.';

-- Declarative partitioned fixtures for partition-wise chunking. The leaf names
-- are deliberately not in bound order, so an enumeration that sorts by name
-- rather than by partition bound is observable.

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_range
(
    id      bigint NOT NULL,
    payload text,
    PRIMARY KEY (id)
) PARTITION BY RANGE (id);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_range IS
    'Fixture: a range-partitioned parent with three leaves.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_range.id IS
    'Fixture range key and primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_range.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_range_mid
    PARTITION OF dml_utils_fixtures.test_partitioned_range
        FOR VALUES FROM (100) TO (200);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_range_mid IS
    'Fixture: the middle range leaf, created before the low leaf.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_range_high
    PARTITION OF dml_utils_fixtures.test_partitioned_range
        FOR VALUES FROM (200) TO (300);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_range_high IS
    'Fixture: the high range leaf.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_range_low
    PARTITION OF dml_utils_fixtures.test_partitioned_range
        FOR VALUES FROM (0) TO (100);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_range_low IS
    'Fixture: the low range leaf, created after the other two.';

-- A parent unique index for partition-wise ordered-key runs. PostgreSQL creates
-- the matching child index on every leaf (and on partitions attached later).
CREATE UNIQUE INDEX IF NOT EXISTS test_partitioned_range_ordered_key_idx
    ON dml_utils_fixtures.test_partitioned_range (id);

COMMENT ON INDEX dml_utils_fixtures.test_partitioned_range_ordered_key_idx IS
    'Fixture: the parent unique index for partition-wise ordered-key runs.';

-- A two-level tree: the low range leaf is itself hash-partitioned, so the
-- enumeration must expand the sub-parent to its leaves.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_multi
(
    id      bigint  NOT NULL,
    bucket  integer NOT NULL,
    payload text,
    PRIMARY KEY (id, bucket)
) PARTITION BY RANGE (id);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_multi IS
    'Fixture: a two-level range-then-hash partitioned parent.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_multi.id IS
    'Fixture range key.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_multi.bucket IS
    'Fixture hash key inside the low range leaf.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_multi.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_multi_low
    PARTITION OF dml_utils_fixtures.test_partitioned_multi
        FOR VALUES FROM (0) TO (100) PARTITION BY HASH (bucket);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_multi_low IS
    'Fixture: the low range sub-parent, hash-partitioned into two leaves.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_multi_low_h1
    PARTITION OF dml_utils_fixtures.test_partitioned_multi_low
        FOR VALUES WITH (MODULUS 2, REMAINDER 1);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_multi_low_h1 IS
    'Fixture: hash leaf remainder 1, created before remainder 0.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_multi_low_h0
    PARTITION OF dml_utils_fixtures.test_partitioned_multi_low
        FOR VALUES WITH (MODULUS 2, REMAINDER 0);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_multi_low_h0 IS
    'Fixture: hash leaf remainder 0.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_multi_high
    PARTITION OF dml_utils_fixtures.test_partitioned_multi
        FOR VALUES FROM (100) TO (200);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_multi_high IS
    'Fixture: the high range leaf, not sub-partitioned.';

-- A parent index for the multi-level partition-wise ordered-key test; the child
-- indexes follow the sub-partition tree, so resolving each storage leaf's index
-- exercises the recursive index walk.
CREATE UNIQUE INDEX IF NOT EXISTS test_partitioned_multi_ordered_key_idx
    ON dml_utils_fixtures.test_partitioned_multi (id, bucket);

COMMENT ON INDEX dml_utils_fixtures.test_partitioned_multi_ordered_key_idx IS
    'Fixture: a two-level partitioned unique index for partition-wise ordered keys.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_list
(
    id      integer NOT NULL,
    payload text,
    PRIMARY KEY (id)
) PARTITION BY LIST (id);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_list IS
    'Fixture: a list-partitioned parent whose leaves sort by bound, not name.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_list.id IS
    'Fixture list key and primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_list.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_list_a
    PARTITION OF dml_utils_fixtures.test_partitioned_list
        FOR VALUES IN (3);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_list_a IS
    'Fixture: the list leaf for 3, created before the leaf for 1 and 2; its name sorts first but its bound sorts last.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_list_z
    PARTITION OF dml_utils_fixtures.test_partitioned_list
        FOR VALUES IN (1, 2);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_list_z IS
    'Fixture: the list leaf for 1 and 2; its name sorts last but its bound sorts first.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_empty
(
    id      integer NOT NULL,
    payload text,
    PRIMARY KEY (id)
) PARTITION BY RANGE (id);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_empty IS
    'Fixture: a partitioned parent with no leaves.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_empty.id IS
    'Fixture range key.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_empty.payload IS
    'Fixture payload column.';

-- A text partition key whose bound contains a backslash, so the deparsed bound
-- text exposes standard_conforming_strings ('a\b' when on, 'a\\b' when off).
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_text_escape
(
    s       text NOT NULL,
    payload text
) PARTITION BY RANGE (s);

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_text_escape_a
    PARTITION OF dml_utils_fixtures.test_partitioned_text_escape
        FOR VALUES FROM (E'a\\b') TO (E'a\\c');

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_text_escape IS
    'Fixture: a text-partitioned parent whose bound contains a backslash.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_text_escape.s IS
    'Fixture range key (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_text_escape.payload IS
    'Fixture payload column.';
COMMENT ON TABLE dml_utils_fixtures.test_partitioned_text_escape_a IS
    'Fixture: the only leaf, bound by a backslash-containing value.';

-- A bytea partition key, so the deparsed bound text exposes bytea_output
-- ('\x01' with hex, '\001' with escape).
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_bytea
(
    b       bytea NOT NULL,
    payload text
) PARTITION BY RANGE (b);

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_bytea_a
    PARTITION OF dml_utils_fixtures.test_partitioned_bytea
        FOR VALUES FROM ('\x01'::bytea) TO ('\x02'::bytea);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_bytea IS
    'Fixture: a bytea-partitioned parent, to pin the deparsed bound text.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_bytea.b IS
    'Fixture range key (bytea).';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_bytea.payload IS
    'Fixture payload column.';
COMMENT ON TABLE dml_utils_fixtures.test_partitioned_bytea_a IS
    'Fixture: the only leaf, bound by bytea values.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_detach
(
    id      integer NOT NULL,
    payload text
) PARTITION BY RANGE (id);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_detach IS
    'Fixture: a partitioned parent used to prove a detached leaf is not enumerated.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_detach.id IS
    'Fixture range key.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_detach.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_detach_a
    PARTITION OF dml_utils_fixtures.test_partitioned_detach
        FOR VALUES FROM (0) TO (10);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_detach_a IS
    'Fixture: the leaf the detach test removes from the tree and reattaches.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_detach_b
    PARTITION OF dml_utils_fixtures.test_partitioned_detach
        FOR VALUES FROM (10) TO (20);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_detach_b IS
    'Fixture: the leaf that stays attached.';

-- A partitioned parent used by the foreign-leaf rejection test. The foreign leaf
-- itself is created by the test as the owner: the fixture codegen container does
-- not install the postgres_fdw extension, so it cannot be part of this changelog.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_foreign
(
    id      integer NOT NULL,
    payload text
) PARTITION BY RANGE (id);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_foreign IS
    'Fixture: a partitioned parent the test attaches a foreign-table leaf to.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_foreign.id IS
    'Fixture range key.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_foreign.payload IS
    'Fixture payload column.';

-- A partitioned parent whose leaf name needs identifier quoting, to prove the
-- per-leaf render quotes the schema, table and alias rather than interpolating
-- them raw.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_quoted
(
    id      bigint NOT NULL,
    payload text
) PARTITION BY RANGE (id);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_quoted IS
    'Fixture: a partitioned parent with an unusually named leaf.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_quoted.id IS
    'Fixture range key.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_quoted.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures."test partitioned ""odd"""
    PARTITION OF dml_utils_fixtures.test_partitioned_quoted
        FOR VALUES FROM (0) TO (100);

COMMENT ON TABLE dml_utils_fixtures."test partitioned ""odd""" IS
    'Fixture: a leaf whose name contains a space and a double quote.';

-- A top-level hash-partitioned parent with two leaves, for the partition-wise
-- integration matrix.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_hash
(
    id      bigint NOT NULL,
    payload text,
    PRIMARY KEY (id)
) PARTITION BY HASH (id);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_hash IS
    'Fixture: a hash-partitioned parent with two leaves.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_hash.id IS
    'Fixture hash key and primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_hash.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_hash_p0
    PARTITION OF dml_utils_fixtures.test_partitioned_hash
        FOR VALUES WITH (MODULUS 2, REMAINDER 0);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_hash_p0 IS
    'Fixture: hash leaf remainder 0.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_hash_p1
    PARTITION OF dml_utils_fixtures.test_partitioned_hash
        FOR VALUES WITH (MODULUS 2, REMAINDER 1);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_hash_p1 IS
    'Fixture: hash leaf remainder 1.';

-- A traditional INHERITS parent and its child: the parent has relkind 'r' but
-- is not one physical heap, so block chunking must reject it.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_inheritance_parent
(
    id      bigint NOT NULL,
    payload text
);

COMMENT ON TABLE dml_utils_fixtures.test_inheritance_parent IS
    'Fixture: a traditional INHERITS parent (not a single physical heap).';
COMMENT ON COLUMN dml_utils_fixtures.test_inheritance_parent.id IS
    'Fixture key column.';
COMMENT ON COLUMN dml_utils_fixtures.test_inheritance_parent.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_inheritance_child
(
)
    INHERITS (dml_utils_fixtures.test_inheritance_parent);

COMMENT ON TABLE dml_utils_fixtures.test_inheritance_child IS
    'Fixture: the ordinary child of the INHERITS fixture.';

-- A date-partitioned parent: the manifest order sorts the deparsed bounds, and
-- a date bound's text depends on DateStyle unless leaf_partitions pins it. The
-- February leaf is created first and its name sorts before the January name, so
-- only the bound can produce the January-first order.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_date
(
    created_at date NOT NULL,
    payload    text
) PARTITION BY RANGE (created_at);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_date IS
    'Fixture: a date-range-partitioned parent for the DateStyle ordering case.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_date.created_at IS
    'Fixture range key (date).';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_date.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_date_february
    PARTITION OF dml_utils_fixtures.test_partitioned_date
        FOR VALUES FROM ('2020-02-01') TO ('2020-02-02');

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_date_february IS
    'Fixture: the February date leaf (created first, name sorts first).';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_date_january
    PARTITION OF dml_utils_fixtures.test_partitioned_date
        FOR VALUES FROM ('2020-01-02') TO ('2020-01-03');

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_date_january IS
    'Fixture: the January date leaf (bound sorts first).';

-- A timestamptz-partitioned parent: pg_get_expr renders a timestamptz bound in
-- the session time zone unless leaf_partitions pins it.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_time
(
    created_at timestamptz NOT NULL,
    payload    text
) PARTITION BY RANGE (created_at);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_time IS
    'Fixture: a timestamptz-range-partitioned parent for the TimeZone case.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_time.created_at IS
    'Fixture range key (timestamptz).';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_time.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_time_2026
    PARTITION OF dml_utils_fixtures.test_partitioned_time
        FOR VALUES FROM ('2026-01-01 00:00:00+00') TO ('2026-02-01 00:00:00+00');

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_time_2026 IS
    'Fixture: the January 2026 timestamptz leaf.';

-- A single-column bytea primary key, the shape of a content hash.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_bytea_pk
(
    chash   bytea PRIMARY KEY,
    payload text
);

COMMENT ON TABLE dml_utils_fixtures.test_bytea_pk IS
    'Fixture: a table with a single bytea primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_bytea_pk.chash IS
    'Fixture bytea primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_bytea_pk.payload IS
    'Fixture payload column.';

-- A composite (text, text, bytea) primary key, the shape of a chunk table keyed
-- by tenant, collection and content hash.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_bytea_composite_pk
(
    tenant_id  text  NOT NULL,
    collection text  NOT NULL,
    chash      bytea NOT NULL,
    payload    text,
    PRIMARY KEY (tenant_id, collection, chash)
);

COMMENT ON TABLE dml_utils_fixtures.test_bytea_composite_pk IS
    'Fixture: a table with a three-column (text, text, bytea) primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_bytea_composite_pk.tenant_id IS
    'Fixture first primary-key column (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_bytea_composite_pk.collection IS
    'Fixture second primary-key column (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_bytea_composite_pk.chash IS
    'Fixture third primary-key column (bytea).';
COMMENT ON COLUMN dml_utils_fixtures.test_bytea_composite_pk.payload IS
    'Fixture payload column.';

-- The same key on a list-partitioned parent: the primary key is on the parent
-- (and on each leaf), as it is on a partitioned chunk table.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_bytea_partitioned
(
    tenant_id  text  NOT NULL,
    collection text  NOT NULL,
    chash      bytea NOT NULL,
    payload    text,
    PRIMARY KEY (tenant_id, collection, chash)
) PARTITION BY LIST (collection);

COMMENT ON TABLE dml_utils_fixtures.test_bytea_partitioned IS
    'Fixture: a list-partitioned parent with a (text, text, bytea) primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_bytea_partitioned.tenant_id IS
    'Fixture first primary-key column (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_bytea_partitioned.collection IS
    'Fixture list key and second primary-key column (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_bytea_partitioned.chash IS
    'Fixture third primary-key column (bytea).';
COMMENT ON COLUMN dml_utils_fixtures.test_bytea_partitioned.payload IS
    'Fixture payload column.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_bytea_partitioned_beta
    PARTITION OF dml_utils_fixtures.test_bytea_partitioned
        FOR VALUES IN ('beta');

COMMENT ON TABLE dml_utils_fixtures.test_bytea_partitioned_beta IS
    'Fixture: the leaf for collection beta, created before alpha.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_bytea_partitioned_alpha
    PARTITION OF dml_utils_fixtures.test_bytea_partitioned
        FOR VALUES IN ('alpha');

COMMENT ON TABLE dml_utils_fixtures.test_bytea_partitioned_alpha IS
    'Fixture: the leaf for collection alpha.';

-- The shape of nexus.chunks: a four-column primary key (tenant_id text,
-- collection text, chash bytea, embedding_model text), with the bytea column
-- third. A second unique index puts the same columns in another order with the
-- bytea column last, for the ordered_key strategy.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_chunks_four
(
    tenant_id       text  NOT NULL,
    collection      text  NOT NULL,
    chash           bytea NOT NULL,
    embedding_model text  NOT NULL,
    payload         text,
    PRIMARY KEY (tenant_id, collection, chash, embedding_model)
);

COMMENT ON TABLE dml_utils_fixtures.test_chunks_four IS
    'Fixture: a table with the nexus.chunks four-column (text, text, bytea, text) primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_four.tenant_id IS
    'Fixture first primary-key column (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_four.collection IS
    'Fixture second primary-key column (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_four.chash IS
    'Fixture third primary-key column (bytea).';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_four.embedding_model IS
    'Fixture fourth primary-key column (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_four.payload IS
    'Fixture payload column.';

CREATE UNIQUE INDEX IF NOT EXISTS test_chunks_four_model_idx
    ON dml_utils_fixtures.test_chunks_four (embedding_model, tenant_id, collection, chash);

COMMENT ON INDEX dml_utils_fixtures.test_chunks_four_model_idx IS
    'Fixture: a valid four-column ordered key (text, text, text, bytea) with the bytea column last.';

CREATE UNIQUE INDEX IF NOT EXISTS test_chunks_four_middle_idx
    ON dml_utils_fixtures.test_chunks_four (embedding_model, chash, tenant_id, collection);

COMMENT ON INDEX dml_utils_fixtures.test_chunks_four_middle_idx IS
    'Fixture: a valid four-column ordered key (text, bytea, text, text) with the bytea column in the middle.';

-- The same four columns with the bytea column first, so a primary-key run covers
-- a bytea key position other than third.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_chunks_four_bytea_first
(
    tenant_id       text  NOT NULL,
    collection      text  NOT NULL,
    chash           bytea NOT NULL,
    embedding_model text  NOT NULL,
    payload         text,
    PRIMARY KEY (chash, tenant_id, collection, embedding_model)
);

COMMENT ON TABLE dml_utils_fixtures.test_chunks_four_bytea_first IS
    'Fixture: the nexus.chunks columns with a four-column primary key whose bytea column is first.';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_four_bytea_first.tenant_id IS
    'Fixture second primary-key column (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_four_bytea_first.collection IS
    'Fixture third primary-key column (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_four_bytea_first.chash IS
    'Fixture first primary-key column (bytea).';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_four_bytea_first.embedding_model IS
    'Fixture fourth primary-key column (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_four_bytea_first.payload IS
    'Fixture payload column.';

-- The same table partitioned two levels, as nexus.chunks is: list-partitioned by
-- embedding_model, then each model's partition by tenant_id, with a default leaf
-- under each model for the other tenants. Every partition key is in the primary
-- key and in the second unique index, which PostgreSQL requires.
CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_chunks_partitioned
(
    tenant_id       text  NOT NULL,
    collection      text  NOT NULL,
    chash           bytea NOT NULL,
    embedding_model text  NOT NULL,
    payload         text,
    PRIMARY KEY (tenant_id, collection, chash, embedding_model)
) PARTITION BY LIST (embedding_model);

COMMENT ON TABLE dml_utils_fixtures.test_chunks_partitioned IS
    'Fixture: a two-level partitioned parent with the nexus.chunks four-column primary key.';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_partitioned.tenant_id IS
    'Fixture first primary-key column (text) and second-level list key.';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_partitioned.collection IS
    'Fixture second primary-key column (text).';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_partitioned.chash IS
    'Fixture third primary-key column (bytea).';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_partitioned.embedding_model IS
    'Fixture fourth primary-key column (text) and first-level list key.';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_partitioned.payload IS
    'Fixture payload column.';

CREATE UNIQUE INDEX IF NOT EXISTS test_chunks_partitioned_model_idx
    ON dml_utils_fixtures.test_chunks_partitioned (embedding_model, tenant_id, collection, chash);

COMMENT ON INDEX dml_utils_fixtures.test_chunks_partitioned_model_idx IS
    'Fixture: a valid four-column ordered key on the partitioned parent, bytea last.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_chunks_partitioned_m1
    PARTITION OF dml_utils_fixtures.test_chunks_partitioned
        FOR VALUES IN ('m1') PARTITION BY LIST (tenant_id);

COMMENT ON TABLE dml_utils_fixtures.test_chunks_partitioned_m1 IS
    'Fixture: the first-level partition for embedding model m1, itself partitioned by tenant.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_chunks_partitioned_m1_t0
    PARTITION OF dml_utils_fixtures.test_chunks_partitioned_m1
        FOR VALUES IN ('t0');

COMMENT ON TABLE dml_utils_fixtures.test_chunks_partitioned_m1_t0 IS
    'Fixture: the leaf for model m1, tenant t0.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_chunks_partitioned_m1_t1
    PARTITION OF dml_utils_fixtures.test_chunks_partitioned_m1
        FOR VALUES IN ('t1');

COMMENT ON TABLE dml_utils_fixtures.test_chunks_partitioned_m1_t1 IS
    'Fixture: the leaf for model m1, tenant t1.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_chunks_partitioned_m1_other
    PARTITION OF dml_utils_fixtures.test_chunks_partitioned_m1 DEFAULT;

COMMENT ON TABLE dml_utils_fixtures.test_chunks_partitioned_m1_other IS
    'Fixture: the default leaf for model m1, every other tenant.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_chunks_partitioned_m2
    PARTITION OF dml_utils_fixtures.test_chunks_partitioned
        FOR VALUES IN ('m2') PARTITION BY LIST (tenant_id);

COMMENT ON TABLE dml_utils_fixtures.test_chunks_partitioned_m2 IS
    'Fixture: the first-level partition for embedding model m2, itself partitioned by tenant.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_chunks_partitioned_m2_t0
    PARTITION OF dml_utils_fixtures.test_chunks_partitioned_m2
        FOR VALUES IN ('t0');

COMMENT ON TABLE dml_utils_fixtures.test_chunks_partitioned_m2_t0 IS
    'Fixture: the leaf for model m2, tenant t0.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_chunks_partitioned_m2_t1
    PARTITION OF dml_utils_fixtures.test_chunks_partitioned_m2
        FOR VALUES IN ('t1');

COMMENT ON TABLE dml_utils_fixtures.test_chunks_partitioned_m2_t1 IS
    'Fixture: the leaf for model m2, tenant t1.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_chunks_partitioned_m2_other
    PARTITION OF dml_utils_fixtures.test_chunks_partitioned_m2 DEFAULT;

COMMENT ON TABLE dml_utils_fixtures.test_chunks_partitioned_m2_other IS
    'Fixture: the default leaf for model m2, every other tenant.';
