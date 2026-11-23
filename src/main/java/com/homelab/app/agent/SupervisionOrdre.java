package com.homelab.app.agent;

import com.homelab.app.web.RequeteInvalide;
import com.homelab.app.domain.Agent;
import com.homelab.app.domain.AgentPaquet;
import com.homelab.app.repository.AgentPaquetRepository;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import com.homelab.app.web.ConflictException;
import com.homelab.app.web.ResourceNotFoundException;
import org.springframework.stereotype.Service;

import java.io.OutputStream;
import java.util.EnumSet;
import java.util.Set;

/**
 * Côté superviseur (spec supervision §4.2, §9) : l'ordre est l'état souhaité persistant de l'agent, relu à chaque
 * interrogation ; les rapports font avancer la mise à jour. L'identité vient toujours du jeton (le contrôleur reçoit
 * l'identifiant posé par {@link AuthentificationSupervision}). Pas de transaction englobante : chaque changement est
 * un UPDATE ciblé conditionnel (ordre courant, état de départ) qui porte seul sa transaction, et l'événement temps réel
 * n'est publié qu'après. L'audit ne contient jamais de jeton.
 */
@Service
public class SupervisionOrdre {
    /** Runs AGENT du magasin (mode redis seulement) : ajoutés aux comptes de la table run. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.execution.moteur.GardeAgentsRedis redis;


    static final int MESSAGE_MAX = 512;
    private static final int VERSION_MAX = 32;
    private static final Set<MajEtat> EN_COURS =
            EnumSet.of(MajEtat.DEMANDEE, MajEtat.TELECHARGEMENT, MajEtat.INSTALLATION, MajEtat.VERIFICATION);

    public record PaquetOrdre(String version, String sha256, long taille, int javaMinimum) {
    }

    public record OrdreVue(long ordreId, String etat, String versionCible, PaquetOrdre paquet, boolean actif, boolean desinstaller,
                           boolean supprimerDonnees, boolean agentEnLigne, String versionAgentEnLigne) {
    }

    public record RapportSupervision(Long ordreId, EtapeSupervision etape, String message, String versionInstallee,
                                     Boolean serviceActif) {
    }

    private final AgentRepository agents;
    private final AgentPaquetRepository paquets;
    private final PaquetAgentService contenus;
    private final AgentService agentService;
    private final AuditService audit;
    private final ClockService horloge;
    private final PublicateurTempsReel tempsReel;

    /** Runs remis non terminés (vidange) ; absent dans les tests qui construisent le service à la main. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.repository.RunRepository runs;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher evenements;

    public SupervisionOrdre(AgentRepository agents, AgentPaquetRepository paquets, PaquetAgentService contenus,
                            AgentService agentService, AuditService audit, ClockService horloge,
                            PublicateurTempsReel tempsReel) {
        this.agents = agents;
        this.paquets = paquets;
        this.contenus = contenus;
        this.agentService = agentService;
        this.audit = audit;
        this.horloge = horloge;
        this.tempsReel = tempsReel;
    }

    /**
     * Interrogation : enregistre le contact (heure du serveur) et la version du superviseur, puis rend l'ordre.
     * La détection de réussite (cible SUPERVISEUR) est sans verrou par conception : un seul UPDATE conditionnel
     * (version cible et état dans la clause WHERE), contrairement aux chemins d'administration.
     */
    public OrdreVue interroger(Long agentId, String versionSuperviseur) {
        String version = versionSuperviseur == null || versionSuperviseur.isBlank() ? null
                : tronquer(versionSuperviseur.strip(), VERSION_MAX);
        // version enregistrée AVANT cette interrogation : sert à savoir si la version a réellement changé
        String versionAvant = agents.findById(agentId).map(Agent::getSuperviseurVersion).orElse(null);
        if (agents.contactSuperviseur(agentId, version, horloge.now()) == 0) {
            throw new SupervisionNonAuthentifie(); // agent supprimé entre le filtre et l'appel
        }
        // VERIFICATION : la version annoncée suffit. INSTALLATION : seulement si la version a réellement changé
        // (une réinstallation de la même version annonce encore l'ancien processus avant la bascule).
        Set<MajEtat> departs = version != null && !version.equals(versionAvant)
                ? EnumSet.of(MajEtat.INSTALLATION, MajEtat.VERIFICATION) : EnumSet.of(MajEtat.VERIFICATION);
        if (version != null && agents.reussirMajSuperviseur(agentId, version, departs, horloge.now()) == 1) {
            tempsReel.publier(EvenementTempsReel.agent(agentId)); // la mise à jour du superviseur est réussie
        }
        return etat(agents.findById(agentId).orElseThrow(SupervisionNonAuthentifie::new), version);
    }

    public OrdreVue etat(Agent a, String versionSuperviseur) {
        boolean enLigne = agentService.enLigne(a);
        if (a.isDesinstalle()) {
            // enregistrement désinstallé : ordre inerte jusqu'à la régénération du jeton (réinstallation)
            return new OrdreVue(a.getMajOrdreId(), MajEtat.AUCUNE.name(), null, null, false, false, false, enLigne,
                    enLigne ? a.getVersion() : null);
        }
        if (a.getVidangeDepuis() != null && runs != null) {
            long restants = runs.compterRemisNonTermines(a.getId()) + (redis == null ? 0 : redis.enCours(a.getId()));
            if (restants > 0) {
                // vidange (spec arrêt propre §3) : l'ordre reste celui d'un agent actif, sans mise à jour, tant que des runs
                // remis tournent ; il est livré tel quel dès qu'ils sont tous terminés
                boolean majMasquee = a.getMajEtat() == MajEtat.DEMANDEE;
                return new OrdreVue(a.getMajOrdreId(), majMasquee ? MajEtat.AUCUNE.name() : a.getMajEtat().name(),
                        majMasquee ? null : a.getVersionCible(), null, true, false, false, enLigne,
                        enLigne ? a.getVersion() : null);
            }
            if (!EN_COURS.contains(a.getMajEtat())) {
                // vidange finie et plus de mise à jour en cours (réussie, échouée) : suspension posée par la vidange levée,
                // sauf si l'agent doit rester retiré (désactivation, désinstallation)
                boolean lever = a.isActifSouhaite() && !a.isDesinstallationDemandee();
                if (agents.terminerVidange(a.getId(), lever) == 1) {
                    if (lever && a.isSuspenduParVidange() && evenements != null) {
                        evenements.publishEvent(new AgentSuspensionChangee(a.getId(), false));
                    }
                    tempsReel.publier(EvenementTempsReel.agent(a.getId()));
                }
            }
        }
        PaquetOrdre paquet = a.getVersionCible() == null ? null
                : paquets.findByVersion(a.getVersionCible()).map(SupervisionOrdre::vue).orElse(null);
        return new OrdreVue(a.getMajOrdreId(), a.getMajEtat().name(), a.getVersionCible(), paquet, a.isActifSouhaite(),
                a.isDesinstallationDemandee(), a.isSupprimerDonnees(), enLigne, enLigne ? a.getVersion() : null);
    }

    private static PaquetOrdre vue(AgentPaquet p) {
        return new PaquetOrdre(p.getVersion(), p.getSha256(), p.getTaille(), p.getJavaMinimum());
    }

    /** Métadonnées du paquet de la version cible de l'agent (cible AGENT ou SUPERVISEUR) ; 404 pour toute autre version. */
    public AgentPaquet paquetDeLaCible(Long agentId, String version) {
        Agent a = agents.findById(agentId).orElseThrow(SupervisionNonAuthentifie::new);
        if (!version.equals(a.getVersionCible()) && !version.equals(a.getSuperviseurVersionCible())) {
            throw new ResourceNotFoundException("Paquet introuvable : " + version);
        }
        return paquets.findByVersion(version)
                .orElseThrow(() -> new ResourceNotFoundException("Paquet introuvable : " + version));
    }

    public void ecrirePaquet(String version, OutputStream sortie) {
        contenus.ecrire(version, sortie);
    }

    /** Rapport : ordre courant exigé et transition permise, sinon 409 sans aucun changement. */
    public void rapporter(Long agentId, RapportSupervision r) {
        if (r == null || r.ordreId() == null || r.etape() == null) {
            throw new RequeteInvalide("ordreId et etape sont obligatoires");
        }
        long ordre = r.ordreId();
        String message = r.message() == null ? null : tronquer(r.message(), MESSAGE_MAX);
        var maintenant = horloge.now();
        boolean ok = switch (r.etape()) {
            case TELECHARGEMENT -> avancer(agentId, ordre, EnumSet.of(MajEtat.DEMANDEE, MajEtat.TELECHARGEMENT),
                    MajEtat.TELECHARGEMENT, message);
            case INSTALLATION -> avancer(agentId, ordre,
                    EnumSet.of(MajEtat.DEMANDEE, MajEtat.TELECHARGEMENT, MajEtat.INSTALLATION),
                    MajEtat.INSTALLATION, message);
            case VERIFICATION -> avancer(agentId, ordre,
                    EnumSet.of(MajEtat.DEMANDEE, MajEtat.TELECHARGEMENT, MajEtat.INSTALLATION, MajEtat.VERIFICATION),
                    MajEtat.VERIFICATION, message) || dejaReussie(agentId, ordre);
            // le verdict du superviseur l'emporte sur REUSSIE posée par le BONJOUR (preuve locale ET confirmation serveur)
            case ECHEC -> avancer(agentId, ordre, EnumSet.of(MajEtat.DEMANDEE, MajEtat.TELECHARGEMENT,
                    MajEtat.INSTALLATION, MajEtat.VERIFICATION, MajEtat.REUSSIE), MajEtat.ECHEC, message);
            case SERVICE_ARRETE -> agents.poserServiceActif(agentId, ordre,
                    r.serviceActif() != null ? r.serviceActif() : false) == 1;
            case SERVICE_DEMARRE -> agents.poserServiceActif(agentId, ordre,
                    r.serviceActif() != null ? r.serviceActif() : true) == 1;
            case DESINSTALLATION -> agents.marquerDesinstalle(agentId, ordre, maintenant) == 1;
        };
        if (!ok) {
            throw new ConflictException("Rapport " + r.etape() + " refusé : ordre périmé ou transition impossible");
        }
        if (r.serviceActif() != null && r.etape() != EtapeSupervision.SERVICE_ARRETE
                && r.etape() != EtapeSupervision.SERVICE_DEMARRE) {
            agents.poserServiceActif(agentId, ordre, r.serviceActif());
        }
        if (r.etape() == EtapeSupervision.INSTALLATION || r.etape() == EtapeSupervision.VERIFICATION) {
            reussirSiDejaReconnecte(agentId, ordre);
        }
        String nom = agents.findById(agentId).map(Agent::getNom).orElse(String.valueOf(agentId));
        audit.record("SUPERVISION_REPORT", "agent " + nom, "superviseur:" + nom,
                "étape " + r.etape() + " (ordre " + ordre + ")");
        tempsReel.publier(EvenementTempsReel.agent(agentId));
    }

    /**
     * Le superviseur rapporte INSTALLATION / VERIFICATION après le démarrage du nouvel agent : son BONJOUR est alors
     * déjà passé (état encore TELECHARGEMENT, donc sans effet) et aucun autre ne suivra. Si l'agent est connecté à la
     * version cible, la mise à jour est réussie ; le WHERE de {@code reussirMiseAJour} garantit version cible et état.
     * Un ECHEC rapporté ensuite l'emporte toujours.
     */
    private void reussirSiDejaReconnecte(Long agentId, long ordre) {
        agents.findById(agentId).ifPresent(a -> {
            if (a.getMajOrdreId() == ordre && a.getVersion() != null && agentService.enLigne(a)) {
                agents.reussirMiseAJour(agentId, tronquer(a.getVersion(), VERSION_MAX), horloge.now());
            }
        });
    }

    /** VERIFICATION rapportée alors que le BONJOUR a déjà posé REUSSIE (même ordre) : acceptée sans rien changer. */
    private boolean dejaReussie(Long agentId, long ordre) {
        return agents.findById(agentId).map(a -> a.getMajOrdreId() == ordre && a.getMajEtat() == MajEtat.REUSSIE)
                .orElse(false);
    }

    private boolean avancer(Long agentId, long ordre, Set<MajEtat> depart, MajEtat etat, String message) {
        return agents.avancerMiseAJour(agentId, ordre, depart, etat, message, horloge.now()) == 1;
    }

    private static String tronquer(String valeur, int max) {
        return valeur.length() <= max ? valeur : valeur.substring(0, max);
    }
}
