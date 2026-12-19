package com.homelab.guetteur.repartition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.homelab.guetteur.config.Configuration;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Plusieurs pods dans un seul fil, sur un registre en mémoire et une horloge qu'on avance à la main. */
class RepartiteurTest {

    private static final Duration BATTEMENT = Duration.ofSeconds(5);
    private static final Duration PRESENCE = Duration.ofSeconds(15);
    private static final Repartiteur.Reglages REGLAGES = new Repartiteur.Reglages(4, BATTEMENT, Duration.ofSeconds(30),
            Duration.ofMinutes(10), 0.2, 0.1, Duration.ofSeconds(15), Duration.ZERO);

    private static final Repartiteur.Reglages ISOLES = new Repartiteur.Reglages(4, BATTEMENT, Duration.ofSeconds(30),
            Duration.ofMinutes(10), 0.2, 0.1, Duration.ofSeconds(15), Duration.ofSeconds(10));

    private final AtomicLong horloge = new AtomicLong(1_000_000);
    private final Map<String, Double> durees = new HashMap<>();
    private final List<Pod> pods = new ArrayList<>();
    /** Qui contrôle chaque hôte à cet instant : jamais deux pods pour le même. */
    private final Map<String, Integer> controleurs = new HashMap<>();
    private RegistreMemoire.Commun commun;
    private List<String> noms;
    private Configuration configuration;

    private static Configuration.Supervise hote(String nom) {
        return new Configuration.Supervise(nom, null, nom, "127.0.0.1", "c", List.of("c"), Duration.ofMinutes(1),
                Duration.ofMinutes(1), 1);
    }

    private static Configuration.Supervise service(String hote) {
        return new Configuration.Supervise(hote, "s", hote, "127.0.0.1", "c", List.of("c"), Duration.ofMinutes(1),
                Duration.ofMinutes(1), 1);
    }

    @BeforeEach
    void preparer() {
        commun = new RegistreMemoire.Commun(horloge::get);
        noms = IntStream.range(0, 40).mapToObj(i -> "h" + i).toList();
        configuration = new Configuration(noms.stream().map(RepartiteurTest::hote).toList(),
                noms.stream().map(RepartiteurTest::service).toList());
    }

    private final class Pod {
        final int indice;
        final Repartiteur repartiteur;
        int applications;
        int replis;
        Affectation utilisee;
        boolean vivant = true;

        boolean echec;
        /** Le registre ne répond plus à ce pod. */
        boolean panne;

        Pod(int indice) {
            this(indice, false, REGLAGES);
        }

        Pod(int indice, boolean sourd) {
            this(indice, sourd, REGLAGES);
        }

        /** @param sourd bat et suit l'affectation mais n'acquitte jamais : un pod bloqué ne doit pas bloquer les autres */
        Pod(int indice, boolean sourd, Repartiteur.Reglages reglages) {
            this.indice = indice;
            var registre = new RegistreMemoire(commun, "pod-" + indice, PRESENCE, PRESENCE) {
                @Override
                public void acquitter(long generation, int i) {
                    if (!sourd) {
                        super.acquitter(generation, i);
                    }
                }

                @Override
                public void annoncer(int i) {
                    if (panne) {
                        throw new IllegalStateException("registre injoignable");
                    }
                    super.annoncer(i);
                }
            };
            // attendre : le temps passe, et les autres pods vivants continuent de battre
            repartiteur = new Repartiteur(registre, indice, reglages, () -> configuration, () -> durees, horloge::get,
                    d -> avancer(d));
            pods.add(this);
        }

        /** Démarre comme Guetteur : attend son affectation, contrôle ses hôtes, puis suit les changements. */
        Pod demarrer() {
            demarrerSansActiver();
            repartiteur.activer();
            return this;
        }

        /** Tout est démarré sauf le dernier pas : l'application n'est pas encore prête à suivre les changements. */
        Pod demarrerSansActiver() {
            utilisee = repartiteur.attendre();
            controler(noms.stream().filter(h -> utilisee.proprietaire(h) == indice).collect(Collectors.toSet()));
            // le repli redémarre le processus : il ne contrôle plus rien
            repartiteur.suivre(utilisee, Set.copyOf(noms), this::controler, () -> {
                replis++;
                controleurs.values().removeIf(i -> i == indice);
            });
            return this;
        }

        /** Ce que fait Guetteur : cesser de contrôler les hôtes perdus, contrôler les gagnés. */
        void controler(Set<String> hotes) {
            applications++;
            if (echec) {
                throw new IllegalStateException("tables impossibles");
            }
            controleurs.entrySet().removeIf(e -> e.getValue() == indice && !hotes.contains(e.getKey()));
            for (String h : hotes) {
                Integer autre = controleurs.put(h, indice);
                if (autre != null && autre != indice) {
                    fail("l'hôte " + h + " est contrôlé par les pods " + autre + " et " + indice);
                }
            }
        }

        Set<String> hotes() {
            return controleurs.entrySet().stream().filter(e -> e.getValue() == indice).map(Map.Entry::getKey)
                    .collect(Collectors.toSet());
        }

        void mourir() {
            vivant = false;
            controleurs.values().removeIf(i -> i == indice);
        }
    }

    private void avancer(Duration duree) {
        for (long t = 0; t < duree.toMillis(); t += BATTEMENT.toMillis()) {
            horloge.addAndGet(BATTEMENT.toMillis());
            for (var p : new ArrayList<>(pods)) {
                if (p.vivant && p.utilisee != null) {
                    try {
                        p.repartiteur.tic();
                    } catch (RuntimeException e) {
                        // le fil du répartiteur journalise et continue ; ici seule la panne voulue est permise
                        if (!p.panne) {
                            throw e;
                        }
                    }
                }
            }
        }
    }

    private long generationPubliee() {
        return new RegistreMemoire(commun, "lecteur", PRESENCE, PRESENCE).generation();
    }

    private Pod[] deuxPodsStables() {
        var p0 = new Pod(0).demarrer();
        var p1 = new Pod(1).demarrer();
        avancer(Duration.ofSeconds(20));
        return new Pod[] {p0, p1};
    }

    @Test
    void lePremierPodAttendQueLaPresenceSeStabiliseEtPrendToutLeMonde() {
        long avant = horloge.get();
        var p0 = new Pod(0).demarrer();
        assertTrue(horloge.get() - avant >= 30_000, "a dû attendre la stabilisation");
        assertEquals(40, p0.hotes().size());
        assertEquals(1, p0.utilisee.generation());
    }

    @Test
    void unSecondPodPrendSaPartSansRedemarrerNiControlerEnDouble() {
        var p0 = new Pod(0).demarrer();
        var p1 = new Pod(1).demarrer();
        avancer(Duration.ofSeconds(20));
        assertEquals(40, p0.hotes().size() + p1.hotes().size());
        assertTrue(p1.hotes().size() >= 15 && p1.hotes().size() <= 25, "part du nouveau pod : " + p1.hotes().size());
        assertEquals(0, p0.replis + p1.replis, "aucun redémarrage");
        assertTrue(p0.applications >= 2, "le premier pod a rendu ses hôtes à chaud");
    }

    @Test
    void sansChangementDeMembresNiDeChargeRienNeBouge() {
        var ps = deuxPodsStables();
        long generation = generationPubliee();
        int applications = ps[0].applications + ps[1].applications;
        avancer(Duration.ofMinutes(35));
        assertEquals(generation, generationPubliee());
        assertEquals(applications, ps[0].applications + ps[1].applications);
    }

    @Test
    void unPodQuiDisparaitVoitSesHotesReprisParLAutre() {
        var ps = deuxPodsStables();
        ps[1].mourir();
        avancer(Duration.ofSeconds(70));
        assertEquals(40, ps[0].hotes().size());
        assertEquals(0, ps[0].replis);
    }

    @Test
    void unPodQuiRedemarreVitePerdRienEtNeDeclencheAucunCalcul() {
        var ps = deuxPodsStables();
        long generation = generationPubliee();
        ps[1].vivant = false;
        avancer(Duration.ofSeconds(10));
        ps[1].vivant = true;
        avancer(Duration.ofMinutes(2));
        assertEquals(generation, generationPubliee());
    }

    @Test
    void siLeChefDisparaitUnAutrePrendLaSuite() {
        var ps = deuxPodsStables();
        ps[0].mourir();
        avancer(Duration.ofSeconds(80));
        assertEquals(40, ps[1].hotes().size());
    }

    @Test
    void unPodQuiNAcquittePasNeBloquePasLesAutresAuDelaDuTempsDeTransfert() {
        var p0 = new Pod(0).demarrer();
        var p1 = new Pod(1, true).demarrer();
        avancer(Duration.ofSeconds(60));
        long avant = horloge.get();
        var p2 = new Pod(2).demarrer();
        assertTrue(horloge.get() - avant <= 90_000, "le nouveau pod finit par prendre ses hôtes");
        assertTrue(p2.hotes().size() > 0);
        assertEquals(40, p0.hotes().size() + p1.hotes().size() + p2.hotes().size());
    }

    @Test
    void uneChargeDevenueInegaleEstRedistribueeApresLaReevaluation() {
        var ps = deuxPodsStables();
        long generation = generationPubliee();
        // les hôtes du pod 0 deviennent lents : 3 s par contrôle au lieu du plancher
        var lourds = ps[0].hotes();
        lourds.forEach(h -> durees.put(h + "\ns", 3.0));
        avancer(Duration.ofMinutes(11));
        assertTrue(generationPubliee() > generation, "une nouvelle affectation devait être publiée");
        long chezP0 = ps[0].hotes().stream().filter(lourds::contains).count();
        long chezP1 = ps[1].hotes().stream().filter(lourds::contains).count();
        assertTrue(Math.abs(chezP0 - chezP1) <= 4, "les hôtes lents sont répartis : " + chezP0 + " et " + chezP1);
        assertEquals(40, ps[0].hotes().size() + ps[1].hotes().size());
        assertEquals(new HashSet<>(noms), controleurs.keySet());
    }

    @Test
    void uneApplicationQuiEchoueRepliSurLeRedemarrage() {
        var p0 = new Pod(0).demarrer();
        var p1 = new Pod(1).demarrer();
        avancer(Duration.ofSeconds(20));
        p1.echec = true;
        // un troisième pod arrive : le calcul prend des hôtes à p1, dont l'application échoue
        new Pod(2).demarrer();
        avancer(Duration.ofSeconds(20));
        assertEquals(1, p1.replis, "le repli (redémarrer) est appelé");
        assertEquals(0, p0.replis);
    }

    @Test
    void uneConfigurationRechargeeEstAppliqueeMemeSiLesHotesDuPodNeChangentPas() {
        var ps = deuxPodsStables();
        int avant = ps[0].applications;
        ps[0].repartiteur.recharger(Set.copyOf(noms));
        assertEquals(avant + 1, ps[0].applications, "une définition a pu changer : l'application est rappelée");
        assertEquals(40, ps[0].hotes().size() + ps[1].hotes().size());
    }

    @Test
    void unHoteNouveauDeLaConfigurationEstPrisParUnSeulPodAvantMemeLaPremiereReevaluation() {
        var ps = deuxPodsStables();
        long generation = generationPubliee();
        var tous = new HashSet<>(noms);
        IntStream.range(0, 10).mapToObj(i -> "nouveau" + i).forEach(tous::add);
        // chaque pod relit les fichiers de son côté : le contrôle en double ferait échouer controler()
        ps[0].repartiteur.recharger(tous);
        ps[1].repartiteur.recharger(tous);
        assertEquals(50, ps[0].hotes().size() + ps[1].hotes().size());
        assertEquals(tous, controleurs.keySet());
        assertEquals(generation, generationPubliee(), "aucun nouveau calcul n'a été nécessaire");
    }

    @Test
    void unPodSansRegistreCesseDeControlerAvantQueLesAutresNeReprennentSesHotes() {
        var p0 = new Pod(0, false, ISOLES).demarrer();
        var p1 = new Pod(1, false, ISOLES).demarrer();
        avancer(Duration.ofSeconds(20));
        assertTrue(p1.hotes().size() > 0);
        p1.panne = true;
        // la présence de p1 dure 15 s, l'isolement 10 s : p1 s'arrête avant que p0 ne le croie mort
        avancer(Duration.ofSeconds(90));
        assertEquals(0, p1.hotes().size());
        assertEquals(40, p0.hotes().size());
        p1.panne = false;
        avancer(Duration.ofMinutes(3));
        assertEquals(40, p0.hotes().size() + p1.hotes().size());
        assertEquals(0, p0.replis + p1.replis);
    }

    @Test
    void unPodQuiTermineSonDemarrageApresUnNouveauPodAppliqueLAffectationToutDeSuite() {
        var p0 = new Pod(0).demarrerSansActiver();
        var lecteur = new RegistreMemoire(commun, "p1", PRESENCE, PRESENCE);
        // un second réplica apparaît pendant que p0 démarre : le chef publie sans que p0 puisse encore l'appliquer
        for (int i = 0; i < 12; i++) {
            horloge.addAndGet(BATTEMENT.toMillis());
            lecteur.annoncer(1);
            p0.repartiteur.tic();
        }
        assertEquals(2, generationPubliee());
        assertEquals(40, p0.hotes().size(), "pas encore appliquée");
        p0.repartiteur.activer();
        assertTrue(p0.hotes().size() < 40, "rendue dès l'activation, sans attendre le battement suivant");
    }

    @Test
    void unSeulPodSeDitChefEtLAutreLaisseLaPlace() {
        var p0 = new Pod(0).demarrer();
        var p1 = new Pod(1).demarrer();
        avancer(Duration.ofSeconds(60));
        assertEquals(1, (p0.repartiteur.estChef() ? 1 : 0) + (p1.repartiteur.estChef() ? 1 : 0),
                "exactement un chef parmi les pods");
    }
}
