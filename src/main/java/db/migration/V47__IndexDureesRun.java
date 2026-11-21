package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * V47 (#147) : remplace {@code idx_run_job_status_ended (job_id, status, ended_at, id)} (V7), réécrit à chaque changement
 * de statut d'un run (271 Mo, ~6 index réécrits par transition au test de charge du 21/11/2026), par :
 * <ul>
 *   <li>{@code idx_run_job (job_id)} : la colonne ne change jamais, l'index n'est écrit qu'à la création du run ; il sert
 *   les contrôles d'existence par job (suppression, jobs partagés) et les requêtes des agents ;</li>
 *   <li>{@code idx_run_duree_job (job_id, ended_at DESC, id DESC) WHERE status = 'DONE_OK' AND forced = false} : la durée
 *   prévue ({@code RunRepository.findRecentBornes}), écrit une seule fois, quand le run réussit.</li>
 * </ul>
 * Sous PostgreSQL : {@code CONCURRENTLY} hors transaction (comme V38, V46), index invalide recréé, rejouable. Sous H2
 * (tests), qui ne connaît pas les index partiels : index ordinaires de mêmes noms.
 */
public class V47__IndexDureesRun extends BaseJavaMigration {

    @Override
    public boolean canExecuteInTransaction() {
        return false;
    }

    @Override
    public void migrate(Context context) throws Exception {
        appliquer(context.getConnection());
    }

    public static void appliquer(Connection connexion) throws SQLException {
        boolean postgres = connexion.getMetaData().getDatabaseProductName().toLowerCase().contains("postgres");
        try (Statement s = connexion.createStatement()) {
            if (postgres) {
                creer(connexion, s, "idx_run_job", "CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_run_job ON run (job_id)");
                creer(connexion, s, "idx_run_duree_job", "CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_run_duree_job"
                        + " ON run (job_id, ended_at DESC, id DESC) WHERE status = 'DONE_OK' AND forced = false");
                // les remplaçants existent et sont valides : l'ancien peut partir sans laisser de requête sans index
                s.execute("DROP INDEX CONCURRENTLY IF EXISTS idx_run_job_status_ended");
            } else {
                s.execute("CREATE INDEX IF NOT EXISTS idx_run_job ON run (job_id)");
                s.execute("CREATE INDEX IF NOT EXISTS idx_run_duree_job ON run (job_id, ended_at, id)");
                s.execute("DROP INDEX IF EXISTS idx_run_job_status_ended");
            }
        }
    }

    /** Un {@code CREATE INDEX CONCURRENTLY} interrompu laisse un index INVALID que {@code IF NOT EXISTS} ne recrée pas. */
    private static void creer(Connection connexion, Statement s, String nom, String ddl) throws SQLException {
        if (invalide(connexion, nom)) {
            s.execute("DROP INDEX CONCURRENTLY IF EXISTS " + nom);
        }
        s.execute(ddl);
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
