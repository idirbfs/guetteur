package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;

/**
 * Index trigramme (extension {@code pg_trgm}) des colonnes de la recherche globale ({@code RechercheService}) et de la
 * recherche paginée des jobs. Migration Java parce que le SQL est propre à PostgreSQL : sur H2 (tests) elle ne fait rien,
 * sur PostgreSQL elle crée l'extension puis les index GIN.
 *
 * <p>Les expressions indexées sont celles du service, à l'identique ({@code translate(lower(col), accents, sans accents)} ;
 * {@code lower(col)} pour les jobs paginés) : sans cela le planificateur n'utiliserait pas l'index. Les littéraux sont
 * recopiés ici (une migration ne change plus) ; {@code RechercheVolumePostgresTest} vérifie par EXPLAIN que l'index sert.
 *
 * <p>Si l'extension n'est pas disponible ou si le rôle n'a pas le droit de la créer, la migration est ignorée avec un
 * message : la recherche reste correcte, seulement sans index (balayage séquentiel).
 */
public class V24__index_recherche_trigramme extends BaseJavaMigration {

    private static final String ACCENTS = "àáâãäåçèéêëìíîïñòóôõöùúûüýÿœæÀÁÂÃÄÅÇÈÉÊËÌÍÎÏÑÒÓÔÕÖÙÚÛÜÝŒÆ";
    private static final String SANS_ACCENT = "aaaaaaceeeeiiiinooooouuuuyyoaaaaaaaceeeeiiiinooooouuuuyoa";

    private static String normalise(String colonne) {
        return "translate(lower(" + colonne + "), '" + ACCENTS + "', '" + SANS_ACCENT + "')";
    }

    @Override
    public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        if (!"PostgreSQL".equalsIgnoreCase(c.getMetaData().getDatabaseProductName())) {
            return;
        }
        Savepoint avantExtension = c.setSavepoint();
        try (Statement s = c.createStatement()) {
            s.execute("create extension if not exists pg_trgm");
        } catch (SQLException e) {
            c.rollback(avantExtension);
            System.err.println("[V24] extension pg_trgm indisponible (" + e.getMessage().lines().findFirst().orElse("")
                    + ") : index de recherche non créés, la recherche fonctionne sans index.");
            return;
        }
        try (Statement s = c.createStatement()) {
            for (String[] t : new String[][]{{"job", "name"}, {"connexion", "name"}, {"calendar", "name"}, {"variable", "name"}}) {
                s.execute("create index if not exists idx_" + t[0] + "_" + t[1] + "_trgm on " + t[0]
                        + " using gin ((" + normalise(t[1]) + ") gin_trgm_ops)");
            }
            // recherche paginée des jobs (JobRepository.rechercher) : lower(nom) et lower(description)
            s.execute("create index if not exists idx_job_name_lower_trgm on job using gin (lower(name) gin_trgm_ops)");
            s.execute("create index if not exists idx_job_description_lower_trgm on job using gin ((lower(coalesce(description, ''))) gin_trgm_ops)");
        }
    }
}
