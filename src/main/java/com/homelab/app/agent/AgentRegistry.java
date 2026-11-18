package com.homelab.app.agent;

import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.tempsreel.ClientsLocaux;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.CloseStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Sessions des agents connectés à CETTE réplique (spec §5.1, §7, §7.5) et leur reflet en base.
 *
 * <ul>
 *   <li><b>Connexion</b> (BONJOUR accepté) : UPDATE ciblé sur l'empreinte vue à la poignée de main (version, protocole,
 *       hôte, OS, Java, {@code replique_connectee} = identifiant d'instance de {@link LeaseService}, {@code session_id},
 *       {@code session_instance}, {@code connecte_depuis}, {@code dernier_contact}). La dernière connexion gagne
 *       (une session plus ancienne du même agent sur cette réplique est fermée) SAUF si le BONJOUR annonce une
 *       {@code instance} différente de celle d'une session vivante : la même condition SQL, dans l'UPDATE lui-même
 *       (atomique entre répliques, aucun verrou applicatif), la refuse alors, la connexion est fermée avec le code
 *       {@value ConnexionConcurrente#CODE} et la ligne n'est pas touchée. Session vivante = {@code replique_connectee}
 *       et {@code session_id} non nuls et {@code dernier_contact} de moins de
 *       {@code scheduler.agents.hors-ligne-secondes} (30 s) ; un BONJOUR sans instance, ou face à une session sans
 *       instance ou non vivante, l'emporte comme avant. La poignée de main est acceptée sur n'importe quelle réplique
 *       (aucun lease requis).</li>
 *   <li><b>Battement</b> : {@code dernier_contact} écrit à chaque battement, par un UPDATE qui vérifie en même temps que
 *       l'agent existe, que son jeton n'a pas changé et que la session est toujours la sienne (R5) ; sinon la session
 *       est fermée. Couvre une régénération du jeton, une suppression ou une connexion plus récente faites sur une
 *       autre réplique, qui ne publient aucun événement ici.</li>
 *   <li><b>Fermeture</b> : {@code replique_connectee = NULL} seulement si {@code session_id} est encore le sien.</li>
 *   <li>Ping WebSocket toutes les {@code scheduler.agents.ping-secondes} (20 s). Signe de vie : le BONJOUR accepté, puis
 *       chaque BATTEMENT valide ; une session accueillie sans signe de vie depuis
 *       {@code scheduler.agents.silence-max-secondes} (45 s) est fermée, comme une session sans BONJOUR accepté
 *       {@code scheduler.agents.attente-bonjour-secondes} (10 s) après son ouverture (un client au jeton révoqué ne
 *       peut pas garder une connexion ouverte en envoyant autre chose qu'un BONJOUR).</li>
 * </ul>
 *
 * <p>Ordre des verrous : {@link SessionAgent#verrou()} (accueil, message poussé) puis {@link #inscriptions} (inscription
 * et retrait, table locale + base, atomiques sur cette réplique). Aucun journal ne contient le jeton ni son empreinte.
 */
@Component
@ConditionalOnProperty(prefix = "scheduler.agents", name = "enabled", havingValue = "true", matchIfMissing = true)
public class AgentRegistry implements ClientsLocaux {

    private static final Logger log = LoggerFactory.getLogger(AgentRegistry.class);

    /** Longueurs des colonnes de {@code agent} : une valeur annoncée plus longue est tronquée. */
    private static final int VERSION_MAX = 32;
    private static final int HOTE_MAX = 255;
    private static final int OS_MAX = 128;
    private static final int JAVA_MAX = 64;
    private static final int CAPACITES_MAX = 255;
    /** Capacité annoncée par un superviseur capable de se mettre à jour lui-même. */
    static final String CAPACITE_MAJ_SUPERVISEUR = "MAJ_SUPERVISEUR";
    private static final long BALAYAGE_MS = 1000;

    private final AgentRepository agents;
    private final ClockService horloge;
    private final SchedulerProperties.Agents proprietes;
    private final String instance;
    private final LeaseService lease;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private VidangeAgents vidangeAgents;
    /** Remise des runs après un BONJOUR (fournisseur : {@link RemiseDesRuns} dépend de ce registre). */
    private final ObjectProvider<RemiseDesRuns> remise;
    /** Résultats rejoués dans le BONJOUR (fournisseur : {@link ResultatsAgent} dépend de ce registre). */
    private final ObjectProvider<ResultatsAgent> resultats;
    /** Renvoi de l'ordre MAJ_SUPERVISEUR courant après le BIENVENUE (fournisseur : dépend de ce registre). */
    private final ObjectProvider<LivraisonMajSuperviseur> livraison;
    /** Décalage d'horloge de chaque agent, mesuré au BONJOUR et à chaque BATTEMENT. */
    private final DecalageHorloge decalage;
    /** Événements {@code AGENT_UPDATED} vers les clients UI et les autres répliques (non bloquant, après commit). */
    private final PublicateurTempsReel tempsReel;
    /** Suite d'un refus de connexion concurrente (trace, audit, événement, statut de fermeture). */
    private final ConnexionConcurrente connexionConcurrente;

    /** Toutes les connexions ouvertes (identifiant de session WebSocket → session), accueillies ou non. */
    private final Map<String, SessionAgent> connexions = new ConcurrentHashMap<>();
    /** Session accueillie de chaque agent connecté ici. */
    private final Map<Long, SessionAgent> parAgent = new ConcurrentHashMap<>();
    /** Rend atomiques, sur cette réplique, l'inscription (base + table) et le retrait d'une session. */
    private final OuvertureSession ouverture;
    private final ReentrantLock inscriptions = new ReentrantLock();
    private ScheduledExecutorService planif;

    public AgentRegistry(AgentRepository agents, ClockService horloge, SchedulerProperties proprietes,
                         LeaseService lease, ObjectProvider<RemiseDesRuns> remise,
                         ObjectProvider<ResultatsAgent> resultats, DecalageHorloge decalage,
                         PublicateurTempsReel tempsReel, ObjectProvider<LivraisonMajSuperviseur> livraison,
                         ConnexionConcurrente connexionConcurrente) {
        this.connexionConcurrente = connexionConcurrente;
        this.livraison = livraison;
        this.agents = agents;
        this.ouverture = new OuvertureSession(agents);
        this.tempsReel = tempsReel;
        this.remise = remise;
        this.resultats = resultats;
        this.decalage = decalage;
        this.horloge = horloge;
        this.proprietes = proprietes.getAgents();
        this.instance = lease.instanceId();
        this.lease = lease;
    }

    // ------------------------------------------------------------------ API

    /** Session accueillie de l'agent sur cette réplique. */
    public Optional<SessionAgent> session(Long agentId) {
        return Optional.ofNullable(parAgent.get(agentId));
    }

    /**
     * Envoie un message à l'agent ; faux s'il n'a pas de session accueillie ici ou si l'envoi échoue. Sous
     * {@link SessionAgent#verrou()} : une session inscrite pendant son accueil n'envoie rien avant son {@code BIENVENUE}
     * (une remise lancée par un autre fil attend la fin de l'accueil).
     */
    public boolean envoyer(Long agentId, MessageAgent message) {
        SessionAgent s = parAgent.get(agentId);
        if (s == null) {
            return false;
        }
        synchronized (s.verrou()) {
            return s.envoyer(message);
        }
    }

    /**
     * Envoie {@code MAJ_SUPERVISEUR} à l'agent. Refuse (faux, rien d'envoyé) si l'agent n'a pas de session accueillie
     * ici, s'il est inconnu, ou s'il n'a pas annoncé la capacité {@code MAJ_SUPERVISEUR} : un ancien agent ne reçoit
     * jamais ce message (type inconnu pour lui). Ne doit pas être appelé dans une transaction (envoi après commit).
     */
    public boolean envoyerMajSuperviseur(Long agentId, MessageAgent.MajSuperviseur m) {
        SessionAgent s = parAgent.get(agentId);
        if (s == null) {
            return false;
        }
        // capacité de la session courante elle-même (même consultation que la session d'envoi : aucune fenêtre)
        if (!s.aCapacite(CAPACITE_MAJ_SUPERVISEUR)) {
            log.info("MAJ_SUPERVISEUR non envoyé à l'agent {} : capacité non annoncée", agentId);
            return false;
        }
        synchronized (s.verrou()) {
            return s.envoyer(m);
        }
    }

    public boolean estConnecteIci(Long agentId) {
        return parAgent.containsKey(agentId);
    }

    /** Agents dont la session accueillie est sur cette réplique (copie). */
    public Set<Long> agentsConnectesIci() {
        return Set.copyOf(parAgent.keySet());
    }

    /** Nombre d'agents connectés (sessions accueillies) à cette réplique. */
    @Override
    public int nombre() {
        return parAgent.size();
    }

    // ------------------------------------------------------------------ cycle de vie d'une session

    /** Nouvelle connexion authentifiée (poignée de main acceptée), en attente de son BONJOUR. */
    void ouvrir(SessionAgent s) {
        if (lease.enVidange()) {
            // instance en vidange : l'agent doit se connecter à l'autre réplique (il réessaie aussitôt)
            s.fermer(CloseStatus.GOING_AWAY.withReason("instance en vidange"));
            return;
        }
        connexions.put(s.id(), s);
    }

    /**
     * Ferme toutes les connexions de cette réplique (vidange ou arrêt) : les agents se reconnectent à une autre réplique ;
     * leurs scripts en cours continuent et leurs résultats y seront appliqués.
     */
    public void fermerToutesLesSessions(String raison) {
        for (SessionAgent s : connexions.values()) {
            s.fermer(CloseStatus.GOING_AWAY.withReason(raison));
        }
    }

    /** Connexion ouverte (accueillie ou non) par son identifiant de session WebSocket. */
    SessionAgent connexion(String sessionId) {
        return connexions.get(sessionId);
    }

    /**
     * BONJOUR compatible : enregistre la session en base, remplace une session plus ancienne du même agent sur cette
     * réplique et répond {@code BIENVENUE}. Puis, dans cet ordre : mesure du décalage d'horloge ({@code Bonjour.ts}),
     * application des résultats rejoués ({@code Bonjour.resultats}, chacun acquitté) AVANT toute remise, renvoi des
     * lancements sans {@code RECU} inconnus de l'agent (connus = {@code enCours} ∪ lancements des résultats), remise
     * des runs prêts.
     *
     * <p>Un résultat qui ne peut pas être appliqué (base indisponible) fait remonter l'exception sans acquittement : la
     * session est fermée et l'agent rejouera ses résultats à la reconnexion.
     *
     * <p>Sous {@link SessionAgent#verrou()} : un événement de suspension livré pendant l'accueil est soit déjà visible
     * dans la relecture qui suit l'inscription, soit poussé APRÈS le {@code BIENVENUE}.
     */
    void accueillir(SessionAgent s, MessageAgent.Bonjour b) {
        Instant recuLe = horloge.now();
        if (!inscrire(s, b)) {
            return;
        }
        if (vidangeAgents != null) {
            try {
                // avant toute remise : un agent qui s'arrête n'en reçoit plus ; un agent de retour sort de sa vidange
                vidangeAgents.auBonjour(s.agentId(), b.vidange());
            } catch (RuntimeException e) {
                log.warn("Vidange de l'agent {} non mise à jour ({})", s.agentId(), e.getClass().getSimpleName());
            }
        }
        tempsReel.clientLocalConnecte(); // l'outbox est lue dès maintenant (réveil de la remise entre répliques)
        LivraisonMajSuperviseur maj = livraison.getIfAvailable();
        if (maj != null) {
            maj.livrerALaReconnexion(s.agentId()); // avant annoncer : l'événement qui suit ne le double pas ; sans effet si l'état n'est pas en cours ou sans capacité
        }
        annoncer(s.agentId()); // connexion, version, hôte : les écrans relisent l'agent
        decalage.mesurer(s.agentId(), b.ts(), recuLe);
        ResultatsAgent res = resultats.getIfAvailable();
        if (res != null) {
            for (MessageAgent.Fini f : b.resultats()) {
                res.appliquer(s.agentId(), f);
            }
        }
        RemiseDesRuns r = remise.getIfAvailable();
        if (r == null) {
            return;
        }
        // lancements connus de l'agent (vivants, ou terminés avec un résultat) : accusés, jamais renvoyés ; les autres
        // sans RECU depuis 60 s : renvoyés
        Set<String> connus = new HashSet<>(b.enCours());
        b.resultats().forEach(f -> connus.add(f.lancementId()));
        try {
            r.viderOrdresSansBloquer(s.agentId(), new HashSet<>(b.enCours()));
            r.renvoyerNonRecus(s.agentId(), connus);
            r.remettre(s.agentId());
        } catch (RuntimeException e) {
            // la session reste ouverte : la relecture périodique reprendra
            log.warn("Remise des runs de l'agent {} après son BONJOUR en échec ({})", s.agentId(),
                    e.getClass().getSimpleName());
        }
    }

    /**
     * L'agent revient à la version cible après INSTALLATION / VERIFICATION : mise à jour réussie (UPDATE ciblé). Pas
     * d'événement ici : {@link #annoncer} suit dans {@link #accueillir}.
     */
    private void reussirMiseAJour(Long agentId, String version) {
        try {
            agents.reussirMiseAJour(agentId, tronquer(version, VERSION_MAX), horloge.now());
        } catch (RuntimeException e) {
            log.warn("Réussite de la mise à jour de l'agent {} non enregistrée ({})", agentId,
                    e.getClass().getSimpleName());
        }
    }

    /**
     * Inscription et {@code BIENVENUE} (voir {@link #accueillir}). Vrai si la session est accueillie et a reçu son
     * {@code BIENVENUE} ; faux pour un BONJOUR répété ou une session refusée / fermée entre-temps.
     */
    private boolean inscrire(SessionAgent s, MessageAgent.Bonjour b) {
        synchronized (s.verrou()) {
            if (s.estAccueillie()) {
                log.debug("BONJOUR répété de l'agent {} ignoré", s.agentId());
                return false;
            }
            SessionAgent ancienne;
            inscriptions.lock();
            try {
                if (s.estTerminee()) {
                    return false; // fermée entre-temps : rien à inscrire
                }
                String capacites = capacitesAnnoncees(b.capacites());
                s.definirCapacites(capacites == null ? Set.of() : Set.of(capacites.split(",")));
                String instanceAnnoncee = b.instance();
                Instant maintenant = horloge.now();
                OuvertureSession.Issue issue = ouverture.ouvrir(new OuvertureSession.Demande(s.agentId(),
                        s.empreinte(), tronquer(b.version(), VERSION_MAX), b.protocole(),
                        tronquer(b.hote(), HOTE_MAX), tronquer(b.os(), OS_MAX), tronquer(b.java(), JAVA_MAX),
                        instance, s.id(), maintenant, capacites, instanceAnnoncee,
                        maintenant.minusSeconds(proprietes.getHorsLigneSecondes())));
                if (issue.type() == OuvertureSession.Type.CONFLIT) {
                    // une autre instance détient une session vivante, la ligne n'a pas été touchée
                    s.fermer(connexionConcurrente.refuser(issue.relu(), s.empreinte(), b));
                    return false;
                }
                if (issue.type() == OuvertureSession.Type.INCONNU) {
                    log.info("Connexion de l'agent {} refusée : agent supprimé ou jeton régénéré", s.agentId());
                    s.fermer(CloseStatus.POLICY_VIOLATION.withReason("agent inconnu ou jeton révoqué"));
                    return false;
                }
                s.marquerAccueillie();
                s.signeDeVie();
                ancienne = parAgent.put(s.agentId(), s);
            } finally {
                inscriptions.unlock();
            }
            if (ancienne != null && ancienne != s) {
                log.info("Agent {} : connexion {} remplacée par {}", s.agentId(), ancienne.id(), s.id());
                ancienne.fermer(CloseStatus.POLICY_VIOLATION.withReason("connexion remplacée par une plus récente"));
            }
            reussirMiseAJour(s.agentId(), b.version()); // avant le BIENVENUE : visible dès que l'agent est accueilli
            Optional<Agent> lu = agents.findById(s.agentId());
            if (lu.isEmpty()) {
                s.fermer(CloseStatus.POLICY_VIOLATION.withReason("agent inconnu ou jeton révoqué"));
                return false;
            }
            Agent a = lu.get();
            if (!s.envoyer(new MessageAgent.Bienvenue(a.getRunsMax(), a.isSuspendu(), proprietes.getBattementSecondes()))) {
                return false; // envoi impossible : la session est fermée
            }
            log.info("Agent {} connecté (version {}, session {})", s.agentId(), tronquer(b.version(), VERSION_MAX),
                    s.id());
            return true;
        }
    }

    /** BONJOUR d'un protocole non supporté : informations enregistrées (état INCOMPATIBLE), REFUS puis fermeture. */
    void refuser(SessionAgent s, MessageAgent.Bonjour b) {
        agents.enregistrerIncompatible(s.agentId(), s.empreinte(), tronquer(b.version(), VERSION_MAX), b.protocole(),
                tronquer(b.hote(), HOTE_MAX), tronquer(b.os(), OS_MAX), tronquer(b.java(), JAVA_MAX));
        log.warn("Agent {} refusé : protocole {} non supporté (attendu {})", s.agentId(), b.protocole(),
                proprietes.getProtocole());
        s.envoyer(new MessageAgent.Refus("protocole " + b.protocole() + " non supporté (protocole attendu : "
                + proprietes.getProtocole() + ")"));
        s.fermer(CloseStatus.POLICY_VIOLATION.withReason("protocole incompatible"));
        annoncer(s.agentId()); // état INCOMPATIBLE, version enregistrée
    }

    /**
     * Battement : dernier contact en base (R1) et mesure du décalage d'horloge ({@code ts}, facultatif), ou fermeture
     * si la session n'est plus valide (R5).
     */
    void battement(SessionAgent s, Instant ts) {
        if (!s.estAccueillie()) {
            log.debug("BATTEMENT de l'agent {} avant son BONJOUR : ignoré", s.agentId());
            return;
        }
        Instant maintenant = horloge.now();
        if (agents.battement(s.agentId(), s.empreinte(), s.id(), maintenant) == 1) {
            s.signeDeVie(); // seul un battement valide (R5 vérifié) entretient la session
            decalage.mesurer(s.agentId(), ts, maintenant);
            return;
        }
        String raison = agents.findById(s.agentId())
                .map(a -> !s.empreinte().equals(a.getJetonEmpreinte()) ? "jeton régénéré"
                        : "connexion remplacée par une plus récente")
                .orElse("agent supprimé");
        log.info("Session {} de l'agent {} fermée : {}", s.id(), s.agentId(), raison);
        s.fermer(CloseStatus.POLICY_VIOLATION.withReason(raison));
    }

    /** Connexion fermée (par l'une ou l'autre partie) : retrait, et hors ligne en base si la session était la sienne. */
    void terminer(String sessionId) {
        SessionAgent s = connexions.remove(sessionId);
        if (s == null) {
            return;
        }
        inscriptions.lock();
        try {
            parAgent.remove(s.agentId(), s);
            if (s.estAccueillie()) {
                agents.fermerSession(s.agentId(), s.id());
                log.info("Agent {} déconnecté (session {})", s.agentId(), s.id());
            }
        } catch (RuntimeException e) {
            // base indisponible : le dernier contact vieillit, l'agent passera hors ligne au-delà du seuil
            log.warn("Déconnexion de l'agent {} non enregistrée ({})", s.agentId(), e.getClass().getSimpleName());
        } finally {
            s.marquerTerminee();
            inscriptions.unlock();
        }
        if (s.estAccueillie()) {
            annoncer(s.agentId()); // hors ligne
        }
    }

    /** {@code AGENT_UPDATED} : simple dépôt en file mémoire, jamais d'attente ni d'échec ici. */
    private void annoncer(Long agentId) {
        tempsReel.publier(EvenementTempsReel.agent(agentId));
    }

    // ------------------------------------------------------------------ événements (après commit)

    /** Suspension ou reprise : l'agent connecté ici en est informé ({@code SUSPENSION}). */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void surSuspension(AgentSuspensionChangee e) {
        SessionAgent s = parAgent.get(e.agentId());
        if (s != null) {
            synchronized (s.verrou()) {
                s.envoyer(new MessageAgent.Suspension(e.suspendu()));
            }
        }
    }

    /** Jeton régénéré : toute connexion de l'agent ouverte ici (accueillie ou non) est fermée. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void surJetonRegenere(AgentJetonRegenere e) {
        for (SessionAgent s : connexions.values()) {
            if (s.agentId().equals(e.agentId())) {
                log.info("Session {} de l'agent {} fermée : jeton régénéré", s.id(), s.agentId());
                s.fermer(CloseStatus.POLICY_VIOLATION.withReason("jeton régénéré"));
            }
        }
    }

    // ------------------------------------------------------------------ tâches périodiques

    /** Ping WebSocket à chaque connexion ouverte. */
    public void pinger() {
        for (SessionAgent s : connexions.values()) {
            s.pinger();
        }
    }

    /**
     * Ferme les connexions sans signe de vie : une session accueillie dont le dernier signe de vie (BONJOUR accepté,
     * puis chaque BATTEMENT valide) date d'au moins {@code silenceMax} ; une session qui n'a pas été accueillie (aucun
     * BONJOUR accepté) {@code attenteBonjour} après son ouverture, quels que soient les messages qu'elle envoie. Une
     * connexion déjà fermée dont la fin n'a jamais été notifiée (transport mort) est retirée directement.
     */
    public void fermerLesSessionsMuettes(Duration silenceMax, Duration attenteBonjour) {
        long silenceNanos = silenceMax.toNanos();
        long attenteNanos = attenteBonjour.toNanos();
        for (SessionAgent s : connexions.values()) {
            boolean accueillie = s.estAccueillie();
            if (!s.estMuette(accueillie ? silenceNanos : attenteNanos)) {
                continue;
            }
            if (!s.estOuverte()) {
                terminer(s.id());
            } else if (accueillie) {
                log.info("Session {} de l'agent {} fermée : aucun battement depuis {} s", s.id(), s.agentId(),
                        silenceMax.toSeconds());
                s.fermer(CloseStatus.SESSION_NOT_RELIABLE.withReason("aucun battement reçu"));
            } else {
                log.info("Session {} de l'agent {} fermée : pas de BONJOUR en {} s", s.id(), s.agentId(),
                        attenteBonjour.toSeconds());
                s.fermer(CloseStatus.POLICY_VIOLATION.withReason("BONJOUR attendu"));
            }
        }
    }

    @PostConstruct
    void demarrer() {
        planif = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "agents-planif");
            t.setDaemon(true);
            return t;
        });
        long pingMs = TimeUnit.SECONDS.toMillis(proprietes.getPingSecondes());
        Duration silenceMax = Duration.ofSeconds(proprietes.getSilenceMaxSecondes());
        Duration attenteBonjour = Duration.ofSeconds(proprietes.getAttenteBonjourSecondes());
        planifier(this::pinger, pingMs, pingMs);
        planifier(() -> fermerLesSessionsMuettes(silenceMax, attenteBonjour), BALAYAGE_MS, BALAYAGE_MS);
    }

    /** Une exception ne doit jamais annuler la répétition d'une tâche. */
    private void planifier(Runnable tache, long departMs, long periodeMs) {
        planif.scheduleWithFixedDelay(() -> {
            try {
                tache.run();
            } catch (RuntimeException e) {
                log.warn("Tâche des sessions d'agents en échec ({})", e.getClass().getSimpleName());
            }
        }, departMs, periodeMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void arreter() {
        if (planif != null) {
            planif.shutdownNow();
        }
        fermerToutesLesSessions("arrêt du serveur");
    }

    /**
     * Capacités annoncées au BONJOUR : rognées, sans vide ni doublon ni virgule, jointes par des virgules. Les noms qui
     * ne tiennent plus dans la colonne sont écartés en entier (jamais un nom coupé). Aucune capacité = {@code null}.
     */
    static String capacitesAnnoncees(List<String> annoncees) {
        Set<String> noms = new LinkedHashSet<>();
        if (annoncees != null) {
            for (String c : annoncees) {
                if (c != null && !c.isBlank() && c.indexOf(',') < 0) {
                    noms.add(c.trim());
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String nom : noms) {
            int longueur = sb.length() + (sb.length() == 0 ? 0 : 1) + nom.length();
            if (longueur > CAPACITES_MAX) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(nom);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static String tronquer(String valeur, int max) {
        return valeur == null || valeur.length() <= max ? valeur : valeur.substring(0, max);
    }
}
