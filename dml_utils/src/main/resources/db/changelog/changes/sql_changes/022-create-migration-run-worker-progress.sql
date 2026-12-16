-- Per-worker progress shards for boundary-authoritative progress. Each live
-- worker upserts only its own row (worker_pid = pg_backend_pid()) in the same
-- transaction that completes its boundary, so no per-chunk write touches the
-- shared migration_run row. worker_pid = 0 is the reserved reconciliation
-- shard: a run created under this protocol starts with one zero-valued baseline
-- row in its creation transaction, an upgraded legacy run is backfilled with
-- one exact boundary-derived row on resume/reconciliation, and finalization
-- replaces every shard with one exact row. migration_boundary remains the
-- source of truth; these rows are a bounded-size cache whose totals are
-- replaced from completed chunk-start boundaries whenever an untrusted or
-- finalized state is written.
CREATE TABLE dml_utils_data.migration_run_worker_progress
(
    run_id           bigint      NOT NULL,
    worker_pid       integer     NOT NULL,
    completed_chunks bigint      NOT NULL DEFAULT 0,
    rows_affected    bigint      NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL DEFAULT pg_catalog.now(),
    updated_at       timestamptz NOT NULL DEFAULT pg_catalog.now(),
    PRIMARY KEY (run_id, worker_pid),
    CONSTRAINT migration_run_worker_progress_run_fk
        FOREIGN KEY (run_id)
            REFERENCES dml_utils_data.migration_run (run_id)
            ON DELETE CASCADE,
    -- 0 is the reserved reconciliation/baseline shard; real workers use a
    -- positive pg_backend_pid().
    CONSTRAINT migration_run_worker_progress_worker_pid_check CHECK (worker_pid >= 0),
    CONSTRAINT migration_run_worker_progress_completed_chunks_check CHECK (completed_chunks >= 0),
    CONSTRAINT migration_run_worker_progress_rows_affected_check CHECK (rows_affected >= 0),
    -- A real worker shard exists only after it completed at least one chunk;
    -- the synthetic reconciliation shard (worker_pid = 0) may hold a zero
    -- baseline.
    CONSTRAINT migration_run_worker_progress_worker_completion_check CHECK (
        worker_pid = 0 OR completed_chunks > 0
        )
);

COMMENT ON TABLE dml_utils_data.migration_run_worker_progress IS
    'Per-worker progress shards for boundary-authoritative progress: one row per '
        '(run_id, worker_pid), updated in the same transaction as a boundary '
        'completion. worker_pid = 0 is the reserved reconciliation/baseline '
        'shard whose presence marks the run''s shards as an exact cache of '
        'completed boundaries. migration_boundary remains authoritative.';
COMMENT ON COLUMN dml_utils_data.migration_run_worker_progress.run_id IS
    'Migration run this progress shard belongs to; cascades on run deletion.';
COMMENT ON COLUMN dml_utils_data.migration_run_worker_progress.worker_pid IS
    'Shard key: pg_backend_pid() of the worker that completed the chunks, or 0 '
        'for the reserved reconciliation/baseline shard. Sequential PID reuse '
        'updates the same row cumulatively and is safe because completed '
        'chunks are never un-completed. No two live backends share a PID.';
COMMENT ON COLUMN dml_utils_data.migration_run_worker_progress.completed_chunks IS
    'Number of completed chunk-start boundaries recorded by this shard; summed '
        'across the run''s shards for progress reads. Replaced from '
        'migration_boundary by reconciliation and finalization.';
COMMENT ON COLUMN dml_utils_data.migration_run_worker_progress.rows_affected IS
    'Sum of rows_affected over the completed chunks recorded by this shard; '
        'summed across the run''s shards for progress reads. Replaced from '
        'migration_boundary by reconciliation and finalization.';
COMMENT ON COLUMN dml_utils_data.migration_run_worker_progress.created_at IS
    'Row creation time.';
COMMENT ON COLUMN dml_utils_data.migration_run_worker_progress.updated_at IS
    'Last update time maintained by the set_updated_at() trigger; it is the '
        'transaction start time (now()), shared by every row updated in the same '
        'transaction.';
