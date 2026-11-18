package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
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
        creerIndex(context.getConnection());
    }

    /**
     * Crée les index. Sous PostgreSQL, un {@code CREATE INDEX CONCURRENTLY} interrompu laisse un index INVALID que
     * {@code IF NOT EXISTS} ne recrée pas : un index invalide existant est supprimé (CONCURRENTLY) puis recréé.
     */
    public static void creerIndex(Connection connexion) throws SQLException {
        boolean postgres = connexion.getMetaData().getDatabaseProductName().toLowerCase().contains("postgres");
        String mode = postgres ? "CREATE INDEX CONCURRENTLY IF NOT EXISTS " : "CREATE INDEX IF NOT EXISTS ";
        try (Statement s = connexion.createStatement()) {
            for (String[] index : new String[][]{{"idx_run_started_at", "started_at"}, {"idx_run_fin_enregistree", "fin_enregistree_le"}}) {
                if (postgres && invalide(connexion, index[0])) {
                    s.execute("DROP INDEX CONCURRENTLY IF EXISTS " + index[0]);
                }
                s.execute(mode + index[0] + " ON run (" + index[1] + ")");
            }
        }
    }

    private static boolean invalide(Connection connexion, String index) throws SQLException {
        try (PreparedStatement ps = connexion.prepareStatement("select not i.indisvalid from pg_index i"
                + " join pg_class c on c.oid = i.indexrelid where c.relname = ?")) {
            ps.setString(1, index);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }
}
