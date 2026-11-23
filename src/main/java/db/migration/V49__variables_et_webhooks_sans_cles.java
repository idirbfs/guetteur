package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Retire trois clés étrangères : {@code production_variable.production_id} et {@code webhook_appel.production_id}
 * vers {@code production}, et {@code production_variable.run_id} vers {@code run}. En mode redis, productions et runs
 * vivent dans le magasin d'exécution (identifiants à partir de 10^12) : ces colonnes les désignent sans que la
 * ligne existe dans postgres (avant archivage). Colonnes, NOT NULL et index sont conservés ; l'intégrité est assurée
 * par l'application (la suppression d'une production ou d'un run supprime ses variables et détache ses appels de
 * webhook : PurgeRetention, ChainController, ProductionsAnticipees).
 *
 * <p>Migration Java : le nom de la contrainte est généré (…_fkey sur PostgreSQL, CONSTRAINT_xx sur H2) ; on le
 * retrouve par les métadonnées JDBC, donc le même code sert aux deux bases. Chaque clé retirée est journalisée ; une
 * clé attendue absente fait échouer la migration (jamais de succès silencieux).
 */
public class V49__variables_et_webhooks_sans_cles extends BaseJavaMigration {

    private static final Logger log = LoggerFactory.getLogger(V49__variables_et_webhooks_sans_cles.class);

    @Override
    public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        if ("PostgreSQL".equalsIgnoreCase(c.getMetaData().getDatabaseProductName())) {
            // ALTER TABLE prend un verrou exclusif bref sur production et run : ne pas attendre indéfiniment derrière
            // une transaction longue (la migration échoue plutôt que de bloquer le moteur)
            try (Statement s = c.createStatement()) {
                s.execute("SET LOCAL lock_timeout = '10s'");
            }
        }
        retirer(c, "production_variable", "production_id", "production");
        retirer(c, "production_variable", "run_id", "run");
        retirer(c, "webhook_appel", "production_id", "production");
    }

    private static void retirer(Connection c, String table, String colonne, String cible) throws Exception {
        List<String> noms = new ArrayList<>();
        String schema = c.getSchema();
        for (String t : new String[]{table, table.toUpperCase()}) {
            try (ResultSet rs = c.getMetaData().getImportedKeys(null, schema, t)) {
                while (rs.next()) {
                    String nom = rs.getString("FK_NAME");
                    if (cible.equalsIgnoreCase(rs.getString("PKTABLE_NAME"))
                            && colonne.equalsIgnoreCase(rs.getString("FKCOLUMN_NAME"))
                            && nom != null && !noms.contains(nom)) {
                        noms.add(nom);
                    }
                }
            }
        }
        if (noms.isEmpty()) {
            throw new IllegalStateException("V49 : aucune clé étrangère " + table + "." + colonne + " -> " + cible
                    + " à retirer (schéma inattendu)");
        }
        try (Statement s = c.createStatement()) {
            for (String nom : noms) {
                s.execute("ALTER TABLE " + table + " DROP CONSTRAINT \"" + nom.replace("\"", "") + "\"");
                log.info("V49 : clé étrangère {} retirée ({}.{} -> {})", nom, table, colonne, cible);
            }
        }
    }
}
