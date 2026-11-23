package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Retire les clés étrangères de {@code production_variable.production_id} et {@code webhook_appel.production_id}
 * vers {@code production}. En mode redis, la production n'est dans postgres qu'après archivage : ces colonnes
 * désignent une production du magasin d'exécution. Colonnes, NOT NULL et index sont conservés ; l'intégrité est
 * assurée par l'application (la suppression d'une production supprime ses variables d'entrée et détache ses appels
 * de webhook : PurgeRetention, ChainController, ProductionsAnticipees).
 *
 * <p>Migration Java : le nom de la contrainte est généré (production_variable_production_id_fkey sur PostgreSQL,
 * CONSTRAINT_xx sur H2) ; on le retrouve par les métadonnées JDBC, donc le même code sert aux deux bases.
 */
public class V49__webhook_sans_cle_production extends BaseJavaMigration {

    @Override
    public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        retirer(c, "production_variable");
        retirer(c, "webhook_appel");
    }

    private static void retirer(Connection c, String table) throws Exception {
        List<String> noms = new ArrayList<>();
        String schema = c.getSchema();
        for (String t : new String[]{table, table.toUpperCase()}) {
            try (ResultSet rs = c.getMetaData().getImportedKeys(null, schema, t)) {
                while (rs.next()) {
                    if ("production".equalsIgnoreCase(rs.getString("PKTABLE_NAME"))
                            && "production_id".equalsIgnoreCase(rs.getString("FKCOLUMN_NAME"))
                            && rs.getString("FK_NAME") != null && !noms.contains(rs.getString("FK_NAME"))) {
                        noms.add(rs.getString("FK_NAME"));
                    }
                }
            }
        }
        try (Statement s = c.createStatement()) {
            for (String nom : noms) {
                s.execute("ALTER TABLE " + table + " DROP CONSTRAINT \"" + nom.replace("\"", "") + "\"");
            }
        }
    }
}
