package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * V46 (#147) : index de lecture du graphe d'une chaîne, {@code chain_step(chain_id)} et
 * {@code chain_dependency(chain_step_id)}, {@code (depends_on_step_id)}. Sans eux, chaque lecture des étapes ou des
 * dépendances d'une chaîne parcourait la table entière (profil du 21/11/2026 à ~100 000 jobs : 107 512 et 149 784 lignes
 * à chaque fois, ~2,4 millions de lignes lues par seconde). Sous PostgreSQL, {@code CREATE INDEX CONCURRENTLY} ne bloque
 * pas les écritures du moteur pendant la construction ; il ne peut pas tourner dans une transaction, d'où cette migration
 * Java hors transaction (comme V38). Sous H2 (tests), index ordinaires.
 */
public class V46__IndexEtapesDependances extends BaseJavaMigration {

    private static final String[][] INDEX = {
            {"idx_chain_step_chain", "chain_step", "chain_id"},
            {"idx_chain_dependency_step", "chain_dependency", "chain_step_id"},
            {"idx_chain_dependency_depends_on", "chain_dependency", "depends_on_step_id"},
    };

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
            for (String[] index : INDEX) {
                if (postgres && invalide(connexion, index[0])) {
                    s.execute("DROP INDEX CONCURRENTLY IF EXISTS " + index[0]);
                }
                s.execute(mode + index[0] + " ON " + index[1] + " (" + index[2] + ")");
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
