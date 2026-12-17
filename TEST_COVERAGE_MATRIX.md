# dml_utils test-coverage matrix

Date: 2026-12-16

## Bottom line

- 140 SQL routines (139 per-routine SQL files plus
  `dml_utils_lib.migration_key_is_canonical` defined in
  `sql_changes/006-create-migration-key-check.sql`), 152 test classes, 1235
  tests (3 skipped: one `AuditColumnsTest` PostgreSQL-version probe and two
  `OrderedKeyNotNullValidationTest` cases gated on PostgreSQL 18+).
- Every routine has at least one direct or indirect test path. There is no
  completely unreferenced routine.
- **Branch coverage is not measured.** The matrix records which tests exercise
  each routine and highlights branches that are visibly missing. It does not
  prove that all branches execute.
- `plpgsql_check` is static analysis, not coverage. The project has no JaCoCo,
  no PL/pgSQL branch-coverage instrumentation, and no coverage threshold.
- The previously confirmed gaps were closed by the new tests listed below; the
  remaining gap is limited to intentionally defensive exception handling.

## How to read the matrix

`Branches*` is a rough control-flow token count: `IF`, `ELSIF`, `CASE`, `WHEN`,
`EXCEPTION`, and `LOOP` in the routine source (excluding `END IF`/`END LOOP`),
after stripping comments and string literals. It is useful for prioritising review, not as a coverage
percentage.

"Indirect" means the routine is exercised through another routine or through a
trigger; the test does not call it by name. Test-class names are from
`dml_utils/src/test/java/io/github/eyupmiduck/dmlutils`.

## Routine matrix

| Schema           | Routine                                        | Branches* | Test evidence |
|------------------|------------------------------------------------|----------:|---------------|
| `dml_utils` | `archive_migration_run` | 1 | CancelMigrationRunTest; MetadataPrivilegeTest; MigrationMaintenanceTest; MigrationRunProgressTest; PauseMigrationRunTest; PopulateMigrationBoundariesTest; SetMigrationRunRetriesTest; MigrationRunWorkerProgressTest |
| `dml_utils` | `cancel_migration_run` | 1 | CancelMigrationRunTest; ChunkExecutionResumeTest; ChunkExecutionRetryTest; MetadataPrivilegeTest; MigrationRunProgressTest; OrderedKeyIntegrationTest; PartitionWiseGuardTest; PartitionWiseRunnerTest; PauseMigrationRunTest; RunMigrationChunksCancellationTest; SetMigrationRunRetriesTest; TransientRetryTest |
| `dml_utils` | `delete_archived_migration_runs` | 2 | MetadataPrivilegeTest; MigrationMaintenanceTest; MigrationRunWorkerProgressTest |
| `dml_utils` | `explain_function_over_table` | 0 | ExplainFunctionOverTableTest |
| `dml_utils` | `explain_function_over_table_chunk` | 0 | ExplainFunctionOverTableTest |
| `dml_utils` | `explain_migration_chunk` | 15 | ExplainMigrationChunksTest |
| `dml_utils` | `explain_migration_chunks` | 14 | ExplainMigrationChunksTest |
| `dml_utils` | `explain_migration_run_chunk` | 20 | ChunkExecutionGuaranteesTest; ExplainMigrationRunChunkTest; FourColumnKeyTest |
| `dml_utils` | `migration_boundaries` | 2 | ExplainMigrationRunChunkTest; BaselineUpgradeTest; MigrationBoundaryValidationTest; MigrationMaintenanceTest; MigrationRunProgressTest; MigrationTablesTest; PopulateMigrationBoundariesTest |
| `dml_utils` | `migration_errors` | 0 | MigrationErrorTest; MigrationMaintenanceTest |
| `dml_utils` | `migration_run_leaves` | 0 | MigrationRunLeavesTest |
| `dml_utils` | `migration_run_progress` | 29 | MigrationRunProgressTest; BoundaryProgressConcurrencyTest; MigrationRunWorkerProgressTest |
| `dml_utils` | `migration_run_summary` | 4 | CancelMigrationRunTest; MigrationMaintenanceTest; MigrationRunLeavesTest; BoundaryProgressConcurrencyTest; MigrationRunWorkerProgressTest |
| `dml_utils` | `pause_migration_run` | 2 | ChunkExecutionResumeTest; ChunkExecutionRetryTest; MigrationRunProgressTest; PartitionBoundaryCalculationTest; PauseMigrationRunTest; RunMigrationChunksPauseTest; SetMigrationRunRetriesTest; TransientRetryTest |
| `dml_utils` | `resume_migration_run` | 2 | MigrationTablesTest; PartitionBoundaryCalculationTest; PauseMigrationRunTest; RunMigrationChunksPauseTest; RunResolutionHelpersTest; TransientRetryTest; MigrationRunWorkerProgressTest |
| `dml_utils` | `run_function_over_table` | 4 | BaselineUpgradeTest; MigrationTablesTest; RunFunctionOverTableTest; RunMigrationChunksBloatTest; FourColumnKeyTest |
| `dml_utils` | `run_migration_chunks` | 0 | AssertPlainHeapTest; BaselineUpgradeTest; BlockChunkingKeyTypesTest; CancelMigrationRunTest; ChunkExecutionConcurrencyTest; ChunkExecutionGuaranteesTest; ChunkExecutionHorizonTest; ChunkExecutionResumeTest; ChunkExecutionRetryTest; ChunkExecutionStopWorkersTest; FourColumnKeyTest; MetadataPrivilegeTest; MigrationRunProgressTest; MigrationTablesTest; OrderedKeyIntegrationTest; PartitionWiseIntegrationTest; PartitionWiseRunnerTest; PartitionWiseValidationTest; PauseMigrationRunTest; RunFunctionOverTableTest; RunMigrationChunksBloatTest; RunMigrationChunksBlockTest; RunMigrationChunksCancellationTest; RunMigrationChunksEdgeCasesTest; RunMigrationChunksPauseTest; RunMigrationChunksTest; RunMigrationChunksWorkerPoolTest; SetMigrationRunRetriesTest; TransientRetryTest |
| `dml_utils` | `set_migration_run_function` | 4 | MetadataPrivilegeTest; RunFunctionOverTableTest |
| `dml_utils` | `set_migration_run_retries` | 2 | ChunkExecutionRetryTest; MigrationTablesTest; SetMigrationRunRetriesTest; TransientRetryTest |
| `dml_utils` | `set_migration_run_sleep_ms` | 2 | BaselineUpgradeTest; MetadataPrivilegeTest; MigrationTablesTest; RunMigrationChunksTest |
| `dml_utils` | `set_migration_run_sql_text` | 2 | MetadataPrivilegeTest; OrderedKeyIntegrationTest; RunMigrationChunksPauseTest; RunMigrationChunksTest |
| `dml_utils` | `set_migration_run_threads` | 2 | MetadataPrivilegeTest; RunMigrationChunksTest |
| `dml_utils_data` | `check_migration_boundary_leaf` | 7 | _no direct test reference (exercised indirectly)_ |
| `dml_utils_data` | `check_migration_run_leaf` | 16 | _no direct test reference (exercised indirectly)_ |
| `dml_utils_data` | `reject_migration_boundary_update` | 14 | _no direct test reference (exercised indirectly)_ |
| `dml_utils_data` | `reject_migration_run_update` | 23 | _no direct test reference (exercised indirectly)_ |
| `dml_utils_data` | `set_updated_at` | 0 | MigrationTablesTest |
| `dml_utils_lib` | `acquire_migration_run_processing_lock` | 2 | MigrationRunProcessingLockTest; RunMigrationChunksWorkerPoolTest; ChunkExecutionConcurrencyTest; ChunkExecutionResumeTest |
| `dml_utils_lib` | `append_terminal_boundary` | 16 | TerminalBoundaryHelpersTest |
| `dml_utils_lib` | `assert_boundary_key_index` | 8 | AssertBoundaryKeyIndexTest |
| `dml_utils_lib` | `assert_caller_can_select_relation` | 6 | RunCreationHelpersTest |
| `dml_utils_lib` | `assert_chunking_template` | 3 | RenderChunkSqlTest; TemplateValidationTest |
| `dml_utils_lib` | `assert_live_leaf_matches_manifest` | 24 | AssertLiveLeafMatchesManifestTest |
| `dml_utils_lib` | `assert_migration_leaf_key_collations` | 14 | KeyCollationChangeTest; PartitionWiseIntegrationTest; PartitionWiseRunnerTest |
| `dml_utils_lib` | `assert_migration_leaf_unchanged` | 0 | AssertMigrationLeafUnchangedTest |
| `dml_utils_lib` | `assert_migration_run_key_collations` | 5 | KeyCollationChangeTest; PartitionBoundaryCalculationTest; RunResolutionHelpersTest |
| `dml_utils_lib` | `assert_migration_tree_unchanged` | 13 | PartitionWiseGuardTest |
| `dml_utils_lib` | `assert_no_active_run_for_label` | 2 | AssertNoActiveRunForLabelTest |
| `dml_utils_lib` | `assert_ordered_key_index_usable` | 22 | AssertOrderedKeyIndexUsableTest; FourColumnKeyTest |
| `dml_utils_lib` | `assert_partitioned_leaf_privileges` | 2 | PartitionLeafAssertionsTest |
| `dml_utils_lib` | `assert_partitioned_leaf_relations` | 6 | PartitionLeafAssertionsTest |
| `dml_utils_lib` | `assert_partitioned_ordered_key_child_indexes` | 3 | AssertPartitionedOrderedKeyChildIndexesTest |
| `dml_utils_lib` | `assert_partitioned_ordered_key_leaves` | 11 | PartitionWiseValidationTest |
| `dml_utils_lib` | `assert_partitioned_table` | 6 | AssertPartitionedTableTest |
| `dml_utils_lib` | `assert_pg_background_available` | 5 | PgBackgroundRequirementsTest; RunMigrationChunksTest |
| `dml_utils_lib` | `assert_plain_heap` | 10 | AssertPlainHeapTest |
| `dml_utils_lib` | `assert_primary_key_arity_matches` | 4 | PrimaryKeyHelpersTest |
| `dml_utils_lib` | `assert_read_committed` | 2 | AssertReadCommittedTest; RunMigrationWorkerTest |
| `dml_utils_lib` | `assert_relation_filepath` | 3 | RelationFilepathTest |
| `dml_utils_lib` | `assert_schema_exists` | 2 | AssertSchemaExistsTest |
| `dml_utils_lib` | `assert_single_statement` | 12 | AssertSingleStatementTest; ExplainQueryPlanTest; TemplateValidationTest |
| `dml_utils_lib` | `assert_table_exists` | 8 | AssertTableExistsTest |
| `dml_utils_lib` | `assert_threads_within_max_worker_processes` | 6 | ResolveMigrationRunTest; RunMigrationChunksTest; PgBackgroundRequirementsTest |
| `dml_utils_lib` | `assert_usable_ordered_key` | 2 | OrderedKeyCatalogTest |
| `dml_utils_lib` | `boundary_key_descriptor_sql` | 15 | BoundaryKeyDescriptorSqlTest; FourColumnKeyTest |
| `dml_utils_lib` | `boundary_key_pack_expression` | 21 | BoundaryKeyPackExpressionTest; FourColumnKeyTest |
| `dml_utils_lib` | `build_block_boundary_population_sql` | 2 | BuildBlockBoundaryPopulationSqlTest |
| `dml_utils_lib` | `build_block_leaf_boundary_population_sql` | 0 | BuildBlockLeafBoundaryPopulationSqlTest |
| `dml_utils_lib` | `build_boundary_population_sql` | 0 | BuildBoundaryPopulationSqlTest |
| `dml_utils_lib` | `build_chunk_boundary_literals` | 36 | BuildChunkBoundaryLiteralsTest; FourColumnKeyTest |
| `dml_utils_lib` | `build_chunk_range_boxes` | 23 | BuildChunkRangeBoxesTest; FourColumnKeyTest |
| `dml_utils_lib` | `build_function_chunk_template` | 19 | RunFunctionOverTableTest; FourColumnKeyTest |
| `dml_utils_lib` | `build_key_render_columns` | 16 | BuildKeyRenderColumnsTest |
| `dml_utils_lib` | `build_leaf_boundary_population_sql` | 0 | BuildLeafBoundaryPopulationSqlTest |
| `dml_utils_lib` | `calculate_migration_leaf` | 14 | PartitionBoundaryCalculationTest; PartitionWiseRunnerTest |
| `dml_utils_lib` | `calculate_migration_run_boundaries` | 25 | ChunkRunnerHelpersTest; ExplainMigrationRunChunkTest; MigrationRunLeavesTest; MigrationRunProgressTest; PartitionBoundaryCalculationTest; PartitionWiseGuardTest; PartitionWiseIntegrationTest; PartitionWiseRunnerTest; PartitionWiseValidationTest |
| `dml_utils_lib` | `calculate_next_leaf_in_worker` | 21 | LeafCalculationWorkerTest; TerminalBoundaryHelpersTest |
| `dml_utils_lib` | `claim_next_migration_boundary` | 2 | ClaimNextMigrationBoundaryTest; RunMigrationWorkerTest; ChunkExecutionRetryTest |
| `dml_utils_lib` | `claim_next_migration_leaf` | 9 | ClaimNextMigrationLeafTest; PartitionWiseIntegrationTest |
| `dml_utils_lib` | `complete_migration_boundary` | 5 | CompleteMigrationBoundaryTest; MarkMigrationRunCancelledTest; MetadataPrivilegeTest; MigrationRunLeavesTest; MigrationRunProgressTest; BoundaryProgressConcurrencyTest; MigrationRunWorkerProgressTest |
| `dml_utils_lib` | `complete_migration_run` | 1 | CompleteMigrationRunTest; MarkMigrationRunCancelledTest; MetadataPrivilegeTest; MigrationRunProgressTest; PauseMigrationRunTest; BoundaryProgressConcurrencyTest; MigrationRunWorkerProgressTest |
| `dml_utils_lib` | `coordinate_migration_chunks` | 72 | RunMigrationChunksTest; RunMigrationChunksBlockTest; RunMigrationChunksPauseTest; RunMigrationChunksCancellationTest; RunMigrationChunksBloatTest; RunMigrationChunksEdgeCasesTest; RunMigrationChunksWorkerPoolTest; ChunkExecutionConcurrencyTest; ChunkExecutionGuaranteesTest; ChunkExecutionHorizonTest; ChunkExecutionResumeTest; ChunkExecutionRetryTest; ChunkExecutionStopWorkersTest; BoundaryProgressConcurrencyTest; MigrationRunWorkerProgressTest |
| `dml_utils_lib` | `create_migration_run` | 10 | MigrationTablesTest; RunResolutionHelpersTest |
| `dml_utils_lib` | `explain_block_chunk_plans` | 2 | ExplainChunkPlanHelpersTest |
| `dml_utils_lib` | `explain_chunk_plan` | 2 | ExplainChunkPlansTest; PartitionWiseIntegrationTest; RenderLeafChunkSqlTest |
| `dml_utils_lib` | `explain_chunk_plans` | 3 | ExplainChunkPlansTest; RenderLeafChunkSqlTest |
| `dml_utils_lib` | `explain_key_chunk_plans` | 3 | ExplainChunkPlanHelpersTest |
| `dml_utils_lib` | `explain_query_plan` | 0 | ExplainQueryPlanTest; RunMigrationChunksBlockTest |
| `dml_utils_lib` | `finalize_calculated_run` | 7 | LeafCalculationWorkerTest |
| `dml_utils_lib` | `finalize_migration_boundaries` | 8 | PartitionBoundaryCalculationTest |
| `dml_utils_lib` | `find_active_migration_run` | 0 | RunResolutionHelpersTest |
| `dml_utils_lib` | `find_terminal_migration_run` | 0 | RunResolutionHelpersTest |
| `dml_utils_lib` | `first_migration_attempt_error` | 0 | MigrationRunAttemptFailureTest; RunMigrationChunksWorkerPoolTest |
| `dml_utils_lib` | `format_boundary_population_sql` | 0 | FormatBoundaryPopulationSqlTest |
| `dml_utils_lib` | `leaf_boundary_population_sql` | 9 | BuildBlockLeafBoundaryPopulationSqlTest; BuildLeafBoundaryPopulationSqlTest; LeafBoundaryPopulationSqlTest |
| `dml_utils_lib` | `leaf_partitions` | 6 | LeafPartitionsTest; PartitionBoundaryCalculationTest; RenderLeafChunkSqlTest; FourColumnKeyTest |
| `dml_utils_lib` | `leaf_terminal_boundary_id` | 5 | LeafTerminalBoundaryIdTest |
| `dml_utils_lib` | `manifest_leaf_identity` | 4 | AssertLiveLeafMatchesManifestTest; ManifestLeafIdentityTest |
| `dml_utils_lib` | `mark_migration_run_cancelled` | 1 | MarkMigrationRunCancelledTest; MetadataPrivilegeTest |
| `dml_utils_lib` | `mask_sql_non_code` | 6 | TemplateValidationTest; RunFunctionOverTableTest; RenderBlockChunkSqlTest |
| `dml_utils_lib` | `migration_chunk_render_inputs` | 7 | ClaimNextMigrationBoundaryTest; ExplainMigrationRunChunkTest; KeyCollationChangeTest |
| `dml_utils_lib` | `migration_key_is_canonical` | 10 | MigrationBoundaryValidationTest; MigrationKeyPairValuesTest; MigrationTablesTest |
| `dml_utils_lib` | `migration_key_pair_values` | 15 | MigrationKeyPairValuesTest; FourColumnKeyTest |
| `dml_utils_lib` | `migration_key_values` | 13 | MigrationBoundaryValidationTest; PartitionWiseIntegrationTest; FourColumnKeyTest |
| `dml_utils_lib` | `migration_run_attempt_failed` | 0 | MigrationRunAttemptFailureTest; RunMigrationWorkerTest; RunMigrationChunksWorkerPoolTest |
| `dml_utils_lib` | `migration_run_boundary_key` | 17 | ExplainMigrationRunChunkTest; PartitionBoundaryCalculationTest; FourColumnKeyTest; KeyCollationChangeTest |
| `dml_utils_lib` | `migration_run_calculation_lock_key` | 0 | PartitionWiseGuardTest; PartitionWiseRunnerTest |
| `dml_utils_lib` | `migration_run_coordinator_alive` | 0 | MigrationRunProcessingLockTest; RunMigrationWorkerTest; RunMigrationChunksWorkerPoolTest; ChunkExecutionResumeTest |
| `dml_utils_lib` | `migration_run_processing_lock_key` | 0 | MigrationRunProcessingLockTest; ChunkExecutionConcurrencyTest |
| `dml_utils_lib` | `ordered_key_attributes` | 6 | OrderedKeyAttributesForIndexTest; OrderedKeyCatalogTest; PartitionedOrderedKeyAttributesTest |
| `dml_utils_lib` | `ordered_key_attributes_for_index` | 0 | OrderedKeyAttributesForIndexTest |
| `dml_utils_lib` | `ordered_key_column_attributes` | 17 | OrderedKeyColumnAttributesTest |
| `dml_utils_lib` | `ordered_key_columns` | 0 | OrderedKeyCatalogTest |
| `dml_utils_lib` | `ordered_key_kinds` | 0 | OrderedKeyCatalogTest |
| `dml_utils_lib` | `ordered_key_leaf_indexes` | 0 | OrderedKeyLeafIndexesTest |
| `dml_utils_lib` | `partitioned_ordered_key_attributes` | 0 | PartitionedOrderedKeyAttributesTest |
| `dml_utils_lib` | `partitioned_ordered_key_columns` | 0 | PartitionedOrderedKeyColumnsTest; PartitionWiseValidationTest |
| `dml_utils_lib` | `partitioned_ordered_key_kinds` | 0 | PartitionWiseValidationTest |
| `dml_utils_lib` | `populate_migration_boundaries` | 11 | CancelMigrationRunTest; ChunkRunnerHelpersTest; ClaimNextMigrationLeafTest; CompleteMigrationBoundaryTest; ExplainMigrationRunChunkTest; LeafTerminalBoundaryIdTest; BaselineUpgradeTest; MarkMigrationRunCancelledTest; MetadataPrivilegeTest; MigrationBoundaryValidationTest; MigrationMaintenanceTest; MigrationRunLeavesTest; MigrationRunProgressTest; MigrationTablesTest; NonNullBooleanDomainTest; OrderedKeyIntegrationTest; PartitionTestBase; PartitionWiseGuardTest; PartitionWiseIntegrationTest; PartitionWiseRunnerTest; PartitionWiseValidationTest; PauseMigrationRunTest; PopulateMigrationBoundariesTest; RunFunctionOverTableTest; RunMigrationChunksBlockTest; RunMigrationChunksEdgeCasesTest; RunMigrationChunksPauseTest; RunMigrationChunksTest; RunResolutionHelpersTest; SetMigrationRunRetriesTest; TerminalBoundaryHelpersTest; MigrationRunWorkerProgressTest |
| `dml_utils_lib` | `populate_single_relation_boundaries` | 19 | RunCreationHelpersTest |
| `dml_utils_lib` | `prepare_block_chunk_sql_render` | 3 | RenderBlockChunkSqlTest; RunMigrationChunksBlockTest |
| `dml_utils_lib` | `prepare_chunk_sql_render` | 2 | ExplainMigrationRunChunkTest; PrepareChunkSqlRenderTest; RenderChunkSqlTest; RenderLeafChunkSqlTest; RenderPreparedChunkSqlTest |
| `dml_utils_lib` | `prepare_partition_wise_execution` | 10 | ChunkRunnerHelpersTest |
| `dml_utils_lib` | `primary_key_attributes` | 10 | PrimaryKeyAttributesTest; FourColumnKeyTest |
| `dml_utils_lib` | `primary_key_columns` | 0 | MigrationBoundaryValidationTest; FourColumnKeyTest |
| `dml_utils_lib` | `primary_key_kinds` | 3 | MigrationBoundaryValidationTest; FourColumnKeyTest |
| `dml_utils_lib` | `reconcile_migration_run_progress` | 3 | BoundaryProgressConcurrencyTest; MigrationRunWorkerProgressTest |
| `dml_utils_lib` | `record_migration_boundary_retry` | 4 | ClaimNextMigrationBoundaryTest; RunMigrationWorkerTest; TransientRetryTest; ChunkExecutionRetryTest |
| `dml_utils_lib` | `record_migration_error` | 0 | MigrationErrorTest; MigrationMaintenanceTest |
| `dml_utils_lib` | `record_migration_leaf_error` | 0 | PartitionWiseGuardTest |
| `dml_utils_lib` | `record_migration_worker_failure` | 3 | ChunkExecutionResumeTest; ChunkRunnerHelpersTest; RunMigrationChunksWorkerPoolTest |
| `dml_utils_lib` | `relation_filepath` | 8 | BuildBlockBoundaryPopulationSqlTest; LeafPartitionsTest; ManifestLeafIdentityTest; MigrationTablesTest; PartitionWiseGuardTest; RelationFilepathTest |
| `dml_utils_lib` | `release_migration_run_processing_lock` | 0 | MigrationRunProcessingLockTest; RunMigrationChunksWorkerPoolTest; ChunkExecutionConcurrencyTest; ChunkExecutionResumeTest |
| `dml_utils_lib` | `render_block_chunk_sql` | 7 | ExplainMigrationRunChunkTest; RenderBlockChunkSqlTest; RenderLeafChunkSqlTest; RunMigrationChunksBlockTest |
| `dml_utils_lib` | `render_chunk_sql` | 0 | ExplainChunkPlansTest; RenderChunkSqlTest; RenderLeafChunkSqlTest; FourColumnKeyTest |
| `dml_utils_lib` | `render_prepared_block_chunk_sql` | 6 | RenderBlockChunkSqlTest; RunMigrationChunksBlockTest |
| `dml_utils_lib` | `render_prepared_chunk_sql` | 15 | ExplainMigrationRunChunkTest; RenderChunkSqlTest; RenderLeafChunkSqlTest; RenderPreparedChunkSqlTest |
| `dml_utils_lib` | `replace_sql_code_tokens` | 1 | RenderBlockChunkSqlTest; RenderChunkSqlTest; TemplateValidationTest |
| `dml_utils_lib` | `resolve_function_chunk_target` | 7 | ResolveFunctionChunkTargetTest; FourColumnKeyTest |
| `dml_utils_lib` | `resolve_migration_creation_key` | 15 | RunCreationHelpersTest |
| `dml_utils_lib` | `resolve_migration_run` | 15 | BaselineUpgradeTest; MigrationTablesTest; ResolveMigrationRunTest |
| `dml_utils_lib` | `resolve_partitioned_ordered_key_index` | 4 | ResolvePartitionedOrderedKeyIndexTest |
| `dml_utils_lib` | `resume_migration_run` | 26 | MigrationTablesTest; PartitionBoundaryCalculationTest; PauseMigrationRunTest; RunMigrationChunksPauseTest; RunResolutionHelpersTest; TransientRetryTest; MigrationRunWorkerProgressTest |
| `dml_utils_lib` | `run_migration_worker` | 38 | RunMigrationWorkerTest; ChunkExecutionGuaranteesTest; ChunkExecutionResumeTest; ChunkExecutionHorizonTest; ChunkExecutionConcurrencyTest; ChunkExecutionRetryTest; ChunkExecutionStopWorkersTest; RunMigrationChunksWorkerPoolTest; BoundaryProgressConcurrencyTest; MigrationRunWorkerProgressTest |
| `dml_utils_lib` | `scan_sql_lexical` | 44 | AssertSingleStatementTest; RenderBlockChunkSqlTest; TemplateValidationTest |
| `dml_utils_lib` | `sleep_between_migration_chunks` | 3 | ChunkRunnerHelpersTest |
| `dml_utils_lib` | `snapshot_partition_leaf_manifest` | 22 | RunCreationHelpersTest |
| `dml_utils_lib` | `stop_migration_workers` | 16 | ChunkExecutionStopWorkersTest; RunMigrationChunksWorkerPoolTest; StopMigrationWorkersTest |
| `dml_utils_lib` | `synthetic_chunk_boundary_values` | 9 | SyntheticChunkBoundaryValuesTest; FourColumnKeyTest |
| `dml_utils_lib` | `terminal_leaf_for_run` | 4 | TerminalBoundaryHelpersTest; TerminalLeafForRunTest |

## Tables, triggers and privileges added by boundary-authoritative progress

`dml_utils_data.migration_run_worker_progress` stores the per-worker progress
shards plus the reserved baseline/reconciliation shard (`worker_pid = 0`).
`MigrationTablesTest.migrationRunWorkerProgressEnforcesConstraintsAndCascades`
covers its primary key, non-negative and positive-completion check constraints,
`updated_at` trigger and FK cascade; `MigrationRunWorkerProgressTest` covers
baseline and worker-shard creation, per-backend increments without touching
`migration_run`, rollback atomicity, legacy/missing/stale-shard fallback,
reconciliation, finalization replacement and archive/delete cleanup;
`BoundaryProgressConcurrencyTest` covers a locked `migration_run` row not
blocking boundary completion, high-thread aggregation and exactly-once
completion, paused/failed progress consistency, shard cleanup and
reconciliation serialization against an in-flight shard update. `PrivilegeTest`
verifies the caller can select every migration table (including the progress
table) and use its row type, and `MetadataPrivilegeTest` verifies direct caller
DML on the progress table is denied, so metadata writes go through the
owner-owned helpers. `AuditColumnsTest` checks
the shared `created_at`/`updated_at` column contract across every table, and
`MigrationTablesTest` exercises the
`migration_run_worker_progress_set_updated_at` trigger behavior.

See [ADR 0008](docs/adr/0008-boundary-authoritative-progress.md) for the
boundary-authoritative progress design and the
[post-fix benchmark report](benchmark/results/lhorner_laptop_dec_2026/worker_progress_shards/worker-progress-shards.md)
for its measured contention and throughput results.
## Four-column coverage

`FourColumnKeyTest` covers a four-column primary and ordered key end to end:
a plain table and a two-level partitioned parent, partition-wise primary and
ordered runs, a stored-chunk explain, function-over-table (plain, ordered and
partition-wise), bytea first/third/last positions, resume and rendered-range
tiling. `FourColumnKeyUpgradeTest` covers `012`–`014` against a database that
holds the real three-column checks, including a four-column row recorded while
the new checks are `NOT VALID`.

## Gaps closed by the new tests

1. **`run_migration_chunks`: worker-pool supervision.**
   `RunMigrationChunksWorkerPoolTest` measures the `i_threads` worker cap and
   `min(threads, pending)` launches, the second-coordinator `55006` rejection,
   coordinator cancellation and backend termination, worker-slot shortage
   warning/failure, the attempt failure latch, and unknown worker outcomes (both
   a terminated worker and a `transaction_timeout` FATAL). The cross-cutting
   `ChunkExecutionGuaranteesTest`, `ChunkExecutionResumeTest`,
   `ChunkExecutionHorizonTest`, `ChunkExecutionConcurrencyTest`,
   `ChunkExecutionRetryTest` and `ChunkExecutionStopWorkersTest` cover
   exactly-once execution over every strategy/key shape and thread count,
   resume after each failure/pause/cancel/termination point, vacuum horizon and
   mid-run VACUUM, concurrent runs and lock namespaces, per-boundary retry
   bookkeeping and backoff interruption, and stopping workers stuck in long
   chunks. The old per-chunk routines are retired by changeset
   `019-drop-per-chunk-routines` and have no matrix rows.

2. **`run_migration_chunks`: best-effort error-recording failure.**
   `RunMigrationChunksEdgeCasesTest.failureRecordingFailureDoesNotReplaceTheChunkError`
   installs a temporary trigger that makes every `migration_error` insert fail.
   The test proves the nested handler swallows the recording failure, leaves no
   partial error row, and re-raises the original chunk SQLSTATE (`22012`).

3. **`run_migration_chunks`: unexpected worker-side render failure drain.**
   `RunMigrationChunksEdgeCasesTest.unexpectedRenderFailureDrainsTheInFlightWorker`
   builds a run whose second boundary is reversed. Rendering that boundary in its
   worker raises `22023` while the first boundary's worker is still running; the
   test proves the in-flight chunk finishes and commits before the original error
   is re-raised.

4. **`resolve_migration_run` and `populate_migration_boundaries`: NULL strategy.**
   `ResolveMigrationRunTest.rejectsANullChunkingStrategy` and
   `PopulateMigrationBoundariesTest.rejectsANullChunkingStrategy` assert
   SQLSTATE `22023`.

5. **`build_boundary_population_sql`: validation and key-kind branches.**
   `BuildBoundaryPopulationSqlTest` now directly covers empty arrays, a non-1
   lower bound, multidimensional arrays, NULL/empty column names, a NULL kind, a
   four-column key, a text key, a uuid key, duplicate-kind composite keys, and a
   mixed bigint/text composite key.

6. **`resolve_migration_run`: differing strategy and worker failure.**
   `ResolveMigrationRunTest.reusesTheStoredChunkingStrategy` exercises the
   differing-`chunk_by` branch and proves the stored strategy wins (the notice
   text itself is not captured). `propagatesANewRunBoundaryFailure` exercises the
   `pg_background_result` error path with a missing table and proves no run row is
   left behind.


7. **The 2026-11-14 coverage sweep (`dml-ix5.22`).**
   Direct tests now cover `migration_errors` (`MigrationErrorTest`),
   `complete_migration_run` (`CompleteMigrationRunTest`),
   `partitioned_ordered_key_columns` (`PartitionedOrderedKeyColumnsTest`),
   `terminal_leaf_for_run` (`TerminalLeafForRunTest`, moved out of
   `TerminalBoundaryHelpersTest`), the id1 alias collision (executed, not only rendered), the blocks leaf builder's
   quoted-identifier
   round trip, the blocks explain plan's ctid range, the index-before-column
   error precedence, the render sentinel collisions, malformed (multidimensional
   or zero-based) synthetic kind arrays and the derived `duration_ms` value.
   `explain_query_plan` now rejects a multi-statement string through the new
   `assert_single_statement` guard, which has its own direct test class.

8. **Boundary-authoritative progress and sharded worker progress (`dml-kwh.6`/`.7`).**
   `MigrationRunWorkerProgressTest` covers the baseline shard, per-backend shard
   increments that never touch `migration_run`, rollback atomicity, legacy/missing
   and stale-shard fallback, reconciliation, exact finalization, and archive/delete
   cascade. `BoundaryProgressConcurrencyTest` covers a locked `migration_run` row
   not blocking boundary completion, high-thread aggregation and exactly-once
   completion, paused/failed progress consistency, shard cleanup, and
   reconciliation serialization against an in-flight shard update.
   `KeyCollationChangeTest` covers key-collation snapshots; `PgBackgroundRequirementsTest`
   covers the pg_background precondition and thread limits; `TemplateValidationTest`
   and `AssertSingleStatementTest` cover template/single-statement lexical guards;
   `MigrationTablesTest` covers the new table/trigger constraints.

9. **dml-3pz planning and scanner optimizations.**
   The `dml-3pz` follow-ups add double-quoted-identifier fast paths
   (`TemplateValidationTest`, `RenderBlockChunkSqlTest`), prepared blocks
   rendering (`RenderBlockChunkSqlTest`, `RunMigrationChunksBlockTest`), the
   single-statement boundary/shard completion and finalization CTEs
   (`CompleteMigrationBoundaryTest`, `MigrationRunWorkerProgressTest`,
   `BoundaryProgressConcurrencyTest`), direct/fresh-session pg_background
   precondition coverage (`PgBackgroundRequirementsTest`), and the shared
   `scan_sql_lexical` scanner behind `assert_single_statement` and
   `mask_sql_non_code` (`AssertSingleStatementTest`, `TemplateValidationTest`,
   render tests). Results are recorded in
   [`benchmark/results/lhorner_laptop_dec_2026/dml-3pz.md`](benchmark/results/lhorner_laptop_dec_2026/dml-3pz.md).

## Remaining gap

The only unexercised branch family is the defensive exception handling around
`pg_background_cancel` / `pg_background_wait` / `pg_background_detach` during
cancellation and draining. These handlers are deliberate best-effort safety
nets; exercising them would require replacing extension functions or injecting
faults at a lower level than the public API. The successful cancellation path
itself is covered by `RunMigrationChunksCancellationTest`.

## Unmeasured, high-risk branches

These routines have many branches and broad tests, but no instrumentation to
prove full branch execution:

- `render_prepared_chunk_sql` (15): key kinds, text collations, templates,
  sentinel/final handling. `RenderChunkSqlTest` is extensive, but it is not a
  branch-coverage report.
- `coordinate_migration_chunks` (72 tokens) and `run_migration_worker`
  (38 tokens): scheduling, launch/slot failure, outcome checks, cancel,
  pause, retry/backoff, claim/re-check, leaf verification, throttle and failure
  paths. The previously confirmed gap branches now have targeted tests (`RunMigrationChunksWorkerPoolTest` and the six
  `ChunkExecution*Test` classes),
  but the routines still have no branch-coverage measurement.
- `resolve_migration_run` (15): resumed-input notices, filepath fail-closed
  check, and worker creation.
- `build_boundary_population_sql` (0): key-kind and validation combinations.
- `prepare_chunk_sql_render` (2): template validation, quoting, collation
  alignment.
- `build_function_chunk_template` (19): function/template validation paths.
- `migration_key_pair_values` (15) and `migration_key_values` (13): array shape,
  NULL positions, and mixed-kind packing.
- `reject_migration_run_update` (23) and `reject_migration_boundary_update` (14):
  the trigger tests reject updates, but the individual OR-chain sub-branches are
  not separately measured.
- `synthetic_chunk_boundary_values` (9), `render_block_chunk_sql` (7),
  `primary_key_attributes` (10), and `primary_key_columns` (0): covered by
  focused tests, but not branch-instrumented.
- `scan_sql_lexical` (44), `mask_sql_non_code` (6) and `assert_single_statement` (12): lexical SQL
  guards covered by focused edge-case tests, but the character/state-machine
  branches are not branch-instrumented.

## Suggested next tests

1. **Branch tracing for the render/scheduling routines.** A test-only audit
   table or a PL/pgSQL coverage tool would turn the "unmeasured" rows into
   measured ones; `plpgsql_check` cannot do this.
2. **Low-level fault injection** for the cancellation/drain
   cancel/wait/detach exception handlers, if those safety nets are considered
   worth measuring.
3. **Per-column trigger tests** if the individual OR-chain sub-branches in
   `reject_migration_run_update` and `reject_migration_boundary_update` need
   explicit evidence beyond the current immutable-column tests.
4. **Notice-text capture** for the differing `chunk_by` resume if the message
   itself is part of the contract; the current test proves the stored strategy
   wins but does not capture the notice.

## Caveat

This matrix is evidence of test presence, not proof of full coverage. Without
branch instrumentation, the exact set of unexecuted branches in
`render_prepared_chunk_sql`, `run_migration_chunks`, and the other
high-complexity routines remains unknown. The gaps listed above were identified
from the source and test names and are now covered by targeted tests, except for
the remaining defensive handler family.
