-- Target tables for the cross-cutting exactly-once chunk execution tests. Each
-- has a unique constraint on the source's full key so inserting a row twice
-- fails, and each chunk template inserts the chunk's source rows into the
-- matching target.

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_bigint_target
(
    id bigint PRIMARY KEY
);

COMMENT ON TABLE dml_utils_fixtures.test_bigint_target IS
    'Fixture target: unique bigint key for exactly-once chunk tests.';
COMMENT ON COLUMN dml_utils_fixtures.test_bigint_target.id IS
    'Fixture target primary key.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_text_target
(
    id text PRIMARY KEY
);

COMMENT ON TABLE dml_utils_fixtures.test_text_target IS
    'Fixture target: unique text key for exactly-once chunk tests.';
COMMENT ON COLUMN dml_utils_fixtures.test_text_target.id IS
    'Fixture target primary key.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_uuid_target
(
    id uuid PRIMARY KEY
);

COMMENT ON TABLE dml_utils_fixtures.test_uuid_target IS
    'Fixture target: unique uuid key for exactly-once chunk tests.';
COMMENT ON COLUMN dml_utils_fixtures.test_uuid_target.id IS
    'Fixture target primary key.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_timestamptz_target
(
    created_at timestamptz PRIMARY KEY
);

COMMENT ON TABLE dml_utils_fixtures.test_timestamptz_target IS
    'Fixture target: unique timestamptz key for exactly-once chunk tests.';
COMMENT ON COLUMN dml_utils_fixtures.test_timestamptz_target.created_at IS
    'Fixture target primary key.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_bytea_target
(
    chash bytea PRIMARY KEY
);

COMMENT ON TABLE dml_utils_fixtures.test_bytea_target IS
    'Fixture target: unique bytea key for exactly-once chunk tests.';
COMMENT ON COLUMN dml_utils_fixtures.test_bytea_target.chash IS
    'Fixture target primary key.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_composite_mixed_target
(
    a bigint NOT NULL,
    b text   NOT NULL,
    PRIMARY KEY (a, b)
);

COMMENT ON TABLE dml_utils_fixtures.test_composite_mixed_target IS
    'Fixture target: unique (bigint, text) key for exactly-once chunk tests.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_mixed_target.a IS
    'Fixture target key part a.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_mixed_target.b IS
    'Fixture target key part b.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_timestamptz_composite_target
(
    created_at timestamptz NOT NULL,
    id         bigint      NOT NULL,
    PRIMARY KEY (created_at, id)
);

COMMENT ON TABLE dml_utils_fixtures.test_timestamptz_composite_target IS
    'Fixture target: unique (timestamptz, bigint) key for exactly-once chunk tests.';
COMMENT ON COLUMN dml_utils_fixtures.test_timestamptz_composite_target.created_at IS
    'Fixture target key part created_at.';
COMMENT ON COLUMN dml_utils_fixtures.test_timestamptz_composite_target.id IS
    'Fixture target key part id.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_composite_three_target
(
    a text    NOT NULL,
    b integer NOT NULL,
    c uuid    NOT NULL,
    PRIMARY KEY (b, a, c)
);

COMMENT ON TABLE dml_utils_fixtures.test_composite_three_target IS
    'Fixture target: unique three-column key for exactly-once chunk tests.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_three_target.a IS
    'Fixture target key part a.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_three_target.b IS
    'Fixture target key part b.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_three_target.c IS
    'Fixture target key part c.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_bytea_composite_target
(
    tenant_id  text  NOT NULL,
    collection text  NOT NULL,
    chash      bytea NOT NULL,
    PRIMARY KEY (tenant_id, collection, chash)
);

COMMENT ON TABLE dml_utils_fixtures.test_bytea_composite_target IS
    'Fixture target: unique (text, text, bytea) key for exactly-once chunk tests.';
COMMENT ON COLUMN dml_utils_fixtures.test_bytea_composite_target.tenant_id IS
    'Fixture target key part tenant_id.';
COMMENT ON COLUMN dml_utils_fixtures.test_bytea_composite_target.collection IS
    'Fixture target key part collection.';
COMMENT ON COLUMN dml_utils_fixtures.test_bytea_composite_target.chash IS
    'Fixture target key part chash.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_composite_four_target
(
    a text        NOT NULL,
    b integer     NOT NULL,
    c uuid        NOT NULL,
    d timestamptz NOT NULL,
    PRIMARY KEY (b, a, d, c)
);

COMMENT ON TABLE dml_utils_fixtures.test_composite_four_target IS
    'Fixture target: unique four-column key for exactly-once chunk tests.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_four_target.a IS
    'Fixture target key part a.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_four_target.b IS
    'Fixture target key part b.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_four_target.c IS
    'Fixture target key part c.';
COMMENT ON COLUMN dml_utils_fixtures.test_composite_four_target.d IS
    'Fixture target key part d.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_chunks_four_target
(
    tenant_id       text  NOT NULL,
    collection      text  NOT NULL,
    chash           bytea NOT NULL,
    embedding_model text  NOT NULL,
    PRIMARY KEY (tenant_id, collection, chash, embedding_model)
);

COMMENT ON TABLE dml_utils_fixtures.test_chunks_four_target IS
    'Fixture target: unique nexus.chunks-shaped four-column key for exactly-once chunk tests.';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_four_target.tenant_id IS
    'Fixture target key part tenant_id.';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_four_target.collection IS
    'Fixture target key part collection.';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_four_target.chash IS
    'Fixture target key part chash.';
COMMENT ON COLUMN dml_utils_fixtures.test_chunks_four_target.embedding_model IS
    'Fixture target key part embedding_model.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_ordered_key_target
(
    id bigint PRIMARY KEY
);

COMMENT ON TABLE dml_utils_fixtures.test_ordered_key_target IS
    'Fixture target: unique id for ordered-key exactly-once chunk tests.';
COMMENT ON COLUMN dml_utils_fixtures.test_ordered_key_target.id IS
    'Fixture target primary key.';

CREATE TABLE IF NOT EXISTS dml_utils_fixtures.test_partitioned_range_target
(
    id bigint PRIMARY KEY
);

COMMENT ON TABLE dml_utils_fixtures.test_partitioned_range_target IS
    'Fixture target: unique id for partition-wise exactly-once chunk tests.';
COMMENT ON COLUMN dml_utils_fixtures.test_partitioned_range_target.id IS
    'Fixture target primary key.';
