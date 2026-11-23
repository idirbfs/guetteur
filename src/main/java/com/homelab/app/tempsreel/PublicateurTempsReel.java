package com.homelab.app.tempsreel;

import com.homelab.app.scheduler.ClockService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Point d'entrée de l'émission : {@link #publier} est appelé par ceux qui changent un état (aspect sur les CAS des
 * dépôts, actions opérateur, création de production…).
 *
 * <p>Garanties :
 * <ul>
 *   <li><b>jamais avant le commit</b> : dans une transaction, l'événement est enregistré en {@code afterCommit}
 *       (annulée = rien n'est émis) ; hors transaction il part tout de suite ;</li>
 *   <li><b>jamais d'attente ni d'échec côté appelant</b> : seul un {@code offer} non bloquant dans une file mémoire
 *       bornée est fait sur son thread ; file pleine = événement perdu et compté ; toute exception est avalée ;</li>
 *   <li>un thread dédié ({@code temps-reel-dispatch}) complète l'événement, le diffuse aux sessions locales puis
 *       l'écrit dans l'outbox pour les autres répliques ; l'ordre d'émission est conservé.</li>
 * </ul>
 */
@Component
public class PublicateurTempsReel {

    private static final Logger log = LoggerFactory.getLogger(PublicateurTempsReel.class);
    private static final int TAILLE_MAX_LOT = 200;

    private final TempsReelProperties proprietes;
    private final ClockService clock;
    private final TempsReelMetrics metrics;
    private final ConcentrateurSessions concentrateur;
    private final ResolveurContexte contexte;
    private final RelaisOutbox outbox;
    private final BlockingQueue<EvenementTempsReel> file;
    private volatile Abonnes abonnes;
    private volatile boolean arret;
    private Thread dispatch;

    public PublicateurTempsReel(TempsReelProperties proprietes, ClockService clock, TempsReelMetrics metrics,
                                ConcentrateurSessions concentrateur, ResolveurContexte contexte,
                                RelaisOutbox outbox) {
        this.proprietes = proprietes;
        this.clock = clock;
        this.metrics = metrics;
        this.concentrateur = concentrateur;
        this.contexte = contexte;
        this.outbox = outbox;
        this.file = new ArrayBlockingQueue<>(proprietes.getPublishQueueSize());
    }

    /** Abonnés internes (facultatif : absent dans les tests unitaires). */
    @Autowired(required = false)
    void setAbonnes(Abonnes abonnes) {
        this.abonnes = abonnes;
    }

    /** Relais Redis des indices entre répliques (#152) : présent seulement si {@code scheduler.realtime.relais=redis}. */
    private volatile RelaisRedis relaisRedis;

    @Autowired(required = false)
    void setRelaisRedis(RelaisRedis relaisRedis) {
        this.relaisRedis = relaisRedis;
    }

    /**
     * Un client local non navigateur (agent d'exécution) vient de se connecter : la lecture de l'outbox repart de sa
     * fin, comme pour le premier navigateur, pour ne pas manquer ce qui est écrit entre cette connexion et la prochaine
     * période de lecture. Ne lève jamais.
     */
    public void clientLocalConnecte() {
        try {
            outbox.initialiser();
        } catch (RuntimeException e) {
            log.warn("Initialisation de la lecture de l'outbox en échec ({})", e.getClass().getSimpleName());
        }
    }

    @PostConstruct
    void demarrer() {
        dispatch = new Thread(this::boucle, "temps-reel-dispatch");
        dispatch.setDaemon(true);
        dispatch.start();
    }

    @PreDestroy
    void arreter() {
        arret = true;
        if (dispatch != null) {
            dispatch.interrupt();
        }
    }

    /**
     * Annonce un changement d'état. À appeler au moment où l'état est modifié : l'émission réelle est différée
     * après le commit de la transaction en cours.
     */
    public void publier(EvenementTempsReel evenement) {
        if (!proprietes.isEnabled()) {
            return;
        }
        try {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        deposer(evenement);
                    }
                });
            } else {
                deposer(evenement);
            }
        } catch (RuntimeException e) {
            // le canal temps réel ne doit jamais faire échouer une transition d'état
            metrics.perte(TempsReelMetrics.FILE);
            log.warn("Événement temps réel non enregistré ({})", e.getClass().getSimpleName());
        }
    }

    private void deposer(EvenementTempsReel evenement) {
        try {
            if (file.offer(evenement.avecTs(clock.now().truncatedTo(ChronoUnit.MILLIS)))) {
                metrics.evenementEmis();
            } else {
                metrics.perte(TempsReelMetrics.FILE);
            }
        } catch (RuntimeException e) {
            metrics.perte(TempsReelMetrics.FILE);
        }
    }

    private void boucle() {
        List<EvenementTempsReel> lot = new ArrayList<>(TAILLE_MAX_LOT);
        while (!arret) {
            try {
                lot.clear();
                lot.add(file.take());
                file.drainTo(lot, TAILLE_MAX_LOT - 1);
                traiter(lot);
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                // jamais de mort silencieuse du thread de diffusion
                log.warn("Lot d'événements temps réel abandonné ({})", e.getClass().getSimpleName());
            }
        }
    }

    private void traiter(List<EvenementTempsReel> lot) {
        List<EvenementTempsReel> complets = new ArrayList<>(lot.size());
        java.util.Map<Long, long[]> contextes;
        try {
            contextes = contexte.contextesDesRuns(lot); // une requête pour tous les RUN_UPDATED du lot (#147)
        } catch (RuntimeException e) {
            contextes = null; // repli : lecture unitaire, comme avant
        }
        for (EvenementTempsReel brut : lot) {
            try {
                EvenementTempsReel complet = contexte.completer(brut, contextes);
                if (complet == null) {
                    metrics.perte(TempsReelMetrics.RESOLUTION); // chaîne, production ou run supprimé entre-temps
                } else {
                    complets.add(complet);
                }
            } catch (RuntimeException e) {
                metrics.perte(TempsReelMetrics.RESOLUTION);
                log.warn("Événement temps réel non complété ({})", e.getClass().getSimpleName());
            }
        }
        // d'abord les clients de cette réplique (latence minimale), ensuite les autres répliques par l'outbox
        for (EvenementTempsReel complet : complets) {
            try {
                concentrateur.diffuser(complet); // dépose dans des files : aucun appel réseau sur ce thread
            } catch (RuntimeException e) {
                log.warn("Diffusion locale en échec ({})", e.getClass().getSimpleName());
            }
        }
        Abonnes internes = abonnes;
        if (internes != null) {
            for (EvenementTempsReel complet : complets) {
                internes.notifier(complet); // abonnés : ne font que déposer un travail (voir AbonneEvenements)
            }
        }
        // autres répliques : par Redis si le relais est actif et joignable, sinon (ou en cas d'échec) par l'outbox
        RelaisRedis redis = relaisRedis;
        if (redis == null || !redis.publier(complets)) {
            outbox.ecrire(complets);
        }
    }
}
