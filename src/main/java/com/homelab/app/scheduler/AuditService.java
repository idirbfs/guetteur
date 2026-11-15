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

    /** Requête JPQL (résultat : code d'application) par type d'objet de la cible « type id ». */
    private static final Map<String, String> REQUETES = Map.of(
            "chain", "select o.application.code from Chain o where o.id = :id",
            "job", "select o.application.code from Job o where o.id = :id",
            "connexion", "select o.application.code from Connexion o where o.id = :id",
            "calendar", "select o.application.code from Calendar o where o.id = :id",
            "production", "select o.chain.application.code from Production o where o.id = :id",
            "run", "select o.production.chain.application.code from Run o where o.id = :id");

    private final AuditLogRepository repository;
    @PersistenceContext
    private EntityManager em;

    public AuditService(AuditLogRepository repository) {
        this.repository = repository;
    }

    @Transactional
    public void record(String action, String target, String who, String details) {
        AuditLog entree = new AuditLog(action, target, who, details);
        entree.setApplicationCode(applicationDe(target));
        repository.save(entree);
    }

    /**
     * Variante pour une cible supprimée dans la même opération (impossible à résoudre ensuite) : l'appelant fournit
     * le code de l'application qu'il a lu avant la suppression.
     */
    @Transactional
    public void record(String action, String target, String who, String details, String applicationCode) {
        AuditLog entree = new AuditLog(action, target, who, details);
        entree.setApplicationCode(applicationCode);
        repository.save(entree);
    }

    /** Code de l'application de la cible (« chain 7 », « job 3 »…) ; null si la cible est inconnue ou supprimée. */
    String applicationDe(String target) {
        if (target == null) {
            return null;
        }
        String[] p = target.trim().split(" ");
        if (p.length != 2) {
            return null;
        }
        long id;
        try {
            id = Long.parseLong(p[1]);
        } catch (NumberFormatException e) {
            return null;
        }
        String jpql = REQUETES.get(p[0]);
        if (jpql != null) {
            return premier(em.createQuery(jpql, String.class).setParameter("id", id).getResultList());
        }
        if ("trigger".equals(p[0])) {
            // un déclencheur cible une chaîne ou un job
            List<String> r = em.createQuery("select c.application.code from JobTrigger t, Chain c "
                    + "where t.id = :id and t.targetType = com.homelab.app.domain.TargetType.CHAIN and c.id = t.targetId",
                    String.class).setParameter("id", id).getResultList();
            if (r.isEmpty()) {
                r = em.createQuery("select j.application.code from JobTrigger t, Job j "
                        + "where t.id = :id and t.targetType = com.homelab.app.domain.TargetType.JOB and j.id = t.targetId",
                        String.class).setParameter("id", id).getResultList();
            }
            return premier(r);
        }
        if ("variable".equals(p[0])) {
            List<String> r = em.createQuery("select a.code from Variable v, Application a "
                    + "where v.id = :id and v.scope = com.homelab.app.domain.VariableScope.APPLICATION and a.id = v.scopeId",
                    String.class).setParameter("id", id).getResultList();
            if (r.isEmpty()) {
                r = em.createQuery("select c.application.code from Variable v, Chain c "
                        + "where v.id = :id and v.scope = com.homelab.app.domain.VariableScope.CHAIN and c.id = v.scopeId",
                        String.class).setParameter("id", id).getResultList();
            }
            return premier(r);
        }
        return null;
    }

    private static String premier(List<String> codes) {
        return codes.isEmpty() ? null : codes.get(0);
    }
}
