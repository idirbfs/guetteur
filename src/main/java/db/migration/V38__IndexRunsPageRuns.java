package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Statement;

/**
 * V38 : index de la page Runs sur la table {@code run} (des millions de lignes) : {@code started_at} (liste) et
 * {@code fin_enregistree_le} (filigrane des cumuls). Sous PostgreSQL, {@code CREATE INDEX CONCURRENTLY} n'arrête pas les
 * écritures du moteur pendant la construction ; il ne peut pas tourner dans une transaction, d'où cette migration Java
 * hors transaction. Sous H2 (tests), index ordinaires.
 */
public class V38__IndexRunsPageRuns extends BaseJavaMigration {

    @Override
    public boolean canExecuteInTransaction() {
        return false;
    }

    @Override
    public void migrate(Context context) throws Exception {
        boolean postgres = context.getConnection().getMetaData().getDatabaseProductName().toLowerCase().contains("postgres");
        String mode = postgres ? "CREATE INDEX CONCURRENTLY IF NOT EXISTS " : "CREATE INDEX IF NOT EXISTS ";
        try (Statement s = context.getConnection().createStatement()) {
            s.execute(mode + "idx_run_started_at ON run (started_at)");
            s.execute(mode + "idx_run_fin_enregistree ON run (fin_enregistree_le)");
        }
    }
}
