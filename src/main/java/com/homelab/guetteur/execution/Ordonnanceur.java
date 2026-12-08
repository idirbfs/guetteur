package com.homelab.guetteur.execution;

import com.homelab.guetteur.livestatus.Donnees;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lance chaque contrôle à son heure. shortcut: file et états en mémoire d'une seule JVM, exécution locale ;
 * Redis et workers distants quand une machine ne suffit plus.
 */
public class Ordonnanceur implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Ordonnanceur.class);

    /** Activité depuis le bilan précédent. Retard : écart entre l'heure prévue et le lancement. */
    public record Bilan(long executes, long creneauxSautes, int enVol, long retardP50Ms, long retardP99Ms,
            long dureeMoyenneMs) {
    }

    private record Tache(Donnees.Surveille cible, long prevu) implements Delayed {
        @Override
        public long getDelay(TimeUnit unite) {
            return unite.convert(prevu - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
        }

        @Override
        public int compareTo(Delayed autre) {
            return Long.compare(prevu, ((Tache) autre).prevu);
        }
    }

    private final Donnees donnees;
    private final Executant executant;
    private final int paralleles;
    private final DelayQueue<Tache> file = new DelayQueue<>();
    private final List<Thread> fils = new ArrayList<>();
    private final AtomicInteger enVol = new AtomicInteger();
    private final LongAdder sautes = new LongAdder();
    private final ConcurrentLinkedQueue<long[]> mesures = new ConcurrentLinkedQueue<>();

    public Ordonnanceur(Donnees donnees, Executant executant, int paralleles) {
        this.donnees = donnees;
        this.executant = executant;
        this.paralleles = paralleles;
    }

    public void demarrer() {
        long maintenant = System.currentTimeMillis();
        for (var cible : donnees.surveilles()) {
            var d = cible.definition();
            // premier lancement étalé sur l'intervalle
            long decalage = Math.floorMod((d.hote() + "/" + d.service()).hashCode(), d.intervalle().toMillis());
            file.add(new Tache(cible, maintenant + decalage));
        }
        for (int i = 0; i < paralleles; i++) {
            fils.add(Thread.ofPlatform().daemon().name("controle-" + i).start(this::boucle));
        }
        LOG.info("{} contrôles planifiés, {} en parallèle au plus", donnees.surveilles().size(), paralleles);
    }

    private void boucle() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                traiter(file.take());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void traiter(Tache tache) {
        var definition = tache.cible().definition();
        var ligne = tache.cible().ligne();
        long retard = Math.max(0, System.currentTimeMillis() - tache.prevu());
        long intervalle = definition.intervalle().toMillis();
        enVol.incrementAndGet();
        try {
            var resultat = executant.executer(definition.arguments());
            var changements = Etats.suivant(ligne, resultat, definition.service() == null,
                    Instant.now().getEpochSecond());
            if (changements.get("state_type").equals(0)) {
                intervalle = definition.reessai().toMillis();
            }
            long suivant = tache.prevu() + intervalle;
            long maintenant = System.currentTimeMillis();
            if (suivant <= maintenant) {
                long manques = (maintenant - suivant) / intervalle + 1;
                sautes.add(manques);
                suivant += manques * intervalle;
            }
            changements.put("latency", retard / 1000.0);
            changements.put("next_check", suivant / 1000);
            ligne.maj(changements);
            mesures.add(new long[] {retard, resultat.dureeMs()});
            file.add(new Tache(tache.cible(), suivant));
        } catch (RuntimeException e) {
            // le contrôle ne doit jamais disparaître de la file
            LOG.error("Contrôle en échec : {} / {}", definition.hote(), definition.service(), e);
            file.add(new Tache(tache.cible(), System.currentTimeMillis() + intervalle));
        } finally {
            enVol.decrementAndGet();
        }
    }

    public Bilan bilan() {
        var retards = new ArrayList<Long>();
        long durees = 0;
        for (long[] m = mesures.poll(); m != null; m = mesures.poll()) {
            retards.add(m[0]);
            durees += m[1];
        }
        long[] tries = retards.stream().mapToLong(Long::longValue).toArray();
        Arrays.sort(tries);
        int n = tries.length;
        return new Bilan(n, sautes.sumThenReset(), enVol.get(), n == 0 ? 0 : tries[n / 2],
                n == 0 ? 0 : tries[(int) (n * 0.99)], n == 0 ? 0 : durees / n);
    }

    @Override
    public void close() throws InterruptedException {
        fils.forEach(Thread::interrupt);
        for (Thread fil : fils) {
            fil.join(2000);
        }
    }
}
