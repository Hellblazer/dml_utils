CREATE OR REPLACE FUNCTION dml_utils_lib.migration_run_processing_lock_key(
    i_run_id dml_utils_data.non_null_bigint
)
    RETURNS bigint
    LANGUAGE sql
    IMMUTABLE
    STRICT
    PARALLEL SAFE
    SECURITY INVOKER
AS
$$
    -- A single bigint advisory-lock key, derived from the run id with a prefix
    -- distinct from the calculation lock's prefix. Concatenation, not format():
    -- format() is only STABLE (its type output can depend on session settings),
    -- while bigint's text output is immutable, so this expression can honestly be
    -- declared IMMUTABLE.
SELECT pg_catalog.hashtextextended(
               'dml_utils.migration_run.processing.' || i_run_id::text, 0);
$$;

COMMENT ON FUNCTION dml_utils_lib.migration_run_processing_lock_key IS
    'Returns the advisory-lock key used to serialize processing (one coordinator) '
        'for a run. IMMUTABLE: the prefix concatenation with bigint''s text output '
        'and pg_catalog.hashtextextended are immutable (pg_catalog.format is only '
        'STABLE, so it is not used). STRICT: a NULL argument would yield NULL instead '
        'of collapsing every NULL caller onto one shared key, but the non-null run-id '
        'domain rejects NULL at the call. PARALLEL SAFE: it reads no state and takes '
        'no lock. The prefix dml_utils.migration_run.processing. is distinct from '
        'migration_run_calculation_lock_key''s dml_utils.migration_run.calculation. '
        'prefix, so the two key spaces are derived from disjoint prefixed inputs; a '
        'collision would require two distinct prefixed strings to hash to the same '
        '64-bit value, not an overlap between the two namespaces.';
