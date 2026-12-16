# 0004: Committing entry points for chunked runs

## Status

Accepted. **Superseded in part by ADR 0007**: the per-chunk worker state machine
and its "COMMIT after every launch, wait and settle step" coordinator loop were
replaced by the long-lived worker-pool supervisor (`coordinate_migration_chunks`
still `COMMIT`s after every supervision pass, so the vacuum-horizon guarantee
below is unchanged). The procedure entry points, top-level `CALL` requirement,
`READ COMMITTED` check, and drop of the old function forms remain in force.

## Context

`dml_utils.run_migration_chunks` and `dml_utils.run_function_over_table` drive a
long migration as one SQL statement. Each chunk commits in its own
`pg_background` worker, but the calling session stays inside that statement for
the whole run, and its snapshot holds the database-wide vacuum horizon.

`VACUUM` can remove a dead row only once no live snapshot can still see it. So
the old function form left every chunk's old row versions dead but not removable
until the whole run returned: the driving table bloated by the entire migration
instead of by one chunk. Measured on PostgreSQL 17 with autovacuum off on the
table, 12,000 rows in chunks of 1,000 and a 400 ms delay: a `VACUUM (VERBOSE)`
five chunks in removed 0 and reported 5,000 "dead but not yet removable", while
the coordinator's `backend_xmin` stayed at one value for the whole run.

A function cannot `COMMIT`, so the only in-database way to renew the boundary is
a procedure.

## Decision

- `dml_utils.run_migration_chunks` is a `PROCEDURE`, not a function, so callers
  use `CALL` instead of `SELECT`. It `COMMIT`s as its first statement, then
  delegates to `dml_utils_lib.coordinate_migration_chunks`.
- `dml_utils.run_function_over_table` is also a `PROCEDURE` and delegates to
  `run_migration_chunks`, so it gets the same per-chunk commit behavior.
- The coordinator `COMMIT`s after every launch, wait and settle step. Its loop is
  a state machine because PostgreSQL forbids `COMMIT` inside a block with an
  `EXCEPTION` clause, and the coordinator needs the clause to drain in-flight
  workers on an unexpected error. *(Superseded in part by ADR 0007: the
  coordinator now supervises a pool of long-lived workers and `COMMIT`s after
  every supervision pass rather than after every per-chunk launch/wait/settle
  step; the commit-per-pass property and its rationale are retained.)*
- There is no separate committing entry point. One name has one behavior, and a
  new caller cannot accidentally pick the function form and reintroduce the
  vacuum horizon.
- The changelog drops the old functions before creating the procedures.
  PostgreSQL cannot change a routine's kind in place, so an upgrading database
  needs the `DROP FUNCTION IF EXISTS` changeset; a fresh database does not.

## Consequences

- Calling either procedure inside an explicit transaction block, from a function,
  or through a client that wraps the call in a transaction fails with `2D000`
  (`invalid_transaction_termination`) before any run exists. The first `COMMIT`
  is deliberate: it rejects a misplaced call before it can create state.
- The `READ COMMITTED` check runs in the transaction that first `COMMIT` starts,
  so a session whose default isolation is stricter fails with `0A000` before the
  run is created.
- A partition-wise run's boundary calculation runs as the coordinator's
  `calculate` phase: one leaf per committed pass, so the coordinator's snapshot
  is renewed between leaves as well as between chunks. The phase holds a
  session-level calculation lock released on every exit and claims leaves by
  locking the manifest leaf row (`FOR NO KEY UPDATE`), leaving the run row free
  for pause/resume/cancel/setters during a long leaf scan.
- The previous function definitions are gone after the upgrade and are not
  recreated by the drop changeset's rollback. The routine-kind change is one-way.
- `RunMigrationChunksBloatTest` is the regression test: it samples the
  coordinator's `backend_xmin` and runs a mid-run `VACUUM (VERBOSE)` for both
  entry points, asserting that the boundary advances and the committed chunks are
  reclaimable.
