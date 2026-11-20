package com.homelab.app.instance;

import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Registre des instances du serveur (table {@code instance_serveur}, V36) : une ligne par démarrage de JVM, battement
 * périodique, état de vidange. Sert à savoir quelles instances sont vivantes (runs locaux orphelins sinon) et à transmettre
 * une demande de vidange de l'opérateur à l'instance visée (relue à son battement). Requêtes SQL simples, sans transaction
 * englobante : chaque écriture est une mise à jour ciblée.
 */
@Service
public class InstancesServeur {

    /** États d'une instance. */
    public enum Etat {
        /** Prend le lease et lance des runs normalement. */
        ACTIVE,
        /** L'opérateur a demandé la vidange ; l'instance la commence à son prochain battement. */
        VIDANGE_DEMANDEE,
        /** Plus aucun lancement ; attend la fin de ses runs locaux. */
        VIDANGE,
        /** Vidange manuelle terminée : l'instance vit, sans travail, jusqu'à son arrêt ou une reprise. */
        VIDEE,
        /** Arrêtée (fin de JVM) : ses runs encore RUNNING sont orphelins. */
        ARRETEE
    }

    public record Instance(String id, String pod, Instant demarreeLe, Instant battementLe, Etat etat,
                           Instant vidangeDepuis) {
    }

    private final JdbcTemplate jdbc;
    private final ClockService horloge;
    private final SchedulerProperties proprietes;

    public InstancesServeur(JdbcTemplate jdbc, ClockService horloge, SchedulerProperties proprietes) {
        this.jdbc = jdbc;
        this.horloge = horloge;
        this.proprietes = proprietes;
    }

    /** Inscription au démarrage (ACTIVE). Une ligne de même identifiant (impossible en pratique) est remplacée. */
    public void enregistrer(String id, String pod) {
        Timestamp maintenant = Timestamp.from(horloge.now());
        jdbc.update("delete from instance_serveur where id = ?", id);
        jdbc.update("insert into instance_serveur (id, pod, demarree_le, battement_le, etat) values (?, ?, ?, ?, ?)",
                id, pod, maintenant, maintenant, Etat.ACTIVE.name());
    }

    /** Battement : heure de vie mise à jour ; rend l'état en base (une demande de l'opérateur s'y lit). */
    public Etat battre(String id) {
        jdbc.update("update instance_serveur set battement_le = ? where id = ?", Timestamp.from(horloge.now()), id);
        return etat(id);
    }

    public Etat etat(String id) {
        List<String> etats = jdbc.queryForList("select etat from instance_serveur where id = ?", String.class, id);
        return etats.isEmpty() ? null : Etat.valueOf(etats.get(0));
    }

    /** Transition décidée par l'instance elle-même. {@code VIDANGE} pose l'heure de début de vidange si absente. */
    public void changerEtat(String id, Etat etat) {
        Timestamp maintenant = Timestamp.from(horloge.now());
        if (etat == Etat.VIDANGE) {
            jdbc.update("update instance_serveur set etat = ?, vidange_depuis = coalesce(vidange_depuis, ?), battement_le = ?"
                    + " where id = ?", etat.name(), maintenant, maintenant, id);
        } else if (etat == Etat.ACTIVE) {
            jdbc.update("update instance_serveur set etat = ?, vidange_depuis = null, battement_le = ? where id = ?",
                    etat.name(), maintenant, id);
        } else {
            jdbc.update("update instance_serveur set etat = ?, battement_le = ? where id = ?", etat.name(), maintenant, id);
        }
    }

    /** Demande de l'opérateur : seulement depuis ACTIVE. Faux si l'instance n'est pas (ou plus) active. */
    public boolean demanderVidange(String id) {
        return jdbc.update("update instance_serveur set etat = ? where id = ? and etat = ?",
                Etat.VIDANGE_DEMANDEE.name(), id, Etat.ACTIVE.name()) == 1;
    }

    /** Reprise demandée par l'opérateur : annule une vidange manuelle (jamais un arrêt). */
    public boolean demanderReprise(String id) {
        return jdbc.update("update instance_serveur set etat = ?, vidange_depuis = null where id = ? and etat in (?, ?, ?)",
                Etat.ACTIVE.name(), id, Etat.VIDANGE_DEMANDEE.name(), Etat.VIDANGE.name(), Etat.VIDEE.name()) == 1;
    }

    public List<Instance> lister() {
        return jdbc.query("select id, pod, demarree_le, battement_le, etat, vidange_depuis from instance_serveur"
                        + " order by demarree_le desc",
                (rs, i) -> new Instance(rs.getString(1), rs.getString(2), instant(rs.getTimestamp(3)),
                        instant(rs.getTimestamp(4)), Etat.valueOf(rs.getString(5)), instant(rs.getTimestamp(6))));
    }

    /** Vivante : pas ARRETEE et battement de moins de {@code scheduler.vidange.silence-max-secondes}. */
    public boolean vivante(Instance i) {
        return i.etat() != Etat.ARRETEE && i.battementLe() != null
                && i.battementLe().isAfter(horloge.now().minus(Duration.ofSeconds(proprietes.getVidange().getSilenceMaxSecondes())));
    }

    /** Identifiants des instances vivantes (une requête). */
    public Set<String> vivantes() {
        return lister().stream().filter(this::vivante).map(Instance::id).collect(Collectors.toSet());
    }

    /** Une autre instance vivante et ACTIVE existe : condition d'une vidange manuelle (le service ne se vide jamais entier). */
    public boolean autreInstanceActive(String id) {
        return lister().stream().anyMatch(i -> !i.id().equals(id) && i.etat() == Etat.ACTIVE && vivante(i));
    }

    /** Nombre de runs locaux RUNNING par instance (écran des instances). */
    public Map<String, Long> runsEnCours() {
        return jdbc.query("select instance_id, count(*) from run where status = 'RUNNING' and instance_id is not null"
                        + " group by instance_id",
                rs -> {
                    Map<String, Long> m = new java.util.HashMap<>();
                    while (rs.next()) {
                        m.put(rs.getString(1), rs.getLong(2));
                    }
                    return m;
                });
    }

    /**
     * Ménage : les lignes ARRETEE ou muettes depuis plus de {@code scheduler.vidange.oubli-instances-heures} (24 h par
     * défaut) sont supprimées (appelé par le battement).
     */
    public int oublierLesAnciennes() {
        Timestamp avant = Timestamp.from(horloge.now().minus(Duration.ofHours(proprietes.getVidange().getOubliInstancesHeures())));
        return jdbc.update("delete from instance_serveur where battement_le < ?", avant);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
