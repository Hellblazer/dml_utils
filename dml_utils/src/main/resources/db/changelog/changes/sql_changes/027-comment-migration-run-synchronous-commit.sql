COMMENT ON COLUMN dml_utils_data.migration_run.synchronous_commit IS
    'Whether each chunk transaction of this run commits with '
        'synchronous_commit = on (true, the default: durable WAL flush before '
        'COMMIT returns) or off (false: asynchronous commit, so up to about three '
        'wal_writer_delay intervals of recently committed chunks can be lost '
        'whole on a crash and redone on resume; external side effects can repeat '
        'and synchronous-standby waits are skipped). Seeded for a new run; a '
        'resumed run uses the stored value, and an unfinished run can change it '
        'with dml_utils.set_migration_run_synchronous_commit for the next call. '
        'Workers already processing a run keep the value they read at start.';
