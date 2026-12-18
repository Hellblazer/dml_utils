CREATE OR REPLACE PROCEDURE dml_utils.run_migration_chunks(
    i_sql_text dml_utils_data.non_null_text,
    i_driving_table_schema_name dml_utils_data.non_null_text,
    i_driving_table_name dml_utils_data.non_null_text,
    i_label dml_utils_data.non_null_text,
    i_chunk_size dml_utils_data.positive_integer DEFAULT 1000,
    i_threads dml_utils_data.positive_integer DEFAULT 1,
    i_driving_table_alias dml_utils_data.non_null_text DEFAULT 't',
    i_chunk_by dml_utils_data.chunking_strategy DEFAULT 'primary_key',
    -- How long pg_background_wait_any waits for a worker outcome before this
    -- supervisor returns to re-check run state. 1ms notices worker completion
    -- promptly; a caller whose chunks run in non-trivial time can raise it to cut
    -- coordinator CPU, at the cost of added detection latency. positive_integer,
    -- so 0 is rejected: pg_background_wait_any treats a non-positive timeout as
    -- "block forever", which would stop this coordinator re-checking its state.
    i_poll_timeout_ms dml_utils_data.positive_integer DEFAULT 1,
    -- Milliseconds a worker sleeps after each successfully completed chunk while
    -- more pending work remains. Seeds a new run; a resumed run uses its stored
    -- value. 0 disables the delay.
    i_sleep_ms dml_utils_data.non_negative_integer DEFAULT 0,
    -- The unique index whose order an ordered_key run uses. Required for
    -- ordered_key; rejected for a new run of the other strategies and ignored
    -- with a notice when resuming an existing run.
    i_boundary_key_index name DEFAULT NULL,
    -- When true, the driving table is a declarative partitioned parent: the run
    -- and its leaf manifest are created first, each leaf's boundaries are
    -- calculated in its own worker/transaction, and every chunk is rendered
    -- against its leaf.
    i_partition_wise dml_utils_data.non_null_boolean DEFAULT FALSE,
    -- Retries after the first attempt for a transient chunk failure; 0 disables.
    i_max_retries dml_utils_data.non_negative_integer DEFAULT 3,
    -- Milliseconds between transient-retry attempts; 0 retries immediately.
    i_retry_backoff_ms dml_utils_data.non_negative_integer DEFAULT 1000,
    -- Whether chunk transactions commit durably (true, default) or with
    -- synchronous_commit = off (false; recently committed chunks can be lost
    -- whole on a crash and redone on resume).
    i_synchronous_commit dml_utils_data.non_null_boolean DEFAULT TRUE
)
    LANGUAGE plpgsql
    SECURITY INVOKER
AS
$$
BEGIN
    -- A procedure that COMMITs cannot run in a transaction block or be called from
    -- a function; PostgreSQL then fails this statement with 2D000
    -- (invalid_transaction_termination). Take that failure here, before the run
    -- exists, so a misplaced CALL changes nothing. At top level this COMMIT ends
    -- an empty transaction and is harmless.
    COMMIT;

    -- Fail with a clear precondition error on a server without the required
    -- pg_background extension before the coordinator body, which declares its
    -- handle types, is compiled on first CALL.
    PERFORM dml_utils_lib.assert_pg_background_available();

    CALL dml_utils_lib.coordinate_migration_chunks(
            i_sql_text => i_sql_text,
            i_driving_table_schema_name => i_driving_table_schema_name,
            i_driving_table_name => i_driving_table_name,
            i_label => i_label,
            i_chunk_size => i_chunk_size,
            i_threads => i_threads,
            i_driving_table_alias => i_driving_table_alias,
            i_chunk_by => i_chunk_by,
            i_poll_timeout_ms => i_poll_timeout_ms,
            i_sleep_ms => i_sleep_ms,
            i_boundary_key_index => i_boundary_key_index,
            i_partition_wise => i_partition_wise,
            i_max_retries => i_max_retries,
            i_retry_backoff_ms => i_retry_backoff_ms,
            i_synchronous_commit => i_synchronous_commit);
END;
$$;

COMMENT ON PROCEDURE dml_utils.run_migration_chunks IS
    'Runs the chunk SQL for every chunk of the driving table (primary_key: fixed '
        'rows in primary-key order; ordered_key: fixed rows in the order of '
        'i_boundary_key_index, a unique index on the driving table; blocks: '
        'half-open physical ctid ranges over a quiescent, read-only plain heap), '
        'resuming an active run for the label and '
        'recording its completion. A resumed run uses the stored sql_text, chunk '
        'size, strategy, key, threads, sleep_ms, driving table and alias. '
        'i_boundary_key_index is required for ordered_key and rejected for a new '
        'run of the other strategies; a resumed run keeps its stored key and '
        'ignores a differing index with a notice. The coordinator takes a per-run '
        'session processing lock (a second coordinator fails with 55006), launches '
        'min(i_threads, pending) long-lived pg_background workers (with '
        'statement_timeout set to 0 transaction-locally for the launch so workers '
        'inherit it), and supervises them while each worker claims a boundary with '
        'SKIP LOCKED, runs one chunk per transaction, commits, and throttles by '
        'the run''s sleep_ms in cancellation- and pause-aware slices. A worker '
        'failure latch stops new claims; in-flight chunks commit, the coordinator '
        'drains the workers and re-raises the first error of the attempt. A '
        'transient chunk failure with SQLSTATE 40001 (serialization), 40P01 '
        '(deadlock) or 55P03 (lock not available) is retried by the worker up to '
        'the run''s stored max_retries after retry_backoff_ms; the failure is '
        'recorded (best effort) in dml_utils_data.migration_error only after the '
        'budget is exhausted. Each worker session sets synchronous_commit from the '
        'run''s stored synchronous_commit (default true/on; false opts into '
        'asynchronous commits, so recently committed chunks can be lost whole on a '
        'crash and are redone on resume; external side effects can repeat and '
        'synchronous-standby waits are skipped). A worker-slot shortage during launch continues with '
        'the started workers and raises a WARNING, or raises the launch error when '
        'none started; an unknown worker outcome is recorded as a failure rather '
        'than success. A run that is already cancelled when the call starts is '
        'rejected with object_not_in_prerequisite_state (55000): cancellation is '
        'terminal, so archive the run and create a new one instead of treating the '
        'call as a successful no-op. A run cancelled with '
        'dml_utils.cancel_migration_run while this call is running stops the '
        'workers, marks the run and its remaining boundaries cancelled and '
        'returns. Requires READ COMMITTED (assert_read_committed raises 0A000 '
        'otherwise), because the coordinator observes workers'' autonomous commits '
        'and polls the run row. A run paused with dml_utils.pause_migration_run '
        'lets the in-flight workers finish their current chunk, stops further '
        'claims, leaves the remaining boundaries pending and returns; re-calling '
        'it while paused is a no-op until dml_utils.resume_migration_run clears '
        'the flag. Completion wins if every chunk already finished. With '
        'i_partition_wise the parent is declarative partitioned: '
        'prepare_partition_wise_execution first finishes one-leaf-per-transaction '
        'boundary calculation, finalizes, then the workers process each chunk '
        'against its boundary''s leaf. The live tree is compared with the manifest '
        'before calculation and processing, and any change fails closed with '
        'object_not_in_prerequisite_state (55000). Unlike a function, this '
        'procedure COMMITs after every supervision pass, so the coordinator never '
        'holds one snapshot across chunks and VACUUM can reclaim the rows of every '
        'chunk already committed while the run goes on. Because it COMMITs it must '
        'be CALLed at top level: not inside an explicit transaction block '
        '(BEGIN ... COMMIT), not from a function, and not through a client that '
        'wraps the call in a transaction; otherwise the first COMMIT fails with '
        'invalid_transaction_termination (2D000) before the run is created. A '
        'session whose default isolation is not READ COMMITTED is rejected with '
        '0A000 once that COMMIT has started its transaction.';
