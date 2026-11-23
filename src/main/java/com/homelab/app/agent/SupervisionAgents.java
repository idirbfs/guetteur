package com.homelab.app.agent;

import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentPaquetRepository;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import com.homelab.app.web.ConflictException;
import com.homelab.app.web.ResourceNotFoundException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Set;

/**
 * Demandes de l'administrateur sur le superviseur d'un agent : mise à jour de version, désactivation, réactivation,
 * désinstallation (spec supervision §4.3-§4.6, §9). Toute demande verrouille d'abord la ligne {@code agent} ; les
 * changements passent par des UPDATE ciblés (le superviseur et les battements écrivent d'autres colonnes en parallèle)
 * et chacun incrémente {@code maj_ordre_id}. L'audit ne contient jamais de jeton.
 *
 * <p>Désactiver ou désinstaller pose d'abord {@code suspendu} (plus aucune remise), puis compte les runs remis non
 * terminés : s'il y en a sans {@code forcer}, la demande échoue en 409 et la transaction est annulée, ce qui lève la
 * suspension et laisse l'agent tel qu'il était.
 */
@Service
public class SupervisionAgents {
    /** Runs AGENT du magasin (mode redis seulement) : ajoutés aux comptes de la table run. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.execution.moteur.GardeAgentsRedis redis;


    private static final Set<MajEtat> EN_COURS =
            EnumSet.of(MajEtat.DEMANDEE, MajEtat.TELECHARGEMENT, MajEtat.INSTALLATION, MajEtat.VERIFICATION);
    private static final Set<MajEtat> COMMENCEE =
            EnumSet.of(MajEtat.TELECHARGEMENT, MajEtat.INSTALLATION, MajEtat.VERIFICATION);

    private final AgentService agentService;
    private final AgentRepository agents;
    private final AgentPaquetRepository paquets;
    private final RunRepository runs;
    private final AuditService audit;
    private final ClockService horloge;
    /**
     * Le superviseur est « présent » si son dernier contact date de moins de cette durée
     * ({@code scheduler.agents.superviseur-presence-secondes}, 2 min par défaut).
     */
    private final Duration presence;
    /**
     * Une mise à jour commencée sans nouveau rapport depuis cette durée peut être abandonnée par l'opérateur
     * ({@code scheduler.agents.maj-abandon-minutes}, 15 min par défaut).
     */
    private final Duration abandonApres;
    private final ApplicationEventPublisher evenements;
    private final PublicateurTempsReel tempsReel;

    public SupervisionAgents(AgentService agentService, AgentRepository agents, AgentPaquetRepository paquets,
                             RunRepository runs, AuditService audit, ClockService horloge,
                             ApplicationEventPublisher evenements, PublicateurTempsReel tempsReel,
                             com.homelab.app.scheduler.SchedulerProperties proprietes) {
        this.agentService = agentService;
        this.agents = agents;
        this.paquets = paquets;
        this.runs = runs;
        this.audit = audit;
        this.horloge = horloge;
        this.presence = Duration.ofSeconds(proprietes.getAgents().getSuperviseurPresenceSecondes());
        this.abandonApres = Duration.ofMinutes(proprietes.getAgents().getMajAbandonMinutes());
        this.evenements = evenements;
        this.tempsReel = tempsReel;
    }

    public boolean superviseurPresent(Agent a) {
        Instant contact = a.getSuperviseurDernierContact();
        return contact != null && contact.isAfter(horloge.now().minus(presence));
    }

    @Transactional
    public Agent demanderMiseAJour(Long agentId, String version, String who) {
        Agent a = agentService.verrouiller(agentId);
        if (version == null || paquets.findByVersion(version).isEmpty()) {
            throw new ResourceNotFoundException("Version de l'agent introuvable : " + version);
        }
        exigerSuperviseur(a);
        if (a.isDesinstallationDemandee() || a.isDesinstalle()) {
            throw new ConflictException("Désinstallation demandée : mise à jour impossible");
        }
        if (!a.isActifSouhaite()) {
            throw new ConflictException("Agent désactivé : réactivez-le (activer) avant de demander une mise à jour");
        }
        if (COMMENCEE.contains(a.getMajEtat())) {
            throw new ConflictException("Une mise à jour est déjà en cours (" + a.getMajEtat() + ")");
        }
        if (EN_COURS.contains(a.getSuperviseurMajEtat())) {
            throw new ConflictException("Une mise à jour de l'autre service est en cours (superviseur : "
                    + a.getSuperviseurMajEtat() + ") : jamais deux services remplacés en même temps");
        }
        agents.demanderMiseAJour(agentId, version, horloge.now());
        // vidange : plus aucune remise ; l'ordre n'est livré au superviseur qu'une fois les runs de l'agent terminés
        // (SupervisionOrdre#etat), la suspension posée ici est levée à la fin de la mise à jour
        if (agents.commencerVidange(agentId, !a.isSuspendu(), horloge.now()) == 1 && !a.isSuspendu()) {
            evenements.publishEvent(new AgentSuspensionChangee(agentId, true));
        }
        audit.record("UPDATE_AGENT_VERSION", cible(a), who,
                "mise à jour de l'agent « " + a.getNom() + " » demandée vers la version " + version
                        + " (après vidange des runs en cours)");
        tempsReel.publier(EvenementTempsReel.agent(agentId));
        return agents.findById(agentId).orElseThrow();
    }

    /** Annule une demande encore en {@code DEMANDEE} ; ne demande pas de superviseur présent (état local). */
    @Transactional
    public Agent annulerMiseAJour(Long agentId, String who) {
        Agent a = agentService.verrouiller(agentId);
        if (a.getMajEtat() != MajEtat.DEMANDEE) {
            throw new ConflictException("Aucune demande de mise à jour à annuler (état " + a.getMajEtat() + ")");
        }
        agents.annulerMiseAJour(agentId, horloge.now());
        terminerVidange(a);
        audit.record("UPDATE_AGENT_VERSION", cible(a), who,
                "demande de mise à jour de l'agent « " + a.getNom() + " » annulée");
        tempsReel.publier(EvenementTempsReel.agent(agentId));
        return agents.findById(agentId).orElseThrow();
    }

    /**
     * Échappatoire d'une mise à jour commencée dont le superviseur ne rapporte plus rien : permise seulement si le
     * superviseur est absent ou si le dernier rapport date de plus de 15 minutes (sinon 409). L'état passe en
     * {@code ECHEC} (la version cible est conservée) et un nouvel ordre est émis.
     */
    @Transactional
    public Agent abandonnerMiseAJour(Long agentId, String who) {
        Agent a = agentService.verrouiller(agentId);
        if (!COMMENCEE.contains(a.getMajEtat())) {
            throw new ConflictException("Aucune mise à jour commencée à abandonner (état " + a.getMajEtat() + ")");
        }
        Instant dernier = a.getMajModifieLe();
        boolean perimee = dernier == null || dernier.isBefore(horloge.now().minus(abandonApres));
        if (superviseurPresent(a) && !perimee) {
            throw new ConflictException("Le superviseur de l'agent « " + a.getNom() + " » est présent et la mise à jour "
                    + "a progressé il y a moins de 15 minutes : abandon refusé");
        }
        agents.abandonnerMiseAJour(agentId, "abandonnée par " + who, horloge.now());
        terminerVidange(a);
        audit.record("UPDATE_AGENT_VERSION", cible(a), who,
                "mise à jour de l'agent « " + a.getNom() + " » abandonnée (état " + a.getMajEtat() + ")");
        tempsReel.publier(EvenementTempsReel.agent(agentId));
        return agents.findById(agentId).orElseThrow();
    }

    @Transactional
    public Agent desactiver(Long agentId, boolean forcer, String who) {
        return desactiver(agentId, forcer, false, who);
    }

    /**
     * {@code vidange} : des runs en cours ne font plus échouer la demande (409) ; l'agent est suspendu et l'ordre servi au
     * superviseur le garde actif jusqu'à la fin de ses runs ({@link SupervisionOrdre#etat}).
     */
    @Transactional
    public Agent desactiver(Long agentId, boolean forcer, boolean vidange, String who) {
        return retirer(agentId, forcer, vidange, false, false, "DISABLE_AGENT", "désactivé", who);
    }

    @Transactional
    public Agent desinstaller(Long agentId, boolean forcer, boolean supprimerDonnees, String who) {
        return desinstaller(agentId, forcer, false, supprimerDonnees, who);
    }

    @Transactional
    public Agent desinstaller(Long agentId, boolean forcer, boolean vidange, boolean supprimerDonnees, String who) {
        return retirer(agentId, forcer, vidange, true, supprimerDonnees, "UNINSTALL_AGENT", "désinstallation demandée"
                + (supprimerDonnees ? " avec suppression des données" : ""), who);
    }

    private Agent retirer(Long agentId, boolean forcer, boolean vidange, boolean desinstaller, boolean supprimerDonnees,
                          String action, String verbe, String who) {
        Agent a = agentService.verrouiller(agentId);
        if (a.isDesinstalle()) {
            throw new ConflictException("Agent déjà désinstallé");
        }
        if (!desinstaller && a.isDesinstallationDemandee()) {
            throw new ConflictException("Une désinstallation est demandée : réactivez l'agent avant de le désactiver");
        }
        // état déjà tel que demandé : rien à changer, ni ordre, ni audit
        if (desinstaller && a.isDesinstallationDemandee()) {
            if (a.isSupprimerDonnees() != supprimerDonnees) {
                throw new ConflictException("Une désinstallation est déjà demandée avec une autre option de "
                        + "suppression des données : réactivez l'agent puis redemandez");
            }
            return a;
        }
        if (!desinstaller && !a.isActifSouhaite()) {
            return a;
        }
        exigerSuperviseur(a);
        if (EN_COURS.contains(a.getMajEtat())) {
            throw new ConflictException("Une mise à jour est en cours (" + a.getMajEtat() + ")");
        }
        if (EN_COURS.contains(a.getSuperviseurMajEtat())) {
            throw new ConflictException("Une mise à jour du superviseur est en cours (" + a.getSuperviseurMajEtat() + ")");
        }
        boolean etaitSuspendu = a.isSuspendu();
        // 1. plus aucune remise ; 2. runs encore actifs côté agent. Un 409 annule la transaction : suspension levée.
        agents.poserSuspension(agentId, true);
        long actifs = runs.compterRemisNonTermines(agentId) + (redis == null ? 0 : redis.enCours(agentId));
        if (actifs > 0 && !forcer && !vidange) {
            throw new ConflictException(actifs + " run(s) en cours sur l'agent « " + a.getNom()
                    + " » (forcer pour continuer, ou vidange pour attendre leur fin)");
        }
        boolean enVidange = actifs > 0 && !forcer;
        if (enVidange) {
            // suspension définitive (désactivation) : la fin de vidange ne la lève pas
            agents.commencerVidange(agentId, false, horloge.now());
        }
        if (desinstaller) {
            agents.desinstaller(agentId, supprimerDonnees, horloge.now());
        } else {
            agents.desactiver(agentId, horloge.now());
        }
        audit.record(action, cible(a), who, "agent « " + a.getNom() + " » " + verbe
                + (enVidange ? " (après vidange de " + actifs + " run(s) en cours)"
                : actifs > 0 ? " (forcé, " + actifs + " run(s) en cours)" : ""));
        if (!etaitSuspendu) {
            evenements.publishEvent(new AgentSuspensionChangee(agentId, true));
        }
        tempsReel.publier(EvenementTempsReel.agent(agentId));
        return agents.findById(agentId).orElseThrow();
    }

    /**
     * Retraite : ne demande pas de superviseur présent (elle ne fait qu'annuler une désactivation ou une désinstallation
     * non encore exécutée). Sans effet si l'agent est déjà actif. Rétablit l'activité voulue, lève la suspension et annule une désinstallation demandée tant que le superviseur
     * ne l'a pas exécutée ({@code desinstalle} faux). La suspension n'est levée que si ce flux l'avait posée (agent
     * désactivé ou désinstallation demandée) : une suspension manuelle reste. Cas limite accepté : suspension manuelle,
     * puis désactivation, puis activation : la suspension manuelle est perdue.
     */
    @Transactional
    public Agent activer(Long agentId, String who) {
        Agent a = agentService.verrouiller(agentId);
        if (a.isDesinstalle()) {
            throw new ConflictException("Agent déjà désinstallé : réactivation impossible");
        }
        if (EN_COURS.contains(a.getMajEtat())) {
            throw new ConflictException("Une mise à jour est en cours (" + a.getMajEtat() + ")");
        }
        if (EN_COURS.contains(a.getSuperviseurMajEtat())) {
            throw new ConflictException("Une mise à jour du superviseur est en cours (" + a.getSuperviseurMajEtat() + ")");
        }
        if (a.isActifSouhaite() && !a.isDesinstallationDemandee()) {
            return a; // déjà actif : rien à changer
        }
        boolean etaitSuspendu = a.isSuspendu();
        boolean lever = !a.isActifSouhaite() || a.isDesinstallationDemandee();
        agents.activer(agentId, lever, horloge.now());
        agents.terminerVidange(agentId, false); // la réactivation décide seule de la suspension
        audit.record("ENABLE_AGENT", cible(a), who, "agent « " + a.getNom() + " » réactivé");
        if (lever && etaitSuspendu) {
            evenements.publishEvent(new AgentSuspensionChangee(agentId, false));
        }
        tempsReel.publier(EvenementTempsReel.agent(agentId));
        return agents.findById(agentId).orElseThrow();
    }

    /** Fin de vidange liée à une mise à jour (annulée, abandonnée) : la suspension qu'elle avait posée est levée. */
    private void terminerVidange(Agent a) {
        if (agents.terminerVidange(a.getId(), true) == 1 && a.isSuspenduParVidange()) {
            evenements.publishEvent(new AgentSuspensionChangee(a.getId(), false));
        }
    }

    private void exigerSuperviseur(Agent a) {
        if (!superviseurPresent(a)) {
            throw new ConflictException("Superviseur absent de l'agent « " + a.getNom() + " » (aucun contact récent)");
        }
    }

    private static String cible(Agent a) {
        return "agent " + a.getNom();
    }
}
