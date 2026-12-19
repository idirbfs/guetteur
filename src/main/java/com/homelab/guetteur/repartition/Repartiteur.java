package com.homelab.guetteur.repartition;

import com.homelab.guetteur.config.Configuration;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Répartition dynamique des hôtes entre les réplicas vivants. Chaque réplica signale sa présence ; l'un d'eux, le chef
 * (verrou du {@link Registre}), calcule l'{@link Affectation} et la publie. Les autres la suivent à chaud, en deux temps
 * pour qu'un hôte ne soit jamais contrôlé par deux réplicas : ceux qui perdent des hôtes les retirent, écrivent leur
 * dernier état et acquittent ; ceux qui en gagnent attendent ces acquittements (au plus {@code transfert}) avant de
 * les prendre. Un réplica qui démarre applique la même attente.
 *
 * <p>Le chef recalcule : quand l'ensemble des vivants a changé et reste stable pendant {@code stabilisation} (un pod qui
 * redémarre ne déclenche rien) ; tous les {@code reevaluation}, quand un hôte est apparu ou parti, ou quand la charge
 * mesurée est devenue trop inégale ({@code seuil}, voir {@link Repartition#desequilibre}) et que le nouveau calcul la
 * réduit. Le chef n'est pas un point unique : s'il tombe, le verrou expire et un autre le remplace.
 */
public class Repartiteur implements AutoCloseable {
    private static final long AVIS_TOUTES_LES_MS = 10_000;


    private static final Logger LOG = LoggerFactory.getLogger(Repartiteur.class);

    /** Réglages de la répartition ; durées de {@code guetteur.partage}. */
    public record Reglages(int total, Duration battement, Duration stabilisation, Duration reevaluation, double seuil,
            double tolerance, Duration transfert, Duration isolement) {
    }

    /** Ce que le réplica fait quand ses hôtes changent : ne garder que {@code hotes}, sans redémarrer. */
    public interface Application {
        void appliquer(Set<String> hotes);
    }

    /** Hôtes à prendre dès que les réplicas qui les perdent ont acquitté {@code generation}, ou à {@code limite}. */
    private record Attente(long generation, Set<Integer> membres, Set<String> cible, long limite) {
    }

    private final Registre registre;
    private final int indice;
    private final Reglages reglages;
    private final Supplier<Configuration> configuration;
    private final Supplier<Map<String, Double>> durees;
    private final LongSupplier horloge;
    private final Consumer<Duration> pause;
    private ScheduledExecutorService minuteur;
    private Set<Integer> dernierVus = Set.of();
    private long vusDepuis;
    private long dernierCalcul;
    private volatile boolean etaitChef;
    private long generationVue;
    private Set<String> miens = Set.of();
    private Set<String> tous = Set.of();
    private Application application = hotes -> { };
    private Runnable repli = () -> { };
    private Attente attente;
    private volatile boolean actif;
    private Affectation courante;
    private long dernierBattement;
    private boolean isole;
    private Runnable fermeture = () -> { };

    /**
     * @param configuration relue par le chef à chaque calcul
     * @param durees durée mesurée de chaque contrôle en secondes, clé « hôte\nservice » (les états de Redis)
     * @param pause attente entre deux essais pendant {@link #attendre} ; {@code Thread.sleep} en production
     */
    public Repartiteur(Registre registre, int indice, Reglages reglages, Supplier<Configuration> configuration,
            Supplier<Map<String, Double>> durees, LongSupplier horlogeMs, Consumer<Duration> pause) {
        this.registre = registre;
        this.indice = indice;
        this.reglages = reglages;
        this.configuration = configuration;
        this.durees = durees;
        this.horloge = horlogeMs;
        this.pause = pause;
        this.dernierBattement = horlogeMs.getAsLong();
    }

    /** Ce qu'il faut fermer avec le répartiteur (par exemple la connexion qui lit les durées). */
    public Repartiteur avecFermeture(Runnable fermeture) {
        this.fermeture = fermeture;
        return this;
    }

    /**
     * Bloque jusqu'à ce qu'une affectation compte ce réplica parmi ses membres, puis jusqu'à ce que les autres aient
     * acquitté cette affectation (ils ont alors rendu les hôtes qu'elle me donne) ou que {@code transfert} soit écoulé.
     * Un réplica qui revient après un redémarrage la trouve tout de suite ; le tout premier attend que la présence se
     * stabilise.
     */
    /** Ce réplica était chef au dernier tour (sans appeler le registre). */
    public boolean estChef() {
        return etaitChef;
    }

    public Affectation attendre() {
        long dernierAvis = 0;
        var recherche = new Recherche();
        while (true) {
            try {
                tic();
                var prete = avancer(recherche);
                if (prete != null) {
                    return prete;
                }
            } catch (RuntimeException e) {
                LOG.warn("Répartition : registre injoignable, nouvel essai : {}", e.getMessage());
            }
            dernierAvis = signaler(recherche, dernierAvis);
            pause.accept(reglages.battement());
        }
    }

    /** L'affectation trouvée et l'heure limite d'attente des acquittements. */
    private static final class Recherche {
        Affectation trouvee;
        long limite;
    }

    /** Un tour d'attente : cherche l'affectation, puis rend-la quand les autres ont acquitté (ou la limite passée). */
    private Affectation avancer(Recherche recherche) {
        if (recherche.trouvee == null) {
            var affectation = registre.lire();
            if (affectation.isPresent() && affectation.get().membres().contains(indice)) {
                recherche.trouvee = affectation.get();
                // un réplica qui démarre ne tient aucun hôte : il peut acquitter tout de suite, sans quoi deux
                // réplicas qui démarrent ensemble s'attendraient l'un l'autre
                registre.acquitter(recherche.trouvee.generation(), indice);
                recherche.limite = horloge.getAsLong() + reglages.transfert().toMillis();
            }
        }
        if (recherche.trouvee != null && (autresOntAcquitte(recherche.trouvee) || horloge.getAsLong() >= recherche.limite)) {
            return recherche.trouvee;
        }
        return null;
    }

    /** Dit toutes les 10 s ce qu'on attend ; rend l'instant du dernier avis. */
    private long signaler(Recherche recherche, long dernierAvis) {
        long maintenant = horloge.getAsLong();
        if (maintenant - dernierAvis < AVIS_TOUTES_LES_MS) {
            return dernierAvis;
        }
        LOG.info("Répartition : réplica {} en attente {}", indice,
                recherche.trouvee == null ? "d'une affectation" : "que les autres réplicas rendent ses hôtes");
        return maintenant;
    }

    private boolean autresOntAcquitte(Affectation affectation) {
        var vivants = registre.vivants();
        var acquittes = registre.acquittes(affectation.generation());
        return affectation.membres().stream().filter(m -> m != indice && vivants.contains(m))
                .allMatch(acquittes::contains);
    }

    /**
     * Retient les hôtes de ce réplica. Quand l'affectation suivante lui en donne d'autres, {@code application} est appelée,
     * sans redémarrage ; si elle échoue, {@code repli} est appelé (redémarrer : le démarrage reprend tout depuis zéro).
     *
     * @param tous les hôtes de la configuration
     */
    public synchronized void suivre(Affectation utilisee, Set<String> tous, Application application, Runnable repli) {
        this.generationVue = utilisee.generation();
        this.courante = utilisee;
        this.tous = tous;
        this.miens = hotesDe(utilisee);
        this.application = application;
        this.repli = repli;
        this.attente = null;
        registre.acquitter(utilisee.generation(), indice);
    }

    /**
     * Commence à appliquer les changements d'affectation. À appeler quand tout ce qui suit les hôtes est prêt (l'ordonnanceur,
     * les états, les commentaires) : avant, le battement continue mais l'affectation n'est pas appliquée.
     */
    public synchronized void activer() {
        actif = true;
        // tout de suite, sans attendre le prochain battement : l'ordonnanceur démarre juste après, sur les bons hôtes
        suivreChangement();
    }

    /**
     * La configuration vient d'être relue : {@code tous} sont ses hôtes. Les hôtes de ce réplica sont recalculés sur
     * l'affectation en cours (un hôte nouveau suit {@link Affectation#proprietaire}, pareil pour tous les réplicas) et
     * {@code application} est appelée même si leur liste n'a pas changé, parce que leur définition peut avoir changé.
     */
    public synchronized void recharger(Set<String> tous) {
        this.tous = tous;
        if (courante == null) {
            return;
        }
        var cible = hotesDe(courante);
        if (attente != null) {
            // un transfert est en cours : ne prendre que ce qu'on a déjà ; le reste viendra avec lui
            attente = new Attente(attente.generation(), attente.membres(), cible, attente.limite());
            var gardes = new HashSet<>(miens);
            gardes.retainAll(cible);
            appliquer(gardes, true);
        } else {
            appliquer(cible, true);
        }
    }

    /** Un battement toutes les {@code battement}, en arrière-plan. */
    public synchronized void demarrer() {
        minuteur = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("repartition").factory());
        minuteur.scheduleAtFixedRate(() -> {
            try {
                tic();
            } catch (RuntimeException e) {
                // Redis injoignable : on continue avec l'affectation en cours, mieux vaut ça que plus de supervision
                LOG.warn("Répartition : tour en échec : {}", e.getMessage());
            }
        }, reglages.battement().toMillis(), reglages.battement().toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Un battement : présence, calcul si ce réplica est le chef, détection d'un changement d'affectation. */
    public synchronized void tic() {
        long maintenant = horloge.getAsLong();
        try {
            registre.annoncer(indice);
            dernierBattement = maintenant;
            if (isole) {
                // le registre répond de nouveau : tout recalculer sur l'affectation, comme un réplica qui revient
                isole = false;
                generationVue = 0;
                LOG.info("Répartition : registre de nouveau joignable, reprise des hôtes");
            }
        } catch (RuntimeException e) {
            isoler(maintenant);
            throw e;
        }
        if (registre.chef()) {
            if (!etaitChef) {
                etaitChef = true;
                dernierCalcul = maintenant;
                vusDepuis = maintenant;
                dernierVus = Set.of();
                LOG.info("Répartition : le réplica {} est le chef", indice);
            }
            diriger(maintenant);
        } else {
            etaitChef = false;
        }
        if (actif) {
            suivreChangement();
        }
    }

    /**
     * Sans réponse du registre depuis {@code isolement} (0 : jamais), ce réplica cesse de contrôler : les autres l'ont
     * considéré mort et ont repris ses hôtes, qu'il contrôlerait sinon en double. Par défaut c'est désactivé : une panne
     * de Redis arrêterait alors toute la supervision.
     */
    private void isoler(long maintenant) {
        long delai = reglages.isolement().toMillis();
        if (delai > 0 && actif && !isole && maintenant - dernierBattement > delai) {
            isole = true;
            attente = null;
            LOG.warn("Répartition : registre injoignable depuis {} : ce réplica cesse de contrôler ses hôtes",
                    reglages.isolement());
            appliquer(Set.of(), true);
        }
    }

    private void diriger(long maintenant) {
        var vivants = registre.vivants();
        if (!Set.copyOf(vivants).equals(dernierVus)) {
            dernierVus = Set.copyOf(vivants);
            vusDepuis = maintenant;
        }
        if (vivants.isEmpty()) {
            return;
        }
        var courante = registre.lire();
        boolean membresChanges = courante.isEmpty() || !courante.get().membres().equals(vivants);
        if (membresChanges) {
            if (maintenant - vusDepuis >= reglages.stabilisation().toMillis()) {
                calculer(vivants, courante.orElse(null), maintenant, true);
            }
        } else if (maintenant - dernierCalcul >= reglages.reevaluation().toMillis()) {
            calculer(vivants, courante.get(), maintenant, false);
        }
    }

    /**
     * @param obligatoire les membres ont changé : publier même si l'affectation est la même
     */
    private void calculer(List<Integer> vivants, Affectation courante, long maintenant, boolean obligatoire) {
        dernierCalcul = maintenant;
        var c = configuration.get();
        var charges = Charge.parHote(c, durees.get(), LocalDate.now());
        var unites = Repartition.unites(c, charges, reglages.total());
        var precedente = courante == null ? Map.<String, Integer>of() : courante.hotes();
        var nouvelle = Repartition.repartir(unites, vivants, precedente, reglages.tolerance(),
                avis -> LOG.warn("Répartition : {}", avis));
        boolean hotesChanges = courante == null || !courante.hotes().keySet().equals(nouvelle.keySet());
        double avant = courante == null ? Double.MAX_VALUE : Repartition.desequilibre(unites, vivants, precedente);
        double apres = Repartition.desequilibre(unites, vivants, nouvelle);
        if (!obligatoire && !hotesChanges && !(avant > reglages.seuil() && apres < avant)) {
            LOG.debug("Répartition : déséquilibre {} sous le seuil {}, rien à changer", avant, reglages.seuil());
            return;
        }
        long generation = courante == null ? 1 : courante.generation() + 1;
        long deplaces = nouvelle.entrySet().stream().filter(e -> !e.getValue().equals(precedente.get(e.getKey()))).count();
        registre.publier(new Affectation(generation, maintenant / 1000, List.copyOf(vivants), nouvelle));
        LOG.info("Répartition : affectation {} publiée, réplicas {}, {} hôtes dont {} déplacés, déséquilibre {} puis {}",
                generation, vivants, nouvelle.size(), deplaces, avant == Double.MAX_VALUE ? "-" : "%.3f".formatted(avant),
                "%.3f".formatted(apres));
    }

    private void suivreChangement() {
        if (attente != null) {
            avancerAttente();
        }
        long generation = registre.generation();
        if (generation == generationVue || generation == 0 || tous.isEmpty()) {
            return;
        }
        generationVue = generation;
        var affectation = registre.lire();
        if (affectation.isEmpty()) {
            return;
        }
        courante = affectation.get();
        var cible = hotesDe(affectation.get());
        if (cible.equals(miens) && attente == null) {
            registre.acquitter(generation, indice);
            return;
        }
        // premier temps : rendre ce qu'on perd ; ce qu'on gagne attend que les autres l'aient rendu
        var gardes = new HashSet<>(miens);
        gardes.retainAll(cible);
        var arrivent = new HashSet<>(cible);
        arrivent.removeAll(miens);
        LOG.info("Répartition : affectation {} : {} hôtes de ce réplica partent, {} arrivent", generation,
                miens.size() - gardes.size(), arrivent.size());
        if (!appliquer(gardes)) {
            return;
        }
        registre.acquitter(generation, indice);
        attente = new Attente(generation, Set.copyOf(affectation.get().membres()), cible,
                horloge.getAsLong() + reglages.transfert().toMillis());
        avancerAttente();
    }

    private void avancerAttente() {
        var vivants = registre.vivants();
        var acquittes = registre.acquittes(attente.generation());
        boolean rendus = attente.membres().stream().filter(m -> m != indice && vivants.contains(m))
                .allMatch(acquittes::contains);
        if (!rendus && horloge.getAsLong() < attente.limite()) {
            return;
        }
        if (!rendus) {
            LOG.warn("Répartition : affectation {} : réplicas sans acquittement après {}, prise des hôtes quand même",
                    attente.generation(), reglages.transfert());
        }
        var cible = attente.cible();
        attente = null;
        appliquer(cible);
    }

    /** Faux, après avoir demandé le redémarrage de repli, si l'application a échoué. */
    private boolean appliquer(Set<String> hotes) {
        return appliquer(hotes, false);
    }

    private boolean appliquer(Set<String> hotes, boolean forcer) {
        if (!forcer && hotes.equals(miens)) {
            return true;
        }
        try {
            application.appliquer(hotes);
            miens = hotes;
            return true;
        } catch (RuntimeException e) {
            LOG.error("Répartition : application à chaud impossible, redémarrage", e);
            repli.run();
            return false;
        }
    }

    private Set<String> hotesDe(Affectation affectation) {
        return tous.stream().filter(h -> affectation.proprietaire(h) == indice).collect(Collectors.toSet());
    }

    @Override
    public void close() {
        if (minuteur != null) {
            minuteur.shutdownNow();
        }
        registre.close();
        fermeture.run();
    }
}
