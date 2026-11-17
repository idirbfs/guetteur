package com.homelab.app.agent;

import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

/**
 * Refus d'une connexion concurrente : une autre instance (installation) d'agent, partageant le même jeton, se
 * présente alors qu'une session vivante existe. La décision elle-même est prise dans l'UPDATE conditionnel
 * {@link AgentRepository#ouvrirSession} (atomique entre répliques) ; cette classe n'en traite que la suite : trace en
 * base ({@code connexion_refusee_le} / {@code _hote}), audit (limité à une entrée par minute et par agent), événement
 * temps réel et statut de fermeture WebSocket {@value #CODE}. Aucun jeton ni empreinte dans le motif, le journal ni
 * l'audit.
 */
@Component
@ConditionalOnProperty(prefix = "scheduler.agents", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ConnexionConcurrente {

    private static final Logger log = LoggerFactory.getLogger(ConnexionConcurrente.class);

    /** Code de fermeture WebSocket (plage privée) : agent déjà connecté depuis une autre instance. */
    public static final int CODE = 4409;
    /** Limite RFC 6455 du motif d'une trame de fermeture. */
    static final int MOTIF_MAX_OCTETS = 123;
    private static final Duration PAS_D_AUDIT_SI_REFUS_PLUS_RECENT_QUE = Duration.ofSeconds(60);
    private static final int HOTE_MAX = 255;
    private static final String HOTE_INCONNU = "hôte inconnu";
    private static final String DEBUT_MOTIF = "agent déjà connecté depuis ";

    private final AgentRepository agents;
    private final AuditService audit;
    private final ClockService horloge;
    private final PublicateurTempsReel tempsReel;

    public ConnexionConcurrente(AgentRepository agents, AuditService audit, ClockService horloge,
                                PublicateurTempsReel tempsReel) {
        this.agents = agents;
        this.audit = audit;
        this.horloge = horloge;
        this.tempsReel = tempsReel;
    }

    /**
     * Enregistre le refus et rend le statut de fermeture à appliquer à la session refusée. {@code existant} : l'agent
     * relu après l'échec de l'UPDATE ; il est relu ici pour disposer de l'état à jour de la session vivante.
     */
    CloseStatus refuser(Agent existant, String empreinte, MessageAgent.Bonjour b) {
        Agent vivant = agents.findById(existant.getId()).orElse(existant);
        Instant maintenant = horloge.now();
        Instant refusPrecedent = vivant.getConnexionRefuseeLe();
        String hoteRefuse = b.hote() == null ? null : tronquer(nettoyer(b.hote()), HOTE_MAX);
        agents.marquerConnexionRefusee(vivant.getId(), empreinte, maintenant, hoteRefuse);

        String hoteVivant = affichable(vivant.getHote());
        String instanceVivante = court(vivant.getSessionInstance(), "inconnue");
        String instanceRefusee = court(b.instance(), "inconnue");
        log.warn("Agent {} : connexion concurrente refusée (hôte {}, instance {})", vivant.getId(),
                affichable(hoteRefuse), instanceRefusee);
        if (refusPrecedent == null
                || Duration.between(refusPrecedent, maintenant).compareTo(PAS_D_AUDIT_SI_REFUS_PLUS_RECENT_QUE) >= 0) {
            audit.record("AGENT_CONNEXION_CONCURRENTE_REFUSEE", "agent " + vivant.getNom(), "systeme",
                    "connexion concurrente refusée depuis " + affichable(hoteRefuse) + " (instance " + instanceRefusee
                            + ") : agent déjà connecté depuis " + hoteVivant + " (instance " + instanceVivante + ")");
        }
        tempsReel.publier(EvenementTempsReel.agent(vivant.getId()));
        return new CloseStatus(CODE, motif(vivant.getHote(), vivant.getSessionInstance()));
    }

    /**
     * Motif de fermeture : {@code agent déjà connecté depuis <hôte> (instance <8 premiers caractères>)}, d'au plus
     * {@value #MOTIF_MAX_OCTETS} octets UTF-8 ; l'hôte est tronqué par caractères entiers.
     */
    public static String motif(String hoteVivant, String instanceVivante) {
        String fin = " (instance " + court(instanceVivante, "inconnue") + ")";
        int budget = MOTIF_MAX_OCTETS - octets(DEBUT_MOTIF) - octets(fin);
        StringBuilder hote = new StringBuilder();
        int utilises = 0;
        String source = affichable(hoteVivant);
        for (int i = 0; i < source.length(); ) {
            int cp = source.codePointAt(i);
            int n = octets(new String(Character.toChars(cp)));
            if (utilises + n > budget) {
                break;
            }
            hote.appendCodePoint(cp);
            utilises += n;
            i += Character.charCount(cp);
        }
        return DEBUT_MOTIF + hote + fin;
    }

    private static int octets(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    /** Hôte lisible : « hôte inconnu » si absent ou vide, caractères de contrôle remplacés. */
    private static String affichable(String hote) {
        if (hote == null || hote.isBlank()) {
            return HOTE_INCONNU;
        }
        return nettoyer(hote);
    }

    private static String nettoyer(String s) {
        return s.replaceAll("\\p{Cntrl}", "?");
    }

    private static String court(String instance, String parDefaut) {
        if (instance == null || instance.isEmpty()) {
            return parDefaut;
        }
        return instance.length() <= 8 ? instance : instance.substring(0, 8);
    }

    private static String tronquer(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
