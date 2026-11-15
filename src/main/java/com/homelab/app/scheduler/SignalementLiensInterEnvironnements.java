package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainLink;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainLinkRepository;
import com.homelab.app.repository.ChainRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

/**
 * Au démarrage, signale (sans rien supprimer) les liens entre applications d'environnements différents, qui
 * violent la règle « même environnement ». Une entrée d'audit {@code LIEN_INTER_ENVIRONNEMENT} par lien, écrite
 * une seule fois (les démarrages suivants ne la répètent pas).
 */
@Component
public class SignalementLiensInterEnvironnements implements ApplicationRunner {

    static final String ACTION = "LIEN_INTER_ENVIRONNEMENT";
    private static final Logger log = LoggerFactory.getLogger(SignalementLiensInterEnvironnements.class);

    private final ChainLinkRepository links;
    private final ChainRepository chains;
    private final AuditLogRepository auditLogs;
    private final AuditService audit;

    public SignalementLiensInterEnvironnements(ChainLinkRepository links, ChainRepository chains,
                                               AuditLogRepository auditLogs, AuditService audit) {
        this.links = links;
        this.chains = chains;
        this.auditLogs = auditLogs;
        this.audit = audit;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            signaler();
        } catch (RuntimeException e) {
            log.warn("Contrôle des liens inter-environnements impossible : {}", e.toString());
        }
    }

    /** @return le nombre de nouveaux signalements écrits */
    @Transactional
    public int signaler() {
        int n = 0;
        for (ChainLink l : links.findAll()) {
            Chain from = chains.findById(l.getFromChainId()).orElse(null);
            Chain to = chains.findById(l.getToChainId()).orElse(null);
            if (from == null || to == null || Objects.equals(from.getEnvironmentId(), to.getEnvironmentId())) {
                continue;
            }
            String cible = "link " + l.getId();
            if (!auditLogs.detailsParCibleEtActions(cible, List.of(ACTION)).isEmpty()) {
                continue;
            }
            String details = "lien « " + from.getName() + " » (" + from.getEnvironment().getCode() + ") → « "
                    + to.getName() + " » (" + to.getEnvironment().getCode() + ") : applications d'environnements différents, "
                    + "lien conservé mais à supprimer";
            audit.record(ACTION, cible, "systeme", details);
            log.warn("Lien inter-environnements {} : {}", l.getId(), details);
            n++;
        }
        return n;
    }
}
