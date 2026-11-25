package com.homelab.app.tempsreel;

import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.Evenement;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.moteur.SourceConfiguration;
import com.homelab.app.scheduler.ClockService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Source des indices {@code RUN_UPDATED} et {@code PRODUCTION_UPDATED} en mode moteur {@code redis} : remplace l'outbox
 * {@code realtime_event} et la résolution SQL du contexte. Chaque réplique lit TOUT le stream {@code app0000:evenements}
 * de CHAQUE shard, avec un curseur par shard (pas de groupe de consommateurs : elle sert ses propres clients) et diffuse à ses sessions et à ses abonnés internes.
 *
 * <p><b>Contexte</b> : un événement porte {@code chaine} et {@code env} s'ils sont connus de l'écrivain ; sinon la chaîne
 * est lue sur la production (cache borné) et l'environnement vient de la source de configuration (déjà en cache). Chaîne
 * introuvable : événement abandonné et compté ({@code raison="resolution"}), jamais diffusé sans contexte (filtre d'accès).
 *
 * <p><b>Curseur</b> : sans client, le curseur suit la fin du flux (une lecture d'un élément) ; un premier client ne reçoit
 * donc pas l'ancien. Une erreur du magasin laisse le curseur en place (reprise au cycle suivant) et est comptée
 * ({@code raison="flux"}), sans détail dans le journal. Rien de métier ne passe : identifiants et statut seulement.
 */
@Component
@ConditionalOnExpression("'${scheduler.moteur.mode:postgres}'=='redis'")
public class RelaisFlux {

    private static final Logger log = LoggerFactory.getLogger(RelaisFlux.class);
    private static final int BORNE_CACHE = 100_000;
    /** Avant cet instant (ms), l'identifiant du flux n'est pas une date (magasin mémoire) : on prend l'horloge. */
    private static final long DATE_PLAUSIBLE_MS = 1_000_000_000_000L;
    /** Étiquette de {@link SourceConfiguration#contexte} pour une chaîne qui n'existe plus. */
    private static final String INCONNUE = "inconnue";

    private final MagasinExecutions magasin;
    private final Function<Long, String> environnement;
    private final Consumer<EvenementTempsReel> diffusion;
    private final BooleanSupplier aDesClients;
    private final TempsReelProperties proprietes;
    private final TempsReelMetrics metrics;
    private final ClockService clock;
    private final Map<Long, Long> chaineParProduction = new ConcurrentHashMap<>();
    /** Un curseur par shard (une seule case sans sharding), chacun sur le flux de SON shard. */
    private java.util.concurrent.atomic.AtomicReferenceArray<String> curseurs;
    private volatile boolean arret;
    private Thread fil;

    @Autowired
    RelaisFlux(MagasinExecutions magasin, SourceConfiguration source, ConcentrateurSessions concentrateur,
               ObjectProvider<Abonnes> abonnes, TempsReelProperties proprietes, TempsReelMetrics metrics,
               ClockService clock) {
        this(magasin, chaine -> {
            String code = source.contexte(chaine).environnement();
            return INCONNUE.equals(code) ? null : code;
        }, e -> {
            concentrateur.diffuser(e);
            Abonnes a = abonnes.getIfAvailable();
            if (a != null) {
                a.notifier(e); // réveil de la remise des agents : dépose seulement un travail
            }
        }, () -> {
            if (concentrateur.nombre() > 0) {
                return true;
            }
            Abonnes a = abonnes.getIfAvailable();
            return a != null && a.clientsLocaux() > 0;
        }, proprietes, metrics, clock);
    }

    RelaisFlux(MagasinExecutions magasin, Function<Long, String> environnement, Consumer<EvenementTempsReel> diffusion,
               BooleanSupplier aDesClients, TempsReelProperties proprietes, TempsReelMetrics metrics, ClockService clock) {
        this.magasin = magasin;
        this.environnement = environnement;
        this.diffusion = diffusion;
        this.aDesClients = aDesClients;
        this.proprietes = proprietes;
        this.metrics = metrics;
        this.clock = clock;
    }

    /**
     * Démarre la lecture une fois l'application prête (jamais pendant la création du contexte : la diffusion atteint des
     * beans d'agents qui dépendent du temps réel).
     */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    void demarrer() {
        if (!proprietes.isEnabled() || fil != null) {
            return;
        }
        if (!"redis".equals(proprietes.getRelais())) {
            log.warn("Mode moteur redis sans scheduler.realtime.relais=redis : les indices de production, de conception"
                    + " (CHAIN_UPDATED) et d'agent (AGENT_UPDATED) émis hors du stream ne sont pas relayés entre répliques (plus d'outbox)");
        }
        fil = new Thread(this::boucler, "temps-reel-flux");
        fil.setDaemon(true);
        fil.start();
    }

    @PreDestroy
    void arreter() {
        arret = true;
        if (fil != null) {
            fil.interrupt();
        }
    }

    private void boucler() {
        while (!arret) {
            cycle();
            try {
                Thread.sleep(proprietes.getFluxMs());
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /**
     * Un passage : lit et diffuse les événements arrivés depuis le dernier, shard par shard (curseurs indépendants : un
     * événement émis sur un shard est publié une fois, par le curseur de ce shard). Ne lève jamais ; la panne d'un shard
     * n'empêche pas la lecture des autres.
     */
    synchronized void cycle() {
        if (curseurs == null) {
            int n;
            try {
                n = Math.max(1, magasin.nombreDeShards());
            } catch (UnsupportedOperationException e) {
                n = 1; // magasin sans notion de shard
            }
            curseurs = new java.util.concurrent.atomic.AtomicReferenceArray<>(n);
        }
        boolean clients;
        try {
            clients = aDesClients.getAsBoolean();
        } catch (RuntimeException e) {
            clients = false;
        }
        for (int shard = 0; shard < curseurs.length(); shard++) {
            cycle(shard, clients);
        }
    }

    private void cycle(int shard, boolean clients) {
        MagasinExecutions flux = curseurs.length() > 1 ? magasin.pourShard(shard) : magasin;
        try {
            if (!clients || curseurs.get(shard) == null) {
                curseurs.set(shard, flux.finDuFlux());
                return;
            }
            int lot = proprietes.getFluxLot();
            List<Evenement> lus;
            do {
                lus = flux.evenements(curseurs.get(shard), lot);
                for (Evenement lu : lus) {
                    traiter(lu);
                    curseurs.set(shard, lu.id());
                }
            } while (lus.size() >= lot);
        } catch (RuntimeException e) {
            if (arret) {
                return; // interruption à l'arrêt : pas une panne
            }
            metrics.perte(TempsReelMetrics.FLUX);
            log.warn("Lecture du flux d'événements temps réel en échec ({})", e.getClass().getSimpleName());
        }
    }

    private void traiter(Evenement lu) {
        try {
            long chaine = lu.chaineId() > 0 ? lu.chaineId() : chaineDe(lu.productionId());
            String env = lu.environnement() != null ? lu.environnement() : (chaine > 0 ? environnement.apply(chaine) : null);
            if (chaine <= 0 || env == null) {
                metrics.perte(TempsReelMetrics.RESOLUTION); // chaîne ou production disparue : rien à annoncer
                return;
            }
            Instant ts = horodatage(lu.id());
            String statut = lu.statut().name();
            EvenementTempsReel e = (lu.deProduction()
                    ? EvenementTempsReel.production(chaine, lu.productionId(), statut, env)
                    : EvenementTempsReel.run(chaine, lu.productionId(), lu.runId(), statut, env)).avecTs(ts);
            metrics.evenementEmis();
            diffusion.accept(e);
        } catch (RuntimeException e) {
            metrics.perte(TempsReelMetrics.RESOLUTION);
            log.warn("Événement du flux temps réel non diffusé ({})", e.getClass().getSimpleName());
        }
    }

    /** Chaîne de la production (0 si elle n'existe plus), en cache borné. */
    private long chaineDe(long production) {
        Long connue = chaineParProduction.get(production);
        if (connue != null) {
            return connue;
        }
        long chaine = magasin.production(production).map(EtatProduction::chaineId).orElse(0L);
        if (chaine > 0) {
            if (chaineParProduction.size() >= BORNE_CACHE) {
                chaineParProduction.clear();
            }
            chaineParProduction.put(production, chaine);
        }
        return chaine;
    }

    private Instant horodatage(String id) {
        try {
            long ms = Long.parseLong(id.substring(0, id.indexOf('-')));
            if (ms >= DATE_PLAUSIBLE_MS) {
                return Instant.ofEpochMilli(ms);
            }
        } catch (RuntimeException e) {
            // identifiant inattendu : horloge du service
        }
        return clock.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    }
}
