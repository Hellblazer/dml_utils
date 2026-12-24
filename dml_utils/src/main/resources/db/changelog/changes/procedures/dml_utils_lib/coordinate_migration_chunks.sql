CREATE OR REPLACE PROCEDURE dml_utils_lib.coordinate_migration_chunks(
    i_sql_text dml_utils_data.non_null_text,
    i_driving_table_schema_name dml_utils_data.non_null_text,
    i_driving_table_name dml_utils_data.non_null_text,
    i_label dml_utils_data.non_null_text,
    i_chunk_size dml_utils_data.positive_integer,
    i_threads dml_utils_data.positive_integer,
    i_driving_table_alias dml_utils_data.non_null_text,
    i_chunk_by dml_utils_data.chunking_strategy,
    i_poll_timeout_ms dml_utils_data.positive_integer,
    i_sleep_ms dml_utils_data.non_negative_integer,
    i_boundary_key_index name,
    i_partition_wise dml_utils_data.non_null_boolean,
    i_max_retries dml_utils_data.non_negative_integer,
    i_retry_backoff_ms dml_utils_data.non_negative_integer,
    i_synchronous_commit dml_utils_data.non_null_boolean
)
    LANGUAGE plpgsql
    SECURITY INVOKER
AS
$$
DECLARE
    l_partition_wise         boolean;
    l_run_id                 bigint;
    l_already_completed      boolean;
    l_effective_threads      integer;
    l_attempt_started_at     timestamptz;
    l_pending_count          bigint;
    l_launch_target          integer;
    l_worker_no              integer;
    l_launch_failed          boolean;
    l_launch_error_sqlstate  text;
    l_launch_error_message   text;
    l_in_flight              public.pg_background_handle[] := ARRAY []::public.pg_background_handle[];
    l_handle                 public.pg_background_handle;
    l_candidate              public.pg_background_handle;
    l_worker_index           integer;
    l_outcome                record;
    l_cancelled_at           timestamptz;
    l_paused_at              timestamptz;
    l_last_state_check       timestamptz;
    l_poll_deadline          timestamptz;
    l_poll_backoff_ms        integer;
    l_poll_remaining_ms      integer;
    l_pids                   integer[];
    l_cookies                bigint[];
    l_failed_boundary_no     bigint;
    l_failed_sqlstate        text;
    l_failed_message         text;
    l_first_pending_boundary bigint;
    l_worker_error_sqlstate  text;
    l_worker_error_message   text;
    l_calculation_lock_key   bigint;
    l_calculation_lock_held  boolean                       := false;
    l_calculation_started    boolean                       := false;
    l_calculated_at          timestamptz;
    l_phase                  text                          := 'launch';
BEGIN
    -- Commit before doing any work, like the public entry points. This rejects a
    -- direct CALL from inside an explicit transaction block or a function with
    -- 2D000 before any run is resolved/created and before the session-level
    -- processing lock can be acquired (which transaction abort would not undo).
    COMMIT;

    -- The coordinator observes workers' autonomous commits and polls the run row
    -- for pause/cancel, which needs a fresh snapshot per statement. It runs after
    -- this COMMIT, so it also rejects a session whose default isolation is
    -- stricter.
    PERFORM dml_utils_lib.assert_read_committed();

    -- Validate the template up front so a bad call fails before any run or
    -- worker exists.
    PERFORM dml_utils_lib.assert_chunking_template(i_sql_text => i_sql_text);

    -- Resolve or create the run and the effective inputs (stored values for a
    -- resumed run, the call's inputs for a new one); a new run's boundaries are
    -- populated in a pg_background worker so they commit autonomously. The
    -- workers read the stored run settings themselves.
    SELECT r.o_run_id,
           r.o_already_completed,
           r.o_effective_threads,
           r.o_partition_wise
    INTO l_run_id, l_already_completed, l_effective_threads, l_partition_wise
    FROM dml_utils_lib.resolve_migration_run(
                 i_sql_text => i_sql_text,
                 i_driving_table_schema_name => i_driving_table_schema_name,
                 i_driving_table_name => i_driving_table_name,
                 i_label => i_label,
                 i_chunk_size => i_chunk_size,
                 i_threads => i_threads,
                 i_driving_table_alias => i_driving_table_alias,
                 i_chunk_by => i_chunk_by,
                 i_sleep_ms => i_sleep_ms,
                 i_boundary_key_index => i_boundary_key_index,
                 i_partition_wise => i_partition_wise,
                 i_max_retries => i_max_retries,
                 i_retry_backoff_ms => i_retry_backoff_ms,
                 i_synchronous_commit => i_synchronous_commit) AS r;

    IF l_already_completed THEN
        RETURN;
    END IF;

    -- A cancelled run is terminal; a paused run is resumable but must not be
    -- auto-resumed. Completion wins when every chunk is already done. The
    -- resolver rejects a run that is already cancelled; this re-read covers a
    -- cancellation that commits between resolve and here, and fails closed
    -- rather than returning a successful no-op.
    SELECT r.cancelled_at, r.paused_at
    INTO l_cancelled_at, l_paused_at
    FROM dml_utils_data.migration_run AS r
    WHERE r.run_id = l_run_id;

    IF l_cancelled_at IS NOT NULL THEN
        RAISE EXCEPTION
            'migration run % for label % is cancelled; archive it with dml_utils.archive_migration_run and create a new run',
            l_run_id, i_label
            USING ERRCODE = '55000';
    END IF;

    IF l_paused_at IS NOT NULL THEN
        -- complete_migration_run requires the boundaries to be calculated; do not
        -- turn an uncalculated partition-wise run into a zero-chunk completion.
        IF EXISTS (SELECT 1
                   FROM dml_utils_data.migration_run AS r
                   WHERE r.run_id = l_run_id
                     AND r.boundaries_calculated_at IS NOT NULL)
        THEN
            PERFORM dml_utils_lib.complete_migration_run(i_run_id => l_run_id);
        END IF;

        IF EXISTS (SELECT 1
                   FROM dml_utils_data.migration_run AS r
                   WHERE r.run_id = l_run_id
                     AND r.completed_at IS NOT NULL)
        THEN
            RETURN;
        END IF;

        RAISE NOTICE 'run for label % is paused; resume it with dml_utils.resume_migration_run', i_label;
        RETURN;
    END IF;

    -- One coordinator per run: reject a concurrent coordinator with 55006 before
    -- any worker starts. The lock is session-level and survives the internal
    -- COMMITs below. l_attempt_started_at identifies the committed error rows
    -- that belong to this processing attempt; the workers are launched only after
    -- this transaction commits. A partition-wise run enters the calculate phase
    -- first: one leaf is calculated per loop pass, each followed by the loop's
    -- COMMIT, so the coordinator's xmin horizon is renewed between leaves instead
    -- of being held across the whole tree.
    PERFORM dml_utils_lib.acquire_migration_run_processing_lock(i_run_id => l_run_id);
    -- The lock was acquired above; anything that fails before the loop's guarded
    -- transaction must release it before propagating, or the session-level lock
    -- would stay held for the life of the session.
    BEGIN
        -- Existing runs created before the sharded progress protocol have no
        -- baseline shard; backfill one from completed boundaries before workers
        -- launch. Runs under the protocol already have it, so check the baseline
        -- here and avoid calling the reconciliation routine at all on the common
        -- path (the routine is large and a fresh coordinator session would pay to
        -- compile it on every run).
        IF NOT EXISTS (SELECT 1
                       FROM dml_utils_data.migration_run_worker_progress AS progress
                       WHERE progress.run_id = l_run_id
                         AND progress.worker_pid = 0)
        THEN
            PERFORM dml_utils_lib.reconcile_migration_run_progress(i_run_id => l_run_id);
        END IF;
        l_attempt_started_at := pg_catalog.clock_timestamp();
        IF l_partition_wise THEN
            l_calculation_lock_key := dml_utils_lib.migration_run_calculation_lock_key(
                    i_run_id => l_run_id);
            l_phase := 'calculate';
        ELSE
            l_phase := 'launch';
        END IF;
    EXCEPTION
        WHEN query_canceled OR OTHERS THEN
            PERFORM dml_utils_lib.release_migration_run_processing_lock(
                    i_run_id => l_run_id);
            RAISE;
    END;
    COMMIT;

    -- One pass per loop iteration; the COMMIT after the block renews the
    -- coordinator's transaction boundary and is the only place a pass ends. The
    -- block's exception handler drains/cancels the in-flight workers and releases
    -- the processing lock before re-raising, so neither workers nor the lock leak
    -- on an unexpected error (including query cancellation).
    LOOP
        BEGIN
            CASE l_phase
                WHEN 'calculate' THEN -- One leaf per pass: the COMMIT after this block renews the
                -- coordinator's transaction boundary between leaves, while
                -- each leaf still commits in its own worker transaction.
                    SELECT r.cancelled_at, r.paused_at, r.boundaries_calculated_at
                    INTO l_cancelled_at, l_paused_at, l_calculated_at
                    FROM dml_utils_data.migration_run AS r
                    WHERE r.run_id = l_run_id;

                    IF NOT FOUND THEN
                        RAISE EXCEPTION 'migration run % does not exist', l_run_id
                            USING ERRCODE = 'P0002';
                    END IF;

                    IF l_cancelled_at IS NOT NULL THEN
                        IF l_calculation_lock_held THEN
                            PERFORM pg_catalog.pg_advisory_unlock(l_calculation_lock_key);
                            l_calculation_lock_held := false;
                        END IF;
                        l_phase := 'cancel';
                    ELSIF l_calculated_at IS NOT NULL THEN
                        -- Calculation is finalized; release the calculation lock
                        -- and either honor a pause that raced with finalization or
                        -- verify the tree before processing.
                        IF l_calculation_lock_held THEN
                            PERFORM pg_catalog.pg_advisory_unlock(l_calculation_lock_key);
                            l_calculation_lock_held := false;
                        END IF;
                        IF l_paused_at IS NOT NULL THEN
                            PERFORM dml_utils_lib.complete_migration_run(i_run_id => l_run_id);
                            IF NOT EXISTS (SELECT 1
                                           FROM dml_utils_data.migration_run AS r
                                           WHERE r.run_id = l_run_id
                                             AND r.completed_at IS NOT NULL)
                            THEN
                                RAISE NOTICE
                                    'run for label % is paused; resume it with dml_utils.resume_migration_run',
                                    i_label;
                            END IF;
                            l_phase := 'done';
                        ELSE
                            PERFORM dml_utils_lib.assert_migration_tree_unchanged(
                                    i_run_id => l_run_id);
                            l_phase := 'launch';
                        END IF;
                    ELSIF l_paused_at IS NOT NULL
                        AND EXISTS (SELECT 1
                                    FROM dml_utils_data.migration_run_leaf AS leaf
                                    WHERE leaf.run_id = l_run_id
                                      AND leaf.state <> 'calculated')
                    THEN
                        IF l_calculation_lock_held THEN
                            PERFORM pg_catalog.pg_advisory_unlock(l_calculation_lock_key);
                            l_calculation_lock_held := false;
                        END IF;
                        RAISE NOTICE
                            'run for label % was paused during boundary calculation; resume it with dml_utils.resume_migration_run',
                            i_label;
                        l_phase := 'done';
                    ELSE
                        IF NOT l_calculation_started THEN
                            -- Serialize calculation with any direct caller and
                            -- hold the session lock across the committed passes.
                            IF pg_catalog.pg_try_advisory_lock(l_calculation_lock_key) IS NOT TRUE
                            THEN
                                RAISE EXCEPTION
                                    'boundary calculation for run % is already in progress',
                                    l_run_id
                                    USING ERRCODE = '55000';
                            END IF;
                            l_calculation_lock_held := true;
                            PERFORM dml_utils_lib.assert_migration_tree_unchanged(
                                    i_run_id => l_run_id);
                            l_calculation_started := true;
                        END IF;

                        IF EXISTS (SELECT 1
                                   FROM dml_utils_data.migration_run_leaf AS leaf
                                   WHERE leaf.run_id = l_run_id
                                     AND leaf.state <> 'calculated')
                        THEN
                            PERFORM dml_utils_lib.calculate_next_leaf_in_worker(
                                    i_run_id => l_run_id);
                        ELSE
                            PERFORM dml_utils_lib.finalize_calculated_run(
                                    i_run_id => l_run_id);
                        END IF;
                        l_phase := 'calculate';
                    END IF;

                WHEN 'launch' THEN -- Launch min(threads, pending) long-lived workers. Count the
                -- pending chunk-start boundaries (boundaries with a following
                -- boundary), excluding completed and cancelled ones.
                    SELECT count(*)
                    INTO l_pending_count
                    FROM dml_utils_data.migration_boundary AS b
                             JOIN dml_utils_data.migration_boundary AS next
                                  ON next.run_id = b.run_id
                                      AND next.boundary_no = b.boundary_no + 1
                    WHERE b.run_id = l_run_id
                      AND b.completed_at IS NULL
                      AND b.cancelled_at IS NULL;

                    l_launch_target := CASE
                                           WHEN l_pending_count < l_effective_threads
                                               THEN l_pending_count::integer
                                           ELSE l_effective_threads
                        END;

                    l_launch_failed := false;
                    l_launch_error_sqlstate := NULL;
                    l_launch_error_message := NULL;

                    IF l_launch_target > 0 THEN
                        -- pg_background workers inherit the launcher's GUCs at
                        -- launch. Pin statement_timeout locally around the launches
                        -- so a role/database statement_timeout does not cover the
                        -- worker's single top-level CALL; COMMIT after this pass
                        -- restores the coordinator's setting (ADR 0007). lock_timeout
                        -- remains inherited.
                        PERFORM pg_catalog.set_config('statement_timeout', '0', true);

                        l_worker_no := 1;
                        WHILE l_worker_no <= l_launch_target AND NOT l_launch_failed
                            LOOP
                                BEGIN
                                    l_handle := public.pg_background_launch(
                                            pg_catalog.format(
                                                    'CALL dml_utils_lib.run_migration_worker('
                                                        'i_run_id => %s, '
                                                        'i_coordinator_pid => %s, '
                                                        'i_attempt_started_at => %L::timestamptz, '
                                                        'i_worker_no => %s)',
                                                    l_run_id,
                                                    pg_catalog.pg_backend_pid(),
                                                    l_attempt_started_at,
                                                    l_worker_no),
                                            0,
                                            pg_catalog.format(
                                                    'run %s worker %s',
                                                    l_run_id, l_worker_no));
                                    l_in_flight := l_in_flight || l_handle;
                                    l_worker_no := l_worker_no + 1;
                                EXCEPTION
                                    WHEN OTHERS THEN
                                        -- A worker-slot shortage is not fatal when
                                        -- at least one worker started; remember the
                                        -- original launch error and continue with
                                        -- the launched pool.
                                        l_launch_failed := true;
                                        l_launch_error_sqlstate := SQLSTATE;
                                        l_launch_error_message := SQLERRM;
                                END;
                            END LOOP;
                    END IF;

                    IF l_launch_failed THEN
                        IF pg_catalog.cardinality(l_in_flight) = 0 THEN
                            RAISE EXCEPTION 'could not launch a migration worker for run %: %',
                                l_run_id, l_launch_error_message
                                USING ERRCODE = l_launch_error_sqlstate;
                        ELSE
                            RAISE WARNING
                                'run % launched only % of % requested workers: % (%)',
                                l_run_id, pg_catalog.cardinality(l_in_flight),
                                l_launch_target, l_launch_error_message,
                                l_launch_error_sqlstate;
                        END IF;
                    END IF;

                    IF pg_catalog.cardinality(l_in_flight) = 0 THEN
                        l_phase := 'finish';
                    ELSE
                        l_phase := 'supervise';
                    END IF;

                WHEN 'supervise' THEN -- Re-check cancellation/pause at most every 100 ms when a
                -- wait returns; a longer i_poll_timeout_ms can delay this check by
                -- up to that timeout. On cancel go to the cancel step; a pause stops new
                -- claims in the workers themselves and is handled once the
                -- in-flight workers have drained.
                    IF l_last_state_check IS NULL
                        OR pg_catalog.clock_timestamp() - l_last_state_check
                           >= interval '100 milliseconds'
                    THEN
                        SELECT r.cancelled_at, r.paused_at
                        INTO l_cancelled_at, l_paused_at
                        FROM dml_utils_data.migration_run AS r
                        WHERE r.run_id = l_run_id;
                        l_last_state_check := pg_catalog.clock_timestamp();
                    END IF;

                    IF l_cancelled_at IS NOT NULL THEN
                        l_phase := 'cancel';
                    ELSIF pg_catalog.cardinality(l_in_flight) = 0 THEN
                        l_phase := 'finish';
                    ELSE
                        -- wait_any swallowed errors for detached PIDs and stale
                        -- cookies. Check every handle on every sweep before settling
                        -- the first completion so a busy sibling cannot hide a lost
                        -- worker. Wait up to i_poll_timeout_ms for an outcome,
                        -- sleeping with adaptive backoff (50 ms doubling to 500 ms)
                        -- between empty sweeps, then let this pass COMMIT and re-check
                        -- run state. Wait errors reach the existing handler to clean
                        -- up the in-flight set and re-raise.
                        l_poll_deadline := pg_catalog.clock_timestamp()
                            + pg_catalog.make_interval(
                                    secs => i_poll_timeout_ms / 1000.0);
                        l_poll_backoff_ms := 50;
                        LOOP
                            l_handle := NULL;
                            FOREACH l_candidate IN ARRAY l_in_flight
                                LOOP
                                    IF public.pg_background_wait(
                                            l_candidate.pid, l_candidate.cookie, 1)
                                    THEN
                                        IF l_handle IS NULL THEN
                                            l_handle := l_candidate;
                                        END IF;
                                    END IF;
                                END LOOP;

                            EXIT WHEN l_handle IS NOT NULL
                                OR pg_catalog.clock_timestamp() >= l_poll_deadline;

                            l_poll_remaining_ms := pg_catalog.ceil(
                                    pg_catalog.date_part(
                                            'epoch',
                                            l_poll_deadline - pg_catalog.clock_timestamp())
                                        * 1000)::integer;
                            PERFORM pg_catalog.pg_sleep(
                                    LEAST(l_poll_backoff_ms, l_poll_remaining_ms) / 1000.0);
                            l_poll_backoff_ms := LEAST(l_poll_backoff_ms * 2, 500);
                        END LOOP;

                        IF l_handle IS NOT NULL THEN
                            l_worker_index := pg_catalog.array_position(l_in_flight, l_handle);
                            IF l_worker_index IS NULL THEN
                                RAISE EXCEPTION
                                    'finished worker % is not in the in-flight set', l_handle
                                    USING ERRCODE = '55000';
                            END IF;

                            -- Reap the outcome and result metadata before detaching
                            -- and dropping the handle. A success needs both
                            -- completed = true and a non-NULL finished_at; a worker
                            -- that died without an outcome (for example a
                            -- transaction_timeout FATAL) otherwise looks completed
                            -- and error-free (dml-aw7.4).
                            SELECT outcome.completed,
                                   outcome.has_error,
                                   outcome.sqlstate,
                                   outcome.error_message,
                                   info.finished_at
                            INTO l_outcome
                            FROM public.pg_background_outcome(
                                         l_handle.pid, l_handle.cookie) AS outcome,
                                 public.pg_background_result_info(
                                         l_handle.pid, l_handle.cookie) AS info;

                            PERFORM public.pg_background_detach(
                                    l_handle.pid, l_handle.cookie);
                            l_in_flight := l_in_flight[1:l_worker_index - 1]
                                || l_in_flight[l_worker_index + 1:];

                            IF NOT COALESCE(l_outcome.has_error, false)
                                AND NOT (COALESCE(l_outcome.completed, false)
                                    AND l_outcome.finished_at IS NOT NULL)
                            THEN
                                -- Neither a clean completion nor a reported error:
                                -- record a synthetic failure against the run's first
                                -- pending boundary so the failure latch and the
                                -- coordinator both see it.
                                SELECT b.boundary_no
                                INTO l_first_pending_boundary
                                FROM dml_utils_data.migration_boundary AS b
                                         JOIN dml_utils_data.migration_boundary AS next
                                              ON next.run_id = b.run_id
                                                  AND next.boundary_no = b.boundary_no + 1
                                WHERE b.run_id = l_run_id
                                  AND b.completed_at IS NULL
                                  AND b.cancelled_at IS NULL
                                ORDER BY b.boundary_no
                                LIMIT 1;

                                IF l_first_pending_boundary IS NULL THEN
                                    RAISE WARNING
                                        'worker ended without an outcome for run %, but no pending boundary exists',
                                        l_run_id;
                                ELSE
                                    PERFORM dml_utils_lib.record_migration_worker_failure(
                                            i_run_id => l_run_id,
                                            i_boundary_no => l_first_pending_boundary,
                                            i_sqlstate => 'XX000',
                                            i_error_message => 'worker ended without an outcome');
                                END IF;

                                IF l_worker_error_sqlstate IS NULL THEN
                                    l_worker_error_sqlstate := 'XX000';
                                    l_worker_error_message := 'worker ended without an outcome';
                                END IF;
                            ELSIF COALESCE(l_outcome.has_error, false) THEN
                                -- The worker normally records its own failure before
                                -- raising. Remember the first outcome error as a
                                -- fallback for the case where recording itself failed
                                -- and therefore left no migration_error row. If the
                                -- attempt has no committed error row at all (for
                                -- example a worker backend terminated mid-chunk, whose
                                -- query-canceled error bypassed the worker handler),
                                -- record the outcome against the first pending boundary
                                -- so the failure is durable and the CALL still fails.
                                IF l_worker_error_sqlstate IS NULL THEN
                                    l_worker_error_sqlstate := COALESCE(
                                            l_outcome.sqlstate, 'XX000');
                                    l_worker_error_message := COALESCE(
                                            l_outcome.error_message, 'worker failed');
                                END IF;

                                IF NOT dml_utils_lib.migration_run_attempt_failed(
                                        i_run_id => l_run_id,
                                        i_attempt_started_at => l_attempt_started_at)
                                THEN
                                    SELECT b.boundary_no
                                    INTO l_first_pending_boundary
                                    FROM dml_utils_data.migration_boundary AS b
                                             JOIN dml_utils_data.migration_boundary AS next
                                                  ON next.run_id = b.run_id
                                                      AND next.boundary_no = b.boundary_no + 1
                                    WHERE b.run_id = l_run_id
                                      AND b.completed_at IS NULL
                                      AND b.cancelled_at IS NULL
                                    ORDER BY b.boundary_no
                                    LIMIT 1;

                                    IF l_first_pending_boundary IS NOT NULL THEN
                                        PERFORM dml_utils_lib.record_migration_worker_failure(
                                                i_run_id => l_run_id,
                                                i_boundary_no => l_first_pending_boundary,
                                                i_sqlstate => l_worker_error_sqlstate,
                                                i_error_message => l_worker_error_message);
                                    END IF;
                                END IF;
                            END IF;
                        END IF;
                    END IF;

                WHEN 'finish' THEN -- No worker remains in flight. Completion is checked in the
                -- same priority as the previous coordinator: failure first,
                -- then pause (which may complete a finished run), then normal
                -- completion. A still-cancelled run goes to the cancel step.
                    SELECT r.cancelled_at, r.paused_at
                    INTO l_cancelled_at, l_paused_at
                    FROM dml_utils_data.migration_run AS r
                    WHERE r.run_id = l_run_id;

                    IF l_cancelled_at IS NOT NULL THEN
                        l_phase := 'cancel';
                    ELSIF dml_utils_lib.migration_run_attempt_failed(
                            i_run_id => l_run_id,
                            i_attempt_started_at => l_attempt_started_at)
                    THEN
                        SELECT err.o_boundary_no,
                               err.o_sqlstate,
                               err.o_message
                        INTO l_failed_boundary_no, l_failed_sqlstate, l_failed_message
                        FROM dml_utils_lib.first_migration_attempt_error(
                                     i_run_id => l_run_id,
                                     i_attempt_started_at => l_attempt_started_at) AS err;

                        RAISE EXCEPTION 'chunk % for run % failed: %',
                            l_failed_boundary_no, l_run_id, l_failed_message
                            USING ERRCODE = COALESCE(l_failed_sqlstate, 'P0001');
                    ELSIF l_worker_error_sqlstate IS NOT NULL THEN
                        -- A worker outcome reported an error whose recording could
                        -- not be persisted (or there was no pending boundary to
                        -- attach it to); fail with the remembered outcome rather
                        -- than completing the run or falling through to the
                        -- pending-boundaries bug check.
                        SELECT b.boundary_no
                        INTO l_first_pending_boundary
                        FROM dml_utils_data.migration_boundary AS b
                                 JOIN dml_utils_data.migration_boundary AS next
                                      ON next.run_id = b.run_id
                                          AND next.boundary_no = b.boundary_no + 1
                        WHERE b.run_id = l_run_id
                          AND b.completed_at IS NULL
                          AND b.cancelled_at IS NULL
                        ORDER BY b.boundary_no
                        LIMIT 1;

                        RAISE EXCEPTION 'chunk % for run % failed: %',
                            COALESCE(l_first_pending_boundary, 0), l_run_id,
                            COALESCE(l_worker_error_message, 'worker failed')
                            USING ERRCODE = COALESCE(
                                    l_worker_error_sqlstate, 'P0001');
                    ELSIF l_paused_at IS NOT NULL THEN
                        PERFORM dml_utils_lib.complete_migration_run(i_run_id => l_run_id);
                        IF NOT EXISTS (SELECT 1
                                       FROM dml_utils_data.migration_run AS r
                                       WHERE r.run_id = l_run_id
                                         AND r.completed_at IS NOT NULL)
                        THEN
                            RAISE NOTICE
                                'migration run % for label % is paused; resume it with dml_utils.resume_migration_run',
                                l_run_id, i_label;
                        END IF;
                        l_phase := 'done';
                    ELSIF EXISTS (SELECT 1
                                  FROM dml_utils_data.migration_boundary AS b
                                           JOIN dml_utils_data.migration_boundary AS next
                                                ON next.run_id = b.run_id
                                                    AND next.boundary_no = b.boundary_no + 1
                                  WHERE b.run_id = l_run_id
                                    AND b.completed_at IS NULL
                                    AND b.cancelled_at IS NULL)
                    THEN
                        -- This can happen when a pause is cleared by a concurrent
                        -- resume after the workers observed it and exited but before
                        -- this pass re-read the flag. Leave the run active and
                        -- resumable rather than failing a resumable run with 55000.
                        RAISE NOTICE
                            'migration run % for label % has pending boundaries but no worker is processing them; call run_migration_chunks again to resume',
                            l_run_id, i_label;
                        l_phase := 'done';
                    ELSE
                        PERFORM dml_utils_lib.complete_migration_run(i_run_id => l_run_id);
                        l_phase := 'done';
                    END IF;

                WHEN 'cancel' THEN -- Stop the in-flight workers, detach their handles, and record
                -- the cancellation on the run and every uncompleted boundary in
                -- an autonomous worker so the marks survive a caller rollback.
                    l_pids := ARRAY(SELECT (h).pid
                                    FROM pg_catalog.unnest(l_in_flight) AS h);
                    l_cookies := ARRAY(SELECT (h).cookie
                                       FROM pg_catalog.unnest(l_in_flight) AS h);
                    PERFORM dml_utils_lib.stop_migration_workers(
                            i_pids => l_pids,
                            i_cookies => l_cookies,
                            i_cancel => true,
                            i_wait_ms => 5000);
                    l_in_flight := ARRAY []::public.pg_background_handle[];

                    -- stop_migration_workers reports timeout/failure as WARNINGs
                    -- and detaches handles; verify no worker backend survived
                    -- before reporting the cancel as complete.
                    IF EXISTS (SELECT 1
                               FROM pg_catalog.pg_stat_activity AS activity
                               WHERE activity.pid = ANY (l_pids))
                    THEN
                        RAISE EXCEPTION 'worker(s) for migration run % did not stop after cancellation',
                            l_run_id
                            USING ERRCODE = '55000';
                    END IF;

                    PERFORM dml_utils_lib.mark_migration_run_cancelled_in_worker(
                            i_run_id => l_run_id);
                    IF NOT EXISTS (SELECT 1
                                   FROM dml_utils_data.migration_run AS run
                                   WHERE run.run_id = l_run_id
                                     AND (run.cancelled_at IS NOT NULL
                                       OR run.completed_at IS NOT NULL))
                    THEN
                        RAISE EXCEPTION 'migration run % was not marked cancelled',
                            l_run_id
                            USING ERRCODE = '55000';
                    END IF;

                    RAISE NOTICE 'migration run % for label % cancelled', l_run_id, i_label;
                    l_phase := 'done';

                ELSE RAISE EXCEPTION 'unknown coordinator phase %', l_phase
                    USING ERRCODE = '55000';
                END CASE;
        EXCEPTION
            WHEN query_canceled OR OTHERS THEN
                -- QUERY_CANCELED is not caught by WHEN OTHERS, so name it
                -- explicitly. A cancelled coordinator or unexpected error must
                -- cancel/detach the in-flight workers and release the processing
                -- and calculation locks before re-raising so no worker or lock
                -- leaks (dml-aw7.2).
                l_pids := ARRAY(SELECT (h).pid
                                FROM pg_catalog.unnest(l_in_flight) AS h);
                l_cookies := ARRAY(SELECT (h).cookie
                                   FROM pg_catalog.unnest(l_in_flight) AS h);
                PERFORM dml_utils_lib.stop_migration_workers(
                        i_pids => l_pids,
                        i_cookies => l_cookies,
                        i_cancel => true,
                        i_wait_ms => 5000);
                IF l_calculation_lock_held THEN
                    PERFORM pg_catalog.pg_advisory_unlock(l_calculation_lock_key);
                    l_calculation_lock_held := false;
                END IF;
                PERFORM dml_utils_lib.release_migration_run_processing_lock(
                        i_run_id => l_run_id);
                RAISE;
        END;

        -- The coordinator's session holds no snapshot across passes, so its
        -- xmin is renewed at every pass: this is what lets VACUUM reclaim the
        -- rows of every chunk that has already committed while the run is still
        -- going.
        COMMIT;
        EXIT WHEN l_phase = 'done';
    END LOOP;

    -- Normal return releases the session processing lock (and any calculation
    -- lock that was not already released when calculation finished); a worker or
    -- run failure has already released them in the exception handler above.
    -- Best-effort cleanup must not leak the processing lock if an unlock fails.
    BEGIN
        IF l_calculation_lock_held THEN
            PERFORM pg_catalog.pg_advisory_unlock(l_calculation_lock_key);
            l_calculation_lock_held := false;
        END IF;
    EXCEPTION
        WHEN query_canceled OR OTHERS THEN
            NULL;
    END;
    PERFORM dml_utils_lib.release_migration_run_processing_lock(i_run_id => l_run_id);
END;
$$;

COMMENT ON PROCEDURE dml_utils_lib.coordinate_migration_chunks IS
    'The supervisor behind dml_utils.run_migration_chunks and '
        'dml_utils.run_function_over_table: resolves or resumes the run (stored '
        'synchronous_commit wins on resume), takes '
        'the per-run session processing lock, records the attempt timestamp, '
        'calculates a partition-wise run one leaf per COMMITted calculate pass '
        'under a session calculation lock (released on every exit), '
        'launches min(threads, pending) long-lived run_migration_worker workers '
        '(setting statement_timeout = 0 transaction-locally for the launches so '
        'workers inherit it), waits for their outcomes with '
        'bounded per-handle waits using i_poll_timeout_ms, and completes the run. '
        'An unknown worker outcome (neither completed with finished_at nor '
        'errored) is recorded as a synthetic XX000 failure. It COMMITs after '
        'every loop pass, so it must be CALLed at top level, outside a '
        'transaction block and not from a function, and its session never holds '
        'one snapshot across chunks or leaves. QUERY_CANCELED and unexpected '
        'errors cancel and detach the in-flight workers and release the processing '
        'and calculation locks before re-raising. Requires READ COMMITTED '
        '(assert_read_committed raises 0A000 otherwise).';
