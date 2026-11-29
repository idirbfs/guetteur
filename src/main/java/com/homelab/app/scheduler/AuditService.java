package com.homelab.app.scheduler;

import com.homelab.app.domain.AuditLog;
import com.homelab.app.repository.AuditLogRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

/** Journal d'audit des actions opérateur. */
@Service
public class AuditService {

    /**
     * Contexte d'une entrée : environnement et chaîne (application) concernés, tous deux facultatifs. Sans aucun des
     * deux, l'entrée est globale (visible seulement avec {@code GLOBAL:ADMINISTRATION:READ}).
     */
    public record Contexte(String environmentCode, Long chainId) {
        public static final Contexte AUCUN = new Contexte(null, null);
    }

    private static final String CHAINE = "select c.id, e.code from chain c join environment e on e.id = c.environment_id ";

    /** Requête native (chaîne, code d'environnement) par type d'objet de la cible « type id » ; paramètre unique {@code id}. */
    private static final Map<String, String> REQUETES = Map.of(
            "chain", CHAINE + "where c.id = :id",
            "job", CHAINE + "join job j on j.chain_id = c.id where j.id = :id",
            "production", CHAINE + "join production p on p.chain_id = c.id where p.id = :id",
            "run", CHAINE + "join production p on p.chain_id = c.id join run r on r.production_id = p.id where r.id = :id",
            "connexion", "select null, e.code from connexion o left join environment e on e.id = o.environment_id where o.id = :id",
            "calendar", "select null, e.code from calendar o left join environment e on e.id = o.environment_id where o.id = :id",
            "ressource", "select null, e.code from ressource o left join environment e on e.id = o.environment_id where o.id = :id",
            "environment", "select null, e.code from environment e where e.id = :id",
            "variable", CHAINE + "join variable v on v.scope = 'CHAIN' and v.scope_id = c.id where v.id = :id");

    private final AuditLogRepository repository;
    @PersistenceContext
    private EntityManager em;

    public AuditService(AuditLogRepository repository) {
        this.repository = repository;
    }

    @Transactional
    public void record(String action, String target, String who, String details) {
        record(action, target, who, details, contexteDe(target));
    }

    /**
     * Variante pour une cible supprimée dans la même opération (impossible à résoudre ensuite) : l'appelant a lu le
     * contexte avant la suppression ({@link #contexteDe}).
     */
    @Transactional
    public void record(String action, String target, String who, String details, Contexte contexte) {
        AuditLog entree = new AuditLog(action, target, who, details);
        entree.setEnvironmentCode(contexte.environmentCode());
        entree.setChainId(contexte.chainId());
        repository.save(entree);
    }

    /** Champs du journal d'exploitation (#266) : run, production, motif saisi, événement du moteur. */
    public record Exploitation(Long runId, Long productionId, String motif, boolean systeme) {
        public static Exploitation geste(Long runId, Long productionId, String motif) {
            return new Exploitation(runId, productionId, motif, false);
        }
    }

    /** Geste ou événement d'exploitation ; {@code contexte} nul = résolu depuis la cible. */
    @Transactional
    public void record(String action, String target, String who, String details, Contexte contexte, Exploitation e) {
        AuditLog entree = new AuditLog(action, target, who, details);
        Contexte c = contexte != null ? contexte : contexteDe(target);
        entree.setEnvironmentCode(c.environmentCode());
        entree.setChainId(c.chainId());
        entree.setRunId(e.runId());
        entree.setProductionId(e.productionId());
        entree.setMotif(e.motif());
        entree.setSysteme(e.systeme());
        repository.save(entree);
    }

    /** Environnement et chaîne de la cible (« chain 7 », « job 3 »…) ; {@link Contexte#AUCUN} si inconnue ou supprimée. */
    @Transactional(readOnly = true)
    public Contexte contexteDe(String target) {
        if (target == null) {
            return Contexte.AUCUN;
        }
        String[] p = target.trim().split(" ");
        if (p.length != 2) {
            return Contexte.AUCUN;
        }
        long id;
        try {
            id = Long.parseLong(p[1]);
        } catch (NumberFormatException e) {
            return Contexte.AUCUN;
        }
        if ("trigger".equals(p[0])) {
            // un déclencheur cible une chaîne ou un job (donc la chaîne du job)
            Contexte c = premier(requete(CHAINE + "join job_trigger t on t.target_id = c.id "
                    + "where t.id = :id and t.target_type = 'CHAIN'", id));
            return c != Contexte.AUCUN ? c : premier(requete(CHAINE + "join job j on j.chain_id = c.id "
                    + "join job_trigger t on t.target_id = j.id where t.id = :id and t.target_type = 'JOB'", id));
        }
        String sql = REQUETES.get(p[0]);
        if (sql == null) {
            return Contexte.AUCUN;
        }
        Contexte c = premier(requete(sql, id));
        // chaîne inconnue (supprimée) : l'identifiant reste exploitable pour le filtre d'accès
        return c == Contexte.AUCUN && "chain".equals(p[0]) ? new Contexte(null, id) : c;
    }

    @SuppressWarnings("unchecked")
    private List<Object[]> requete(String sql, long id) {
        return em.createNativeQuery(sql).setParameter("id", id).getResultList();
    }

    private static Contexte premier(List<Object[]> lignes) {
        if (lignes.isEmpty()) {
            return Contexte.AUCUN;
        }
        Object[] l = lignes.get(0);
        return new Contexte((String) l[1], l[0] == null ? null : ((Number) l[0]).longValue());
    }
}
