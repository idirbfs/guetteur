package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.Statement;

/**
 * V40 : l'audit et le canal temps réel ne dépendent plus de l'ancien regroupement.
 * <ul>
 *   <li>{@code audit_log} gagne {@code environment_code} et {@code chain_id} (sans clé étrangère : l'audit survit à la
 *       chaîne), remplis pour les lignes existantes d'après la cible : {@code chain <id>} (la chaîne), {@code job <id>}
 *       (chaîne propriétaire), {@code production}/{@code run} (chaîne de la production), {@code trigger}/{@code variable}
 *       (chaîne visée), {@code connexion}/{@code calendar}/{@code ressource}/{@code environment} (environnement).
 *       Une ligne restée sans environnement mais portant l'ancien {@code application_code} prend l'environnement de
 *       même code s'il existe, sinon {@code _OLD_} ; sans rien de tout cela elle reste globale (nulle) ;</li>
 *   <li>{@code audit_log.application_code} puis {@code realtime_event.application_code} sont supprimées.</li>
 * </ul>
 * Uniquement des UPDATE ensemblistes (un par forme de cible, aucune ligne chargée en mémoire). Portable H2 / PostgreSQL :
 * pas d'opérateur d'expression régulière ; la cible n'est jamais convertie en nombre sans garde (jointure par
 * comparaison de chaînes, ou {@code CASE} protégé par un test « uniquement des chiffres »). Aucune valeur sensible lue.
 */
public class V40__AuditSansRegroupement extends BaseJavaMigration {

    // Pas de classe imbriquée : le test PostgresMigrationsTest compte les classes V*.class du répertoire de migrations.

    /** Partie de la cible après « type ». */
    private static String suite(String type) {
        return "SUBSTRING(audit_log.target, " + (type.length() + 2) + ")";
    }

    /** Vrai si la suite de la cible est un entier de 1 à 18 chiffres. */
    private static String entier(String type) {
        String x = suite(type);
        String sansChiffres = x;
        for (int d = 0; d <= 9; d++) {
            sansChiffres = "REPLACE(" + sansChiffres + ", '" + d + "', '')";
        }
        return "(" + x + " <> '' AND LENGTH(" + x + ") <= 18 AND " + sansChiffres + " = '')";
    }

    /**
     * Jointure par identifiant : {@code <alias>.id} égal à l'entier de la cible (conversion gardée par {@link #entier}),
     * ce qui permet l'index de clé primaire (une comparaison {@code CAST(id AS VARCHAR) = …} parcourait toute la table
     * pour chaque ligne d'audit : des heures sur 100 000 jobs), puis égalité exacte des chaînes (pas de zéros en tête).
     */
    private static String memeId(String colonne, String type) {
        return colonne + " = CASE WHEN " + entier(type) + " THEN CAST(" + suite(type) + " AS BIGINT) END"
                + " AND CAST(" + colonne + " AS VARCHAR) = " + suite(type);
    }

    private static String cible(String type) {
        return "audit_log.target LIKE '" + type + " %'";
    }

    @Override
    public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        try (Statement s = c.createStatement()) {
            s.execute("ALTER TABLE audit_log ADD COLUMN environment_code VARCHAR(64)");
            s.execute("ALTER TABLE audit_log ADD COLUMN chain_id BIGINT");

            // 1. chaîne visée, par forme de cible (l'identifiant d'une chaîne supprimée est conservé pour « chain »)
            s.execute("UPDATE audit_log SET chain_id = CAST(" + suite("chain") + " AS BIGINT) WHERE "
                    + cible("chain") + " AND " + entier("chain"));
            s.execute("UPDATE audit_log SET chain_id = (SELECT j.chain_id FROM job j WHERE " + memeId("j.id", "job")
                    + ") WHERE " + cible("job"));
            s.execute("UPDATE audit_log SET chain_id = (SELECT p.chain_id FROM production p WHERE " + memeId("p.id", "production")
                    + ") WHERE " + cible("production"));
            s.execute("UPDATE audit_log SET chain_id = (SELECT p.chain_id FROM run r JOIN production p ON p.id = r.production_id"
                    + " WHERE " + memeId("r.id", "run") + ") WHERE " + cible("run"));
            s.execute("UPDATE audit_log SET chain_id = (SELECT CASE WHEN t.target_type = 'JOB'"
                    + " THEN (SELECT j.chain_id FROM job j WHERE j.id = t.target_id) ELSE t.target_id END"
                    + " FROM job_trigger t WHERE " + memeId("t.id", "trigger") + ") WHERE " + cible("trigger"));
            s.execute("UPDATE audit_log SET chain_id = (SELECT v.scope_id FROM variable v WHERE v.scope = 'CHAIN'"
                    + " AND " + memeId("v.id", "variable") + ") WHERE " + cible("variable"));

            // 2. environnement de la chaîne (chaîne supprimée : aucun)
            s.execute("UPDATE audit_log SET environment_code = (SELECT e.code FROM chain c"
                    + " JOIN environment e ON e.id = c.environment_id WHERE c.id = audit_log.chain_id)"
                    + " WHERE chain_id IS NOT NULL");

            // 3. cibles portées par un environnement
            for (String type : new String[]{"connexion", "calendar", "ressource"}) {
                String table = type;
                s.execute("UPDATE audit_log SET environment_code = (SELECT e.code FROM " + table + " x"
                        + " JOIN environment e ON e.id = x.environment_id WHERE " + memeId("x.id", type)
                        + ") WHERE chain_id IS NULL AND " + cible(type));
            }
            s.execute("UPDATE audit_log SET environment_code = COALESCE("
                    + "(SELECT e.code FROM environment e WHERE " + memeId("e.id", "environment") + "),"
                    + "(SELECT e.code FROM environment e WHERE e.code = " + suite("environment") + "))"
                    + " WHERE chain_id IS NULL AND " + cible("environment"));

            // 4. repli sur l'ancien code (environnement de même code, sinon _OLD_)
            s.execute("UPDATE audit_log SET environment_code = CASE"
                    + " WHEN EXISTS (SELECT 1 FROM environment e WHERE e.code = audit_log.application_code)"
                    + " THEN application_code"
                    + " WHEN EXISTS (SELECT 1 FROM environment e WHERE e.code = '_OLD_') THEN '_OLD_' END"
                    + " WHERE environment_code IS NULL AND application_code IS NOT NULL");

            s.execute("ALTER TABLE audit_log DROP COLUMN application_code");
            s.execute("ALTER TABLE realtime_event DROP COLUMN application_code");
            s.execute("CREATE INDEX idx_audit_environment_chain ON audit_log (environment_code, chain_id)");
        }
    }
}
