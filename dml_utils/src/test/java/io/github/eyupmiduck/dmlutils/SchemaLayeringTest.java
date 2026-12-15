package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.changelogvalidator.SchemaLayeringCheck;
import io.github.eyupmiduck.changelogvalidator.testing.ProjectProfile;
import io.github.eyupmiduck.changelogvalidator.testing.SchemaLayeringContract;

import java.util.Set;

/**
 * Checks that no lower dml_utils schema references a higher one:
 * {@code dml_utils} -> {@code dml_utils_lib} -> {@code dml_utils_data}.
 */
class SchemaLayeringTest extends SchemaLayeringContract {

    /**
     * The project profile, whose managed schemas are already in dependency order.
     *
     * @return the dml_utils profile
     */
    @Override
    protected ProjectProfile projectProfile() {
        return PostgresTestBase.PROFILE;
    }

    /**
     * The canonical-key CHECK constraints in {@code dml_utils_data} call
     * {@code dml_utils_lib.migration_key_is_canonical}. That helper is loaded
     * early by the schema changeset because the constraints are created with
     * their tables; the dependency is deliberate and documented in the
     * functions README.
     *
     * @return the accepted constraint-to-function references
     */
    @Override
    protected Set<SchemaLayeringCheck.Reference> allowedReferences() {
        return Set.of(
                new SchemaLayeringCheck.Reference("dml_utils_data",
                        "migration_boundary.migration_boundary_key_check",
                        "dml_utils_lib", "migration_key_is_canonical"),
                new SchemaLayeringCheck.Reference("dml_utils_data",
                        "migration_run_leaf.migration_run_leaf_terminal_canonical_check",
                        "dml_utils_lib", "migration_key_is_canonical"));
    }
}
