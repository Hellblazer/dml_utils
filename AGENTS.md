# AGENTS.md

## Project

This is a Java project for PostgreSQL DML tooling.

Primary technologies:

- Java 25
- Maven
- PostgreSQL
- jOOQ
- Liquibase
- JUnit 5
- Testcontainers

## Repo state

Single-module Maven project: `dml_utils` carries the Liquibase-managed schemas,
jOOQ codegen and tests. CI: GitHub Actions (`.github/workflows/maven.yml`) runs
`./mvnw clean verify` on pull requests to
`main`.

- `scripts/` is a git submodule of `eyupmiduck/workflow_library` (the shared
  build/dev shims: the custom PostgreSQL image, the local-DB scripts, the
  release script). Run `git submodule update --init` after cloning. Keep the
  submodule commit and the reusable-workflow `uses:` SHA in step.
- ddl_utils is consumed as the versioned `io.github.eyupmiduck:ddl_utils` Maven
  artifact (`ddl-utils.version`), not a submodule. dml_utils assumes
  ddl_utils is installed in the same database: future `dml_utils_data` column and
  constraint changes must use ddl_utils' lock-aware helpers (for example
  `ddl_utils.add_column`) instead of a raw `ALTER TABLE`. The build unpacks the
  changelog from the artifact at `initialize` into
  `target/classes/db/changelog-install/ddl-utils` for the test suite and jOOQ
  codegen; the local development stack (`scripts/postgres/migrate.sh`) and the
  benchmark (`benchmark/setup.sh`) reuse that unpacked tree. It is used only by
  that test/codegen/local tooling and is not part of the published jar.
- Root `pom.xml`: parent POM (`dml-utils-parent`); all dependency and plugin
  versions are pinned here in `dependencyManagement` / `pluginManagement`.
- `dml_utils/`: the main module; base package
  `io.github.eyupmiduck.dmlutils`.
    - Liquibase changelogs: `src/main/resources/db/changelog/`
      (`db.changelog-master.xml` includes `changes/changes.xml`, which holds the
      schema/table changesets; forward SQL lives in `changes/sql_changes/`,
      rollback SQL in `changes/rollback/`). `changes/functions.xml` holds one
      changeset per routine (one `createProcedure` plus its rollback), with one
      file per routine under `changes/functions/<schema>/` and rollback bodies
      under `changes/functions-rollback/<schema>/`. `changes/functions/README.md`
      lists each routine's signature and purpose. `changes/triggers.xml` mirrors
      that layout for table triggers: one changeset per trigger (one `sqlFile`
      plus its rollback), with one file per trigger under
      `changes/triggers/<schema>/` and rollback bodies under
      `changes/triggers-rollback/<schema>/`. The schemas are layered:
      `dml_utils` is the caller-facing API, `dml_utils_lib` is the engine (generic helpers plus the internal routines
      that populate and process
      boundaries), and `dml_utils_data` is the data layer (the shared domains,
      the `migration_key` composite type and the migration tables). Dependencies
      point downward (`dml_utils` -> `dml_utils_lib` -> `dml_utils_data`);
      nothing lower references a schema above it.
    - jOOQ classes are generated at build time into
      `target/generated-sources/jooq` by
      `testcontainers-jooq-codegen-maven-plugin`, which starts a real
      PostgreSQL container and applies the Liquibase changelog. **Docker must be
      running for `./mvnw verify`.** Plugin 0.0.4 is old: the module POM
      overrides its bundled Testcontainers and jOOQ — keep those overrides.

## Useful commands

- Everything: `./mvnw verify`
- One module: `./mvnw -pl dml_utils -am verify` (`-am` is required — reactor
  deps are not installed)
- One test: `./mvnw -pl dml_utils -am test -Dtest=DomainTest`
- Lint SQL only: `.venv/bin/sqlfluff lint dml_utils/src/main/resources/db/changelog`
- Auto-fix SQL style: `scripts/sqlfluff-fix.sh` (uses the repo's `.venv`)
- Lint the changelog semantics only (skip SQLFluff): `./mvnw -pl dml_utils -am verify -Dskip.sqlfluff`
- Skip the changelog linter only: `./mvnw verify -Dskip.liquibase-linter`
- Simulate a release deploy locally (file repo, no credentials):
  `./mvnw -Drevision=1.2.3 -DaltDeploymentRepository=local::file:/tmp/m2 deploy`

## Releases

- Versioning is CI-friendly: the root POM declares `<revision>` and uses
  `flatten-maven-plugin` (`resolveCiFriendliesOnly`), and each module's
  `<parent>` version is `${revision}`. `flatten` resolves it in the installed/
  deployed POM. A release does not edit the POM: the tag is the version source
  of truth. After a release, the `Release` workflow opens an automated
  follow-up PR (the reusable `bump-snapshot` input) that bumps the single
  `<revision>` line to the next patch snapshot, so local builds stay current.
  That PR is opened with the `RELEASE_TOKEN` secret (a PAT or GitHub App token
  with `contents` and `pull-requests` write); the default `GITHUB_TOKEN` is not
  used because GitHub suppresses workflow runs for events it creates, which
  would leave the PR without the required checks.
- The previous-release upgrade test is `BaselineUpgradeTest`. It resolves the
  latest published release strictly below the current revision, applies it, then
  the current changelog, and compares the two catalogs. It is enabled in the
  normal `verify` gate; disable it only while a baseline is edited in place, and
  re-enable it after the replacement release. Do not delete the shared upgrade
  support, `UPGRADE_CONFIGURATION` or the `upgrade.current.version` property.
  Any later in-place schema edit repeats the disable -> baseline release ->
  re-enable cycle.
- A release is a `v<version>` tag pushed to `main`. The `Release` workflow (`.github/workflows/release.yml`) derives the
  version from the tag (`-Drevision=${tag#v}`), runs the full `verify` gate, deploys to GitHub
  Packages, then creates the GitHub Release. Do not tag a commit that CI has
  not built green. Cut one with `scripts/cut-release.sh <version>`, which
  refuses anything but a clean, up-to-date `main` and a version newer than the
  greatest existing tag.
- The parent POM and `dml_utils` are published.

## Development principles

- Prefer simple, explicit Java over unnecessary abstractions.
- Use modern Java 25 features where they improve readability.
- Keep methods small and focused.
- Avoid adding dependencies unless there is a clear benefit.
- Do not introduce frameworks unless specifically requested.
- Follow the existing project structure and conventions.

## Maven

- Always use the Maven Wrapper:
  `./mvnw`
- Do not assume a globally installed Maven version.
- Changes should pass:
  `./mvnw verify`
- `mvnw` is the upstream Maven Wrapper script; keep it in sync with upstream
  rather than patching it. Its download path checks `distributionSha256Sum`
  from `.mvn/wrapper/maven-wrapper.properties` when set, and it refuses a
  non-HTTPS `distributionUrl`; leave that pin in place so the wrapper cannot be
  silently repointed at an unverified artifact.

## PostgreSQL

- Target PostgreSQL unless explicitly told otherwise.
- Prefer PostgreSQL-native solutions over database-portable abstractions.
- SQL must be safe for production-sized databases.
- Consider locking, transaction boundaries, concurrency, and failure recovery.
- Avoid operations that unnecessarily require long ACCESS EXCLUSIVE locks.
- Do not assume small tables.
- **Every table has `created_at` and `updated_at`.** Both are
  `timestamptz NOT NULL DEFAULT now()`; never `timestamp without time zone` and
  never a different column name. Attach the shared
  `dml_utils_data.set_updated_at()` trigger (`BEFORE UPDATE ... FOR EACH ROW`) to the
  table so `updated_at` is refreshed on every `UPDATE` regardless of the caller;
  a caller must not have to set it, and must not be able to bypass it. Create a
  table and add its `BEFORE UPDATE ... FOR EACH ROW` trigger as a new changeset
  in `changes/triggers.xml` with its body under `changes/triggers/<schema>/` (the
  shared function already exists). The migration tables are the reference
  implementation for the columns (`changes/sql_changes/007-create-migration-tables.sql`)
  and the triggers (`changes/triggers/dml_utils_data/`).
- **Every object has a comment.** Add a `COMMENT ON` for each schema, table,
  column, domain, function and procedure, describing what it is for. Comment a
  function or procedure at the end of the `.sql` file that creates it; comment
  every other object right after the statement that creates it, in the same
  changeset. Routine comments use the short form (`schema.name`); include the
  argument types only when the routine name is overloaded.

## Partition-wise chunking

- `i_partition_wise` is a modifier on `run_migration_chunks`,
  `populate_migration_boundaries` and `resolve_migration_run`, not a
  `chunking_strategy` value: `primary_key`, `ordered_key` and `blocks` are
  applied inside each leaf. Type it with `dml_utils_data.non_null_boolean`.
- Supported parents are declarative partitioned tables (range, list, hash and
  multi-level). Leaves must be ordinary tables; foreign-table leaves and
  non-partitioned parents are rejected. A `blocks` run requires each leaf to be
  a plain heap. An ordered key is the parent's unique btree index; every storage
  leaf's matching child index is validated through multi-level index
  inheritance.
- The run's `dml_utils_data.migration_run_leaf` manifest is the contract: a
  deterministic leaf order (partition bound, then schema, name, OID under
  `COLLATE "C"`), identity snapshot, state, boundary count and high-water key.
  The deparsed bound is pinned to session-independent GUCs (`TimeZone`,
  `DateStyle`, `IntervalStyle`, `extra_float_digits`,
  `standard_conforming_strings`, `bytea_output`, `lc_monetary`) in both
  `leaf_partitions` and `assert_live_leaf_matches_manifest`; pin any new
  GUC that changes the text when a bound type is added.
  It is committed before any boundaries. An empty leaf is a row with
  `boundary_count = 0`. A parent with no leaves at all snapshots an empty
  manifest and records `migration_run.manifest_snapshotted_at` anyway, so it is
  distinguishable from a run that never took a manifest and finalizes with 0
  chunks.
- Calculation is one leaf per committed worker transaction, serialized by the
  run-keyed advisory lock; a failed leaf is marked `failed` with its SQLSTATE
  and the earlier leaves stay. Re-running the same label resumes at the first
  pending/failed leaf. Finalization writes the single terminal boundary and the
  totals idempotently.
- A changed leaf set, identity, bound, or per-leaf blocks filepath raises
  `55000` before calculation/processing continues; do not reconcile or mix
  trees, archive and start a new run. Detach/attach a partition only while no
  partition-wise run is active.
- The public `explain_*` calls are not partition-wise yet; the renderer accepts
  a leaf, so plan checks pass the leaf's schema/name.

## PL/pgSQL

- **Prefer stored functions over stored procedures.** Functions cannot
  `COMMIT`/`ROLLBACK` or manage transactions, so transaction control can never
  leak into code that must run inside the caller's transaction. Use a procedure
  only when an operation genuinely needs several statements with a `COMMIT`
  between them.
- Prefix input arguments with `i_`, output arguments with `o_`, and local
  variables with `l_`. Use `snake_case` for object names, arguments, and
  variables.
- Never select `*` in a routine (including `alias.*` and `table.*`). List every
  column explicitly, for both `INTO` targets and `RETURN QUERY`; a schema change
  must not silently change a routine's result or assignment.
- When one routine calls another, pass arguments **by name**
  (`dml_utils_lib.some_helper(i_x => ..., ...)`) rather than positionally, so
  reordering or inserting a parameter cannot silently rebind values.
- One routine per `.sql` file, grouped by the schema that owns it: functions in
  `dml_utils/src/main/resources/db/changelog/changes/functions/<schema>/<name>.sql`,
  rollback bodies in `.../changes/functions-rollback/<schema>/<name>-rollback.sql`,
  named `snake_case` without an `NNN-` prefix. `changes/functions.xml` contains
  one changeset per routine, with the id `function-<schema>.<name>` (one
  `createProcedure` plus its rollback). The schema is part of the id because the
  same routine name can exist in more than one schema.
  Overloads of one routine (same schema and name, different signature) share a
  single changeset.
- One trigger per `.sql` file, grouped by the schema of the table it is on:
  `.../changes/triggers/<schema>/<name>.sql`, rollback bodies in
  `.../changes/triggers-rollback/<schema>/<name>-rollback.sql`, named
  `snake_case` without an `NNN-` prefix. `changes/triggers.xml` contains one
  changeset per trigger, with the id `trigger-<schema>.<name>` (one `sqlFile`
  plus its rollback). Use `CREATE OR REPLACE TRIGGER` (PostgreSQL 14+) so the
  changeset is re-runnable without dropping the trigger first.
- Load a routine with the `createProcedure` change type and an external body:
  `<createProcedure path="functions/<schema>/<name>.sql" relativeToChangelogFile="true"/>`.
  Liquibase has no `createFunction` change type, so functions use
  `createProcedure` too; the `path` attribute keeps SQL out of the XML.
- `CREATE OR REPLACE` only replaces a routine with an identical signature.
  Nothing is deployed yet, so a signature change is made in place: edit the
  routine file and let `CREATE OR REPLACE` define the one current signature. Do
  not add `DROP FUNCTION IF EXISTS <old signature>;` guards or other
  compatibility changesets — a fresh database (and every test and CI database)
  defines only the new signature.
- **Every argument that must not be NULL is typed with a `dml_utils_data` domain,
  not the base type.** Use `non_null_text` for identifiers, names and required messages (including a SQLSTATE that must
  be present); `non_null_bigint` for ids; `non_negative_bigint` for a
  boundary number (0 is valid); `positive_integer`/`positive_bigint` for sizes and
  ordinals; `non_negative_integer` for a permitted zero (a delay); `non_null_oid`
  for catalog OIDs; `non_null_boolean` for flags; `non_null_timestamptz` for
  timestamps. The domain then fails a NULL or invalid value at the call with a
  check-constraint violation (`23514`), so do not repeat that check with a manual
  `IS NULL` guard. Keep an explicit guard only for a bound the domain cannot
  express (for example an upper limit), and let the domain own the NULL/blank or
  sign check.
- **An array argument whose elements must not be NULL is typed with a domain over
  the array**, not with a per-element guard in each routine (for example
  `dml_utils_data.non_null_element_integer_array`, which also pins the
  one-dimensional, lower-bound-1 shape). The domain then fails a NULL or
  misplaced element at the call with `23514`. Cross-array rules (equal length,
  parallel pairs) stay as explicit guards, because a domain cannot express them.
- **Keep the plain base type only for an argument where NULL is a documented
  sentinel**, and say so in the routine's COMMENT and the functions README. The
  current sentinels are: an optional filter (NULL means no filter), an optional
  ordered-key index name (NULL means the strategy is not `ordered_key`), an
  optional recorded filepath (NULL means a key run, nothing to compare), an
  optional leaf ordinal (NULL means the first leaf), an optional wait timeout (NULL means wait indefinitely), and the
  worker error SQLSTATE/message that are
  normalized from NULL or blank to a fallback.
- A signature change is made in place, and the same argument list must be updated
  in the routine file, its rollback `DROP`, the
  `999-grant-privileges.sql`/rollback `REVOKE`/`GRANT` entries, and the routine's
  signature block in the functions README. The `COMMENT ON FUNCTION` uses the
  short `schema.name` form (no argument list) for every non-overloaded routine,
  so it needs no update; list the argument types only for an overloaded name.
- Assigning a domain argument to a base-type local (for example
  `l_delay integer := i_delay;`) trips `plpgsql_check`'s "target type is different
  type than source type" performance warning; cast explicitly (`i_delay::integer`) or type the local with the domain.
- Do not wrap the `chunking_strategy` enum in a domain: jOOQ's generated
  `Domains` -> enum -> schema class -> tables -> `Domains` initialisation cycle
  fails at class load (the same reason composite types are not wrapped). Keep the
  plain enum type and reject a NULL strategy explicitly.
- Use `SECURITY INVOKER` (the default). A routine must never require callers to
  hold privileges beyond what they would need to run its SQL directly: if a
  caller could run the statement itself, calling the routine must just work.
  Use `SECURITY DEFINER` only when a caller genuinely must perform an operation
  it lacks privileges for, and then pin a safe `search_path` and grant `EXECUTE`
  explicitly (revoking it from `PUBLIC`).
- **Intentional design: routines are not an authorization boundary.** The API is
  `SECURITY INVOKER` on purpose, so a routine executes with the caller's
  privileges and can do nothing the caller could not do by running its SQL
  directly. Consequently the routines deliberately do *not* verify the caller's
  privileges, and a helper that executes caller-supplied SQL (for example
  `run_migration_worker`) is safe precisely because it is no more privileged
  than the caller's own statements — it is not a sandbox. `dml_utils_caller`
  receives only the `EXECUTE`/`USAGE`/DML grants it needs for that, via
  `999-grant-privileges.sql`; least privilege is enforced by that explicit grant
  set and by `ALTER DEFAULT PRIVILEGES`, not by per-call privilege checks.
- Never build dynamic SQL by concatenating values. Quote identifiers with
  `format('... %I ...', ...)` and literals with `%L`, and reject input that
  cannot be safely parameterized (for example a fragment with multiple
  statements or a comment).
- Schema-qualify objects or set `search_path` explicitly so a routine behaves
  the same regardless of the caller's `search_path`.
- Routines run inside the caller's transaction: use `SET LOCAL` for
  transaction-scoped settings and never assume state survives a rollback.
- **The runner requires READ COMMITTED.** `run_migration_chunks`,
  `run_function_over_table`, `run_migration_worker`, `resolve_migration_run`,
  `sleep_between_migration_chunks` and `calculate_migration_run_boundaries` call
  `dml_utils_lib.assert_read_committed()` first. They observe state that
  `pg_background` workers commit autonomously (run creation, leaf calculation)
  and poll the run row for pause/cancel, so a REPEATABLE READ or SERIALIZABLE
  snapshot would stay stale; a non-READ COMMITTED caller fails with `0A000`
  instead.
- **Worker loops must not hold a portal across `COMMIT`.** The long-lived worker
  issues single-row queries per iteration, keeps `COMMIT` outside blocks with an
  `EXCEPTION` clause, and commits between 100 ms sleep slices; it also disables
  `statement_timeout` for its session, while the launching coordinator pins
  `statement_timeout = 0` transaction-locally around `pg_background_launch` so
  the worker's single top-level `CALL` inherits it. `lock_timeout` remains
  inherited and applies per lock wait.

## Liquibase

- Database schema changes must be implemented through Liquibase.
- Changesets should be small and focused.
- **Do not embed SQL in XML.** Put SQL in a `.sql` file and reference it with
  `<sqlFile path="..." relativeToChangelogFile="true"/>` (also for
  `<rollback>`). Add each changeset as a `<changeSet id="NNN-description">`
  entry in `dml_utils/src/main/resources/db/changelog/changes/changes.xml`,
  with forward SQL in `changes/sql_changes/NNN-description.sql` and rollback
  SQL in `changes/rollback/NNN-description-rollback.sql`. Stored routines are
  the exception: they use the `createProcedure` change type with a `path` to a
  per-routine `.sql` file (see the PL/pgSQL section). Triggers follow the same
  per-object layout: one `.sql` file per trigger under
  `changes/triggers/<schema>/`, referenced by `<sqlFile path="...">` from
  `changes/triggers.xml`, with the drop in `changes/triggers-rollback/<schema>/`.
  The validator (`liquibase-validation`) exempts `triggers/` and
  `triggers-rollback/` from the `NNN-` file-name rule, like `functions/`.
- Prefer changes that are safe to deploy against a live database.
- Consider rollback and idempotency where appropriate.
- Do not modify an already-deployed changeset unless explicitly instructed.
- Liquibase's tracking tables are kept out of the application schemas: they live
  in a dedicated `liquibase` schema as `dml_utils_databasechangelog` and
  `dml_utils_databasechangeloglock`. Every entry point sets this — the jOOQ
  codegen plugin (`dml_utils/pom.xml`), `PostgresTestBase`, and the CLI flags in
  `scripts/compose.yaml` — and the custom image's init script (`scripts/postgres/roles.sql`) creates the schema, because
  Liquibase does not.
- SQLFluff (`.sqlfluff`, a symlink to `scripts/.sqlfluff`, dialect `postgres`)
  lints the changelog `.sql` files during `verify` via `exec-maven-plugin`.
  Requires `sqlfluff` on PATH (use the repo's `.venv`); skip with
  `-Dskip.sqlfluff`.
- The Liquibase changelog linter (`liquibase-validation`) also runs during
  `verify` over the changelog directory. It applies rules that need both the SQL
  and the changeset attributes (for example a statement PostgreSQL forbids in a
  transaction must be in a `runInTransaction="false"` changeset and be that
  changeset's only statement), which SQLFluff and plpgsql_check cannot see.
  Configure it in `dml_utils/.liquibase-linter.yml`; accept known findings in
  `dml_utils/.liquibase-linter-whitelist.yml` (fail-closed: an unaccepted
  finding and a stale whitelist entry both fail the build); skip with
  `-Dskip.liquibase-linter`. A separate `Changelog linter` workflow uploads the
  same run as SARIF to GitHub code scanning; `verify` remains the gate.
- The hygiene rules are on by default: a routine changeset must set
  `runOnChange`, a `CREATE TRIGGER` must be `CREATE OR REPLACE TRIGGER`
  (PostgreSQL 14+), a changeset needs a non-blank author, a numbered changeset's
  file paths must match its id, an id/author/file identity must be unique, a
  routine body must not use `SELECT *` or transaction control, and routine
  parameters/locals use the `i_`/`o_`/`io_`/`l_` prefixes. The two opt-in
  production-safety rules are enabled in `.liquibase-linter.yml`:
  `require-not-valid-constraint` and `require-if-exists-on-drop`.

## jOOQ

- Use jOOQ's type-safe DSL for database access. Use the generated table and
  routine classes for every changelog-defined table, view, function and
  procedure; do not hand-write SQL for an object jOOQ generates.
- Do not duplicate database schema definitions in Java.
- Raw SQL is reserved for what the DSL cannot express clearly:
    - DDL (`CREATE`, `ALTER`, `DROP`, `TRUNCATE`) and schema or extension setup;
    - `pg_catalog` and `information_schema` introspection;
    - session settings, locks and privileges (`SET`, `LOCK`, `GRANT`, `REVOKE`);
    - deliberately malformed input that exercises an error path, and PostgreSQL
      features with no clear jOOQ equivalent (for example `generate_series` or
      interval arithmetic).
- For dynamically named test fixtures, use `DSL.table(DSL.name(...))` and
  `DSL.field(...)` where it keeps the statement clear; a raw statement is
  acceptable when the fixture is simpler that way. Keep any raw SQL local to
  the fixture.
- The generated convenience facades can trip `-Werror` or fail at class
  initialisation:
    - `dml_utils/pom.xml` sets `globalUDTReferences=false`: the generated `UDTs`
      facade calls a static factory through an instance field, which `-Werror`
      rejects. The UDT type and record are still generated (for example
      `...jooq.dml_utils_data.udt.records.MigrationKeyRecord`).
    - `dml_utils/pom.xml` excludes `non_null_element_*_array` from codegen:
      jOOQ 3.21 cannot model a domain over an array (it emits `SQLDataType.OTHER`
      and generates `Domain<Object>`, which does not compile against the domain's
      `Domain<T[]>`). A routine taking one falls back to `Object` parameters, and
      `deprecationOnUnknownTypes=false` keeps those from being marked
      `@Deprecated` under `-Werror`. ddl_utils uses the same workaround for its
      array domains.
    - Do not wrap a composite type that a table in the same schema uses in a
      domain. The generated `Domains` -> UDT -> schema class -> tables ->
      `Domains` initialisation cycle throws during class loading.
      `dml_utils_data.migration_key` is a bare composite type, and its "at least
      one populated array" rule is a table check constraint (`migration_boundary_key_check`). It packs a boundary's
      primary-key value
      as position-aligned arrays, one per key kind, so a primary key of one to
      four columns is supported.

## Testing

- Use JUnit 5.
- Integration tests must use Testcontainers where a real PostgreSQL database
  is required.
- Do not replace PostgreSQL integration tests with H2 or another database.
  This also applies to tooling: no H2 anywhere, including jOOQ code
  generation (do not use jOOQ's offline `LiquibaseDatabase`/H2 simulation).
- Tests should be deterministic and independent.
- Database tests must extend `PostgresTestBase` (in `dml_utils` test
  sources). It shares one PostgreSQL container, applies the Liquibase
  changelog once to a template database, and gives each test class a private
  database cloned with `CREATE DATABASE ... TEMPLATE ...` (fast, isolated
  data). Use the inherited `dsl` (jOOQ); do not run Liquibase or start
  containers in individual tests.
- The project values are the single `PostgresTestBase.PROFILE` (`ProjectProfile`)
  value (and `UPGRADE_PROFILE` for the previous-release test): the container/
  changelog `CONFIGURATION`, the managed/application/routine schemas, the caller
  role, the rollback directories, the round-trip schemas and the installed
  ddl_utils baseline. Return it from `projectProfile()` in the base, every
  contract subclass and the upgrade test (`BaselineUpgradeTest`) instead of
  overriding the individual accessors. A contract subclass that needs the
  container must override `projectProfile()`; the library defaults do not know
  the project's roles or image.
- A test whose shape already exists as a contract inherits it rather than
  copying the body: `ChangelogLinterContract`, `ChangelogNamingContract`,
  `ChangelogSqlFilesContract`, `ChangelogLayoutContract`, `TrackingTablesContract`,
  `CommentContract`, `AuditColumnsContract`, `PlpgsqlCheckContract`,
  `RollbackSignatureContract`, `RoutineSignatureContract`,
  `RoutineDocumentationContract`, `PrivilegeContract`, `RoutineSecurityContract`,
  `SchemaLayeringContract`, `RoutineFileContract`,
  `ChangelogRoundTripContract`, `ChangelogReapplyContract` and `UpgradeContract`.
  Supply only the project profile and the project-specific allow-lists (for
  example `allowedSecurityDefiners()`, `catalogRoutines()` or
  `applicationTypes()`).
  `SchemaLayeringContract` defaults to the managed schemas ordered highest to
  lowest; override `schemaLayers()` when they are not in dependency order.
- `ChangelogRoundTripContract` and `ChangelogReapplyContract` are live
  Testcontainers tests: they create a scratch database per contract class, apply
  the plain production master, roll it back or re-apply it, and compare the
  catalog. The staged ddl_utils changelog is applied as a baseline outside the
  dml_utils rollback. They run in `verify`, not in the per-change unit-test loop.
- Read classpath SQL through `TestResources` (one resource, or every `.sql`
  file in a directory) instead of re-implementing the stream handling.
- Every test class and test method must have Javadoc describing the behavior
  it verifies.
- Prefer testing observable behavior rather than implementation details.
- Add regression tests when fixing bugs.
- Drive the routines over the shared **test fixtures**, not tables created ad
  hoc in each test. The fixtures are Liquibase-managed in
  `src/test/resources/db/changelog-fixtures/` (their own changelog, never part
  of the production master), applied to the template database and granted to
  `dml_utils_test`. A second, test-scoped codegen execution (`generate-jooq-fixtures`)
  generates their jOOQ classes into `target/generated-test-sources/jooq`
  (package `...jooqfixtures`), which compile into the test classpath only. Add a
  fixture table there (one per shape the tests need) rather than calling
  `CREATE TABLE` in a test, and reset it with `truncate` between tests.
- The routines are statically analysed with the `plpgsql_check` extension (`PlpgsqlCheckTest`). It is compiled into the
  custom image, created in the
  template database, and available in dev databases via
  `scripts/postgres/roles.sql`; keep the routines free of its warnings.

## Before completing a change

1. Review the diff.
2. Remove unnecessary code and imports.
3. Check for accidental API or schema changes.
4. Run relevant tests.
5. Run `./mvnw verify`.
6. Report any tests that could not be run.

## Git

- Never commit directly to `main`.
- Work on a feature branch.
- Keep commits focused.
- Do not commit generated build output, secrets, credentials, or local IDE files.
- Never merge a pull request without explicit approval. Open the PR, wait for
  CI and review, then ask; do not merge it yourself.
