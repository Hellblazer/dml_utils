CREATE OR REPLACE PROCEDURE dml_utils_lib.run_migration_worker(
    i_run_id dml_utils_data.non_null_bigint,
    i_coordinator_pid dml_utils_data.positive_integer,
    i_attempt_started_at dml_utils_data.non_null_timestamptz,
    i_worker_no dml_utils_data.positive_integer
)
    LANGUAGE plpgsql
    SECURITY INVOKER
AS
$$
DECLARE
    l_sql_text              text;
    l_table_schema_name     text;
    l_table_name            text;
    l_table_alias           text;
    l_chunk_by              dml_utils_data.chunking_strategy;
    l_partition_wise        boolean;
    l_sleep_ms              integer;
    l_max_retries           integer;
    l_retry_backoff_ms      integer;
    l_synchronous_commit    boolean;
    l_key_columns           name[];
    l_key_kinds             text[];
    l_render_prepared       record;
    l_block_template        text;
    l_cancelled_at          timestamptz;
    l_paused_at             timestamptz;
    l_total_chunks          bigint;
    l_completed_chunks      bigint;
    l_attempt_failed        boolean;
    l_coordinator_alive     boolean;
    l_boundary_no           bigint;
    l_leaf_ordinal          integer;
    l_previous_leaf_ordinal integer;
    l_chunk_schema_name     text;
    l_chunk_table_name      text;
    l_start_values          text[];
    l_end_values            text[];
    l_is_final              boolean;
    l_claimed_at            timestamptz;
    l_has_more              boolean;
    l_chunk_sql             text;
    l_rows_affected         bigint;
    l_progress_pct          integer;
    l_leaf_schema_name      text;
    l_leaf_name             text;
    l_leaf_oid              oid;
    l_leaf_bound            text;
    l_leaf_filepath         text;
    l_no_work               boolean;
    l_failed                boolean;
    l_error_sqlstate        text;
    l_error_message         text;
    l_error_boundary_no     bigint;
    l_retry_attempt         integer;
    l_sleep_remaining_ms    integer;
    l_slice_ms              integer;
    l_stop_wait             boolean;
BEGIN
    PERFORM dml_utils_lib.assert_read_committed();

    -- Execute the validated chunk SQL with the same string literal semantics
    -- the validators used. The worker's own session is fresh, so a session-level
    -- set is safe and survives the per-chunk COMMITs.
    PERFORM pg_catalog.set_config('standard_conforming_strings', 'on', false);

    -- ADR 0007: the worker's CALL is one top-level statement, so a role/database
    -- statement_timeout would cover the entire loop. The coordinator zeroes
    -- statement_timeout in its launching session (workers inherit it at launch);
    -- also pin it to 0 for this session so subsequent statements are defensive.
    -- lock_timeout remains inherited and applies per lock wait.
    PERFORM pg_catalog.set_config('statement_timeout', '0', false);

    SELECT run.sql_text,
           run.driving_table_schema_name::text,
           run.driving_table_name::text,
           run.driving_table_alias::text,
           run.chunk_by,
           run.partition_wise::boolean,
           run.sleep_ms::integer,
           run.max_retries::integer,
           run.retry_backoff_ms::integer,
           run.synchronous_commit::boolean
    INTO l_sql_text, l_table_schema_name, l_table_name, l_table_alias,
        l_chunk_by, l_partition_wise, l_sleep_ms, l_max_retries,
        l_retry_backoff_ms, l_synchronous_commit
    FROM dml_utils_data.migration_run AS run
    WHERE run.run_id = i_run_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'migration run % does not exist', i_run_id
            USING ERRCODE = 'P0002';
    END IF;

    -- Apply this run's commit durability to the worker session before any chunk
    -- transaction commits. The default stays durable (on); a run that opted into
    -- asynchronous commit skips the per-chunk WAL flush, so a crash can lose the
    -- most recent committed chunks whole and resume redoes them.
    PERFORM pg_catalog.set_config(
            'synchronous_commit',
            CASE WHEN l_synchronous_commit THEN 'on' ELSE 'off' END,
            false);

    -- The worker prepares the render context once and reuses it for every chunk
    -- of its assigned leaves; this is the same run-invariant context the
    -- coordinator used to prepare. A blocks run has no key context and validates
    -- the template once here. For key strategies migration_run_boundary_key
    -- checks the stored key and its collations before returning it, so the
    -- worker does not repeat that check (blocks runs have no key snapshot).
    IF l_chunk_by = 'blocks' THEN
        l_key_columns := ARRAY ['ctid']::name[];
        l_key_kinds := ARRAY ['bigint']::text[];
        PERFORM dml_utils_lib.assert_chunking_template(i_sql_text => l_sql_text);
        l_block_template := dml_utils_lib.prepare_block_chunk_sql_render(
                i_sql_text => l_sql_text);
    ELSE
        SELECT key.o_key_columns,
               key.o_key_kinds
        INTO l_key_columns, l_key_kinds
        FROM dml_utils_lib.migration_run_boundary_key(i_run_id => i_run_id) AS key;
        IF l_key_columns IS NULL OR l_key_kinds IS NULL THEN
            RAISE EXCEPTION 'run % has no stored boundary key', i_run_id
                USING ERRCODE = '55000';
        END IF;
        l_render_prepared := dml_utils_lib.prepare_chunk_sql_render(
                i_sql_text => l_sql_text,
                i_schema_name => l_table_schema_name,
                i_table_name => l_table_name,
                i_table_alias => l_table_alias,
                i_key_columns => l_key_columns,
                i_key_kinds => l_key_kinds);
    END IF;

    PERFORM pg_catalog.set_config(
            'application_name',
            pg_catalog.format('dml_utils run %s worker %s', i_run_id, i_worker_no),
            false);

    LOOP
        -- One query per iteration: cheap stop checks and the shard aggregate for
        -- the progress estimate. After the COMMIT at the end of each iteration
        -- this takes a fresh READ COMMITTED snapshot and sees committed pause,
        -- cancel, error-latch and coordinator-loss state. The shared run counters
        -- are finalized only at completion, so read the bounded shard sum.
        SELECT run.cancelled_at,
               run.paused_at,
               run.total_chunks,
               (SELECT coalesce(
                               pg_catalog.sum(progress.completed_chunks), 0)::bigint
                FROM dml_utils_data.migration_run_worker_progress AS progress
                WHERE progress.run_id = run.run_id),
               dml_utils_lib.migration_run_attempt_failed(
                       i_run_id => i_run_id,
                       i_attempt_started_at => i_attempt_started_at),
               dml_utils_lib.migration_run_coordinator_alive(
                       i_run_id => i_run_id,
                       i_coordinator_pid => i_coordinator_pid)
        INTO l_cancelled_at, l_paused_at, l_total_chunks, l_completed_chunks,
            l_attempt_failed, l_coordinator_alive
        FROM dml_utils_data.migration_run AS run
        WHERE run.run_id = i_run_id;

        IF NOT FOUND
            OR l_cancelled_at IS NOT NULL
            OR l_paused_at IS NOT NULL
            OR l_attempt_failed
            OR NOT l_coordinator_alive
        THEN
            COMMIT;
            RETURN;
        END IF;

        l_no_work := false;
        l_failed := false;
        l_error_sqlstate := NULL;
        l_error_message := NULL;
        l_error_boundary_no := NULL;
        l_boundary_no := NULL;
        l_leaf_ordinal := NULL;
        l_chunk_schema_name := NULL;
        l_chunk_table_name := NULL;
        l_start_values := NULL;
        l_end_values := NULL;
        l_is_final := NULL;
        l_claimed_at := NULL;
        l_has_more := NULL;

        -- Claim in its own subtransaction that succeeds, so the claimed row's
        -- lock survives a later chunk subtransaction rollback and is held until
        -- this worker commits the failure/retry state. That closes the window in
        -- which another worker could claim and re-fail the same boundary before
        -- the failure latch row is visible.
        BEGIN
            SELECT claimed.o_boundary_no,
                   claimed.o_leaf_ordinal,
                   claimed.o_chunk_schema_name,
                   claimed.o_chunk_table_name,
                   claimed.o_start_values,
                   claimed.o_end_values,
                   claimed.o_is_final,
                   claimed.o_claimed_at,
                   claimed.o_has_more
            INTO l_boundary_no, l_leaf_ordinal, l_chunk_schema_name,
                l_chunk_table_name, l_start_values, l_end_values, l_is_final,
                l_claimed_at, l_has_more
            FROM dml_utils_lib.claim_next_migration_boundary(
                         i_run_id => i_run_id,
                         i_partition_wise => l_partition_wise,
                         i_key_kinds => l_key_kinds,
                         i_default_schema_name => l_table_schema_name,
                         i_default_table_name => l_table_name,
                         i_attempt_started_at => i_attempt_started_at) AS claimed;

            IF l_boundary_no IS NULL THEN
                l_no_work := true;
            END IF;
        EXCEPTION
            WHEN OTHERS THEN
                -- A claim failure selected no boundary to record; remember the
                -- error in outer locals so it is re-raised after COMMIT is allowed.
                l_failed := true;
                l_error_sqlstate := SQLSTATE;
                l_error_message := SQLERRM;
                l_error_boundary_no := NULL;
        END;

        IF NOT l_no_work AND NOT l_failed THEN
            -- Re-check the stop signals after acquiring the claim row lock, in a
            -- fresh statement snapshot. A failing worker keeps its claimed row
            -- locked until the error row commits, so any worker that wins the
            -- boundary lock after that commit sees the failure latch here and
            -- releases the claim without executing the chunk; the same closes the
            -- check-then-claim gap for pause, cancel and coordinator loss.
            SELECT run.cancelled_at,
                   run.paused_at,
                   dml_utils_lib.migration_run_attempt_failed(
                           i_run_id => i_run_id,
                           i_attempt_started_at => i_attempt_started_at),
                   dml_utils_lib.migration_run_coordinator_alive(
                           i_run_id => i_run_id,
                           i_coordinator_pid => i_coordinator_pid)
            INTO l_cancelled_at, l_paused_at, l_attempt_failed, l_coordinator_alive
            FROM dml_utils_data.migration_run AS run
            WHERE run.run_id = i_run_id;

            IF NOT FOUND
                OR l_cancelled_at IS NOT NULL
                OR l_paused_at IS NOT NULL
                OR l_attempt_failed
                OR NOT l_coordinator_alive
            THEN
                COMMIT;
                RETURN;
            END IF;

            BEGIN
                -- Re-verify the live leaf when this worker moves to a leaf it has
                -- not processed in this call (dml-aw7.29). The manifest is
                -- immutable; assert_live_leaf_matches_manifest takes ACCESS SHARE
                -- on the leaf for this transaction, protecting the chunk. The
                -- transaction-scoped lock ends at COMMIT, so a partition-wise
                -- blocks worker also re-verifies every chunk of the same leaf: a
                -- heap rewrite or detach between two block chunks would otherwise
                -- leave the remaining ctid boundaries pointing at the wrong heap.
                IF l_partition_wise
                    AND (l_chunk_by = 'blocks'
                        OR l_previous_leaf_ordinal IS NULL
                        OR l_previous_leaf_ordinal IS DISTINCT FROM l_leaf_ordinal)
                THEN
                    SELECT leaf.leaf_schema_name::text,
                           leaf.leaf_name::text,
                           leaf.leaf_oid,
                           leaf.leaf_bound,
                           leaf.relation_filepath
                    INTO l_leaf_schema_name, l_leaf_name, l_leaf_oid,
                        l_leaf_bound, l_leaf_filepath
                    FROM dml_utils_data.migration_run_leaf AS leaf
                    WHERE leaf.run_id = i_run_id
                      AND leaf.leaf_ordinal = l_leaf_ordinal;

                    IF NOT FOUND THEN
                        RAISE EXCEPTION 'partition tree changed for run %: leaf ordinal % is missing from the manifest',
                            i_run_id, l_leaf_ordinal
                            USING ERRCODE = '55000';
                    END IF;

                    PERFORM dml_utils_lib.assert_migration_leaf_key_collations(
                            i_run_id => i_run_id,
                            i_schema_name => l_leaf_schema_name::dml_utils_data.non_null_text,
                            i_table_name => l_leaf_name::dml_utils_data.non_null_text);

                    PERFORM dml_utils_lib.assert_live_leaf_matches_manifest(
                            i_chunk_by => l_chunk_by,
                            i_leaf_schema_name => l_leaf_schema_name,
                            i_leaf_name => l_leaf_name,
                            i_leaf_oid => l_leaf_oid,
                            i_leaf_bound => l_leaf_bound,
                            i_relation_filepath => l_leaf_filepath);
                END IF;

                IF l_chunk_by = 'blocks' THEN
                    l_chunk_sql := dml_utils_lib.render_prepared_block_chunk_sql(
                            i_template => l_block_template,
                            i_schema_name => l_chunk_schema_name,
                            i_table_name => l_chunk_table_name,
                            i_table_alias => l_table_alias,
                            i_start_block => l_start_values[1]::bigint,
                            i_end_block => l_end_values[1]::bigint);
                ELSE
                    l_chunk_sql := dml_utils_lib.render_prepared_chunk_sql(
                            i_template => l_render_prepared.o_template,
                            i_schema_name => l_chunk_schema_name,
                            i_table_name => l_chunk_table_name,
                            i_table_alias => l_table_alias,
                            i_column_names => l_render_prepared.o_column_names,
                            i_key_kinds => l_key_kinds,
                            i_key_collations => l_render_prepared.o_key_collations,
                            i_start_values => l_start_values,
                            i_end_values => l_end_values,
                            i_is_final => l_is_final);
                END IF;

                l_progress_pct := CASE
                                      WHEN l_total_chunks > 0 THEN
                                          least(
                                                  100::bigint,
                                                  (l_completed_chunks * 100) / l_total_chunks
                                          )::integer
                                      ELSE 0
                    END;
                BEGIN
                    PERFORM public.pg_background_report_progress(
                            l_progress_pct,
                            pg_catalog.format('boundary %s', l_boundary_no));
                EXCEPTION
                    -- Best-effort observability: a missing or failing progress
                    -- helper must never fail the chunk. QUERY_CANCELED is not
                    -- caught by OTHERS, so a coordinator/statement cancel still
                    -- propagates as a run-control signal.
                    WHEN OTHERS THEN
                        NULL;
                END;

                EXECUTE l_chunk_sql;
                GET DIAGNOSTICS l_rows_affected = ROW_COUNT;

                PERFORM dml_utils_lib.complete_migration_boundary(
                        i_run_id => i_run_id,
                        i_boundary_no => l_boundary_no::dml_utils_data.non_negative_bigint,
                        i_started_at => l_claimed_at::dml_utils_data.non_null_timestamptz,
                        i_rows_affected => l_rows_affected::dml_utils_data.non_negative_bigint);

                IF l_partition_wise THEN
                    l_previous_leaf_ordinal := l_leaf_ordinal;
                END IF;
            EXCEPTION
                WHEN OTHERS THEN
                    -- The chunk DML rolled back with this subtransaction, while the
                    -- earlier committed claim subtransaction's row lock stays held
                    -- by the outer transaction until this worker records the
                    -- failure/retry state and COMMITs. Remember the details in
                    -- outer locals so failure handling runs after this block, where
                    -- COMMIT is allowed.
                    l_failed := true;
                    l_error_sqlstate := SQLSTATE;
                    l_error_message := SQLERRM;
                    l_error_boundary_no := l_boundary_no;
            END;
        END IF;

        IF l_no_work THEN
            COMMIT;
            RETURN;
        END IF;

        IF l_failed THEN
            IF l_error_boundary_no IS NULL THEN
                -- A failure before a boundary could be selected (for example a
                -- missing manifest entry raised by the claim helper) has no
                -- recordable boundary; surface the original error after
                -- releasing this transaction.
                COMMIT;
                RAISE EXCEPTION '%', l_error_message
                    USING ERRCODE = l_error_sqlstate;
            END IF;

            IF l_error_sqlstate IN ('40001', '40P01', '55P03') THEN
                -- Persist the retry count and global backoff state in this
                -- autonomous worker transaction before sleeping. The helper
                -- returns the new per-boundary attempt number for this attempt.
                l_retry_attempt := dml_utils_lib.record_migration_boundary_retry(
                        i_run_id => i_run_id,
                        i_boundary_no => l_error_boundary_no::dml_utils_data.non_negative_bigint,
                        i_attempt_started_at => i_attempt_started_at,
                        i_retry_backoff_ms => l_retry_backoff_ms::dml_utils_data.non_negative_integer);

                IF l_retry_attempt = 0 THEN
                    -- Another worker completed or the run cancelled the boundary
                    -- while this worker's failed claim rolled back; do not sleep
                    -- or record an error for a boundary that is no longer pending.
                    COMMIT;
                    CONTINUE;
                END IF;

                IF l_retry_attempt <= l_max_retries THEN
                    -- Persist the retry state and release the boundary claim lock
                    -- before sleeping. When the retry budget is exhausted, keep
                    -- the claim lock until record_migration_error commits so a
                    -- zero-backoff peer cannot re-claim and execute the boundary
                    -- in the gap before the failure latch becomes visible.
                    COMMIT;
                    RAISE NOTICE 'retrying boundary % of run % after % (attempt % of %)',
                        l_error_boundary_no, i_run_id, l_error_sqlstate,
                        l_retry_attempt, l_max_retries;

                    l_sleep_remaining_ms := l_retry_backoff_ms;
                    WHILE l_sleep_remaining_ms > 0
                        LOOP
                            l_slice_ms := least(l_sleep_remaining_ms, 100);
                            PERFORM pg_catalog.pg_sleep(
                                    l_slice_ms::double precision / 1000.0);
                            SELECT run.cancelled_at,
                                   run.paused_at,
                                   dml_utils_lib.migration_run_attempt_failed(
                                           i_run_id => i_run_id,
                                           i_attempt_started_at => i_attempt_started_at),
                                   dml_utils_lib.migration_run_coordinator_alive(
                                           i_run_id => i_run_id,
                                           i_coordinator_pid => i_coordinator_pid)
                            INTO l_cancelled_at, l_paused_at, l_attempt_failed,
                                l_coordinator_alive
                            FROM dml_utils_data.migration_run AS run
                            WHERE run.run_id = i_run_id;
                            l_stop_wait := NOT FOUND
                                OR l_cancelled_at IS NOT NULL
                                OR l_paused_at IS NOT NULL
                                OR l_attempt_failed
                                OR NOT l_coordinator_alive;
                            COMMIT;
                            l_sleep_remaining_ms := l_sleep_remaining_ms - l_slice_ms;
                            IF l_stop_wait THEN
                                EXIT;
                            END IF;
                        END LOOP;
                    CONTINUE;
                END IF;
            END IF;

            -- Recording is best effort: a recording failure is reported as a
            -- warning and must not replace the original chunk error. The nested
            -- block keeps COMMIT outside any exception block.
            BEGIN
                PERFORM dml_utils_lib.record_migration_error(
                        i_run_id => i_run_id,
                        i_boundary_no => l_error_boundary_no::dml_utils_data.non_negative_bigint,
                        i_sqlstate => l_error_sqlstate,
                        i_message => l_error_message);
            EXCEPTION
                WHEN OTHERS THEN
                    RAISE WARNING
                        'could not record the failure of run % boundary %: % (%)',
                        i_run_id, l_error_boundary_no, SQLERRM, SQLSTATE;
            END;
            COMMIT;
            -- Re-raise the original failure so pg_background_outcome reports its
            -- SQLSTATE and message, and the committed error row latches the other
            -- workers through migration_run_attempt_failed.
            RAISE EXCEPTION '%', l_error_message
                USING ERRCODE = l_error_sqlstate;
        END IF;

        -- The chunk succeeded and its completion committed; throttle before this
        -- worker claims the next boundary if work remains.
        COMMIT;
        IF l_sleep_ms > 0 AND l_has_more THEN
            l_sleep_remaining_ms := l_sleep_ms;
            WHILE l_sleep_remaining_ms > 0
                LOOP
                    l_slice_ms := least(l_sleep_remaining_ms, 100);
                    PERFORM pg_catalog.pg_sleep(l_slice_ms::double precision / 1000.0);
                    SELECT run.cancelled_at,
                           run.paused_at,
                           dml_utils_lib.migration_run_attempt_failed(
                                   i_run_id => i_run_id,
                                   i_attempt_started_at => i_attempt_started_at),
                           dml_utils_lib.migration_run_coordinator_alive(
                                   i_run_id => i_run_id,
                                   i_coordinator_pid => i_coordinator_pid)
                    INTO l_cancelled_at, l_paused_at, l_attempt_failed,
                        l_coordinator_alive
                    FROM dml_utils_data.migration_run AS run
                    WHERE run.run_id = i_run_id;
                    l_stop_wait := NOT FOUND
                        OR l_cancelled_at IS NOT NULL
                        OR l_paused_at IS NOT NULL
                        OR l_attempt_failed
                        OR NOT l_coordinator_alive;
                    COMMIT;
                    l_sleep_remaining_ms := l_sleep_remaining_ms - l_slice_ms;
                    IF l_stop_wait THEN
                        EXIT;
                    END IF;
                END LOOP;
        END IF;
    END LOOP;
END;
$$;

COMMENT ON PROCEDURE dml_utils_lib.run_migration_worker IS
    'The long-lived worker body run once per thread by the coordinator: reads the '
        'stored run settings, loops claiming and executing one chunk per '
        'transaction (claim_next_migration_boundary, render, execute, '
        'complete_migration_boundary, COMMIT), reports progress, throttles, and '
        'owns the retry loop with the persisted attempt-scoped per-boundary retry '
        'counter/backoff and failure recording. Sets the session synchronous_commit '
        'from the run''s stored synchronous_commit (on for true, off for false). '
        'Exits normally when the run is '
        'cancelled, paused, latched by an attempt error, the coordinator '
        'processing lock is gone, or no eligible boundary remains. Requires READ '
        'COMMITTED; relies on the launching session setting statement_timeout=0 '
        '(ADR 0007); lock_timeout remains inherited. A partition-wise worker '
        're-verifies the live leaf when it moves to a new leaf and on every '
        'partition-wise blocks chunk. SECURITY INVOKER so the chunk SQL runs with '
        'the caller''s privileges.';
