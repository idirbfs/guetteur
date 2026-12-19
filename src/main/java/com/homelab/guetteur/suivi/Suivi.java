package com.homelab.guetteur.suivi;

import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import org.slf4j.LoggerFactory;
import java.util.function.LongSupplier;

/** Commentaires, acquittements et downtimes : en mémoire pour Thruk, en base pour le redémarrage. */
public final class Suivi implements Traitement.Observateur {
    private static final String COMMENTS = "comments";
    private static final String DOWNTIMES = "downtimes";
    private static final String WHERE_HOTE_ANY = " where hote = any(?)";
    private static final String SERVICE = "service";


    public static final int SAISI = 1;
    public static final int ACQUITTEMENT = 4;

    public record Commentaire(long id, int typeEntree, String hote, String service, String auteur, String texte,
            long saisiLe, boolean persistant) {
    }

    /** {@code actifLe} vaut 0 tant que le downtime n'a pas commencé. */
    public record Arret(long id, String hote, String service, String auteur, String texte, long saisiLe, long debut,
            long fin, boolean fixe, long duree, long actifLe) {

        Arret active(long quand) {
            return new Arret(id, hote, service, auteur, texte, saisiLe, debut, fin, fixe, duree, quand);
        }
    }

    private record Acquittement(int genre, long commentaire) {
    }

    private final Base base;
    private final Donnees donnees;
    private final LongSupplier horloge;
    private final Journal journal;
    private final Map<Long, Commentaire> commentaires = new LinkedHashMap<>();
    private final Map<Long, Arret> arrets = new LinkedHashMap<>();
    private final Map<Donnees.Surveille, Acquittement> acquittements = new LinkedHashMap<>();
    private long dernierId;
    private BiConsumer<Donnees.Surveille, String> annonce = (cible, type) -> { };
    /** Suppressions que la base a refusées, dans l'ordre. */
    private final List<Runnable> aRejouer = new ArrayList<>();

    public Suivi(Base base, Donnees donnees, LongSupplier horloge, Journal journal) {
        this.journal = journal;
        this.base = base;
        this.donnees = donnees;
        this.horloge = horloge;
        charger();
        donnees.fournir(COMMENTS, periode -> lignesCommentaires());
        donnees.fournir(DOWNTIMES, periode -> lignesArrets());
    }

    /** Appelé au début et à la fin d'un downtime, pour les notifications. */
    public synchronized void surArret(BiConsumer<Donnees.Surveille, String> annonce) {
        this.annonce = annonce;
    }

    private long nouvelId() {
        dernierId += base.replicas();
        return dernierId;
    }

    /** Avec plusieurs réplicas, les lignes d'un hôte qui n'est pas à ce réplica ne sont ni montrées ni traitées. */
    private boolean aMoi(String hote, String service) {
        return base.replicas() <= 1 || donnees.trouver(hote, service).isPresent();
    }

    private void charger() {
        commentairesDe(null).stream().filter(c -> aMoi(c.hote(), c.service()))
                .forEach(c -> commentaires.put(c.id(), c));
        arretsDe(null).stream().filter(a -> aMoi(a.hote(), a.service())).forEach(a -> arrets.put(a.id(), a));
        acquittementsDe(null);
        // le plus grand id de la base entière, y compris les lignes des autres réplicas qu'on ne garde pas
        long plusGrand = Math.max(
                base.sql().sql("select coalesce(max(id), 0) from commentaire").query(Long.class).single(),
                base.sql().sql("select coalesce(max(id), 0) from arret").query(Long.class).single());
        // un id par réplica : le reste de la division par le nombre de réplicas est l'indice, donc aucun heurt
        dernierId = plusGrand + Math.floorMod(base.replica() - plusGrand, base.replicas());
        donnees.surveilles().forEach(this::publier);
        tic();
    }

    /** {@code hotes} nul : toute la base. */
    private List<Commentaire> commentairesDe(String[] hotes) {
        var requete = base.sql().sql("select * from commentaire" + (hotes == null ? "" : WHERE_HOTE_ANY)
                + " order by id");
        return (hotes == null ? requete : requete.param(hotes)).query((r, n) -> new Commentaire(r.getLong("id"),
                r.getInt("type_entree"), r.getString("hote"), r.getString(SERVICE), r.getString("auteur"),
                r.getString("texte"), r.getLong("saisi_le"), r.getInt("persistant") == 1)).list();
    }

    private List<Arret> arretsDe(String[] hotes) {
        var requete = base.sql().sql("select * from arret" + (hotes == null ? "" : WHERE_HOTE_ANY)
                + " order by id");
        return (hotes == null ? requete : requete.param(hotes)).query((r, n) -> new Arret(r.getLong("id"),
                r.getString("hote"), r.getString(SERVICE), r.getString("auteur"), r.getString("texte"),
                r.getLong("saisi_le"), r.getLong("debut"), r.getLong("fin"), r.getInt("fixe") == 1,
                r.getLong("duree"), r.getLong("actif_le"))).list();
    }

    private void acquittementsDe(String[] hotes) {
        var requete = base.sql().sql("select * from acquittement" + (hotes == null ? "" : WHERE_HOTE_ANY));
        (hotes == null ? requete : requete.param(hotes))
                .query((r, n) -> Map.entry(donnees.trouver(r.getString("hote"), r.getString(SERVICE)),
                        new Acquittement(r.getInt("genre"), r.getLong("commentaire"))))
                .list().forEach(e -> e.getKey().ifPresent(cible -> acquittements.put(cible, e.getValue())));
    }

    /**
     * Répartition dynamique : des hôtes arrivent d'un autre réplica. Leurs commentaires, downtimes et acquittements sont
     * relus dans la base, où l'ancien propriétaire les a laissés.
     */
    public synchronized void ajouter(java.util.Collection<Donnees.Surveille> objets) {
        String[] hotes = objets.stream().map(Suivi::hote).distinct().toArray(String[]::new);
        commentairesDe(hotes).forEach(c -> commentaires.put(c.id(), c));
        arretsDe(hotes).forEach(a -> arrets.put(a.id(), a));
        acquittementsDe(hotes);
        objets.forEach(this::publier);
        tic();
    }

    /** Répartition dynamique : des hôtes partent. Leurs lignes restent en base pour le nouveau propriétaire. */
    public synchronized void retirer(java.util.Collection<Donnees.Surveille> objets) {
        var hotes = objets.stream().map(Suivi::hote).collect(java.util.stream.Collectors.toSet());
        commentaires.values().removeIf(c -> hotes.contains(c.hote()));
        arrets.values().removeIf(a -> hotes.contains(a.hote()));
        acquittements.keySet().removeAll(objets);
    }

    public synchronized long commenter(Donnees.Surveille cible, int typeEntree, String auteur, String texte,
            boolean persistant) {
        var c = new Commentaire(nouvelId(), typeEntree, hote(cible), service(cible), auteur, texte,
                horloge.getAsLong(), persistant);
        base.sql().sql("insert into commentaire values (?, ?, ?, ?, ?, ?, ?, ?)")
                .params(c.id(), c.typeEntree(), c.hote(), c.service(), c.auteur(), c.texte(), c.saisiLe(),
                        c.persistant() ? 1 : 0)
                .update();
        commentaires.put(c.id(), c);
        publier(cible);
        return c.id();
    }

    public synchronized void supprimerCommentaire(long id) {
        var c = commentaires.remove(id);
        if (c != null) {
            effacer(() -> base.sql().sql("delete from commentaire where id = ?").param(id).update());
            donnees.trouver(c.hote(), c.service()).ifPresent(this::publier);
        }
    }

    public synchronized void supprimerCommentaires(Donnees.Surveille cible) {
        commentaires.values().stream().filter(c -> concerne(cible, c.hote(), c.service())).map(Commentaire::id).toList()
                .forEach(this::supprimerCommentaire);
    }

    /** Sans effet sur un objet OK : il n'y a rien à acquitter. */
    public synchronized void acquitter(Donnees.Surveille cible, boolean collant, String auteur, String texte,
            boolean persistant) {
        if (Integer.valueOf(0).equals(cible.ligne().get("state"))) {
            return;
        }
        retirerAcquittement(cible);
        rejouer();
        int genre = collant ? 2 : 1;
        long commentaire = commenter(cible, ACQUITTEMENT, auteur, texte, persistant);
        base.sql().sql("insert into acquittement values (?, ?, ?, ?)")
                .params(hote(cible), service(cible), genre, commentaire).update();
        acquittements.put(cible, new Acquittement(genre, commentaire));
        publier(cible);
    }

    public synchronized void retirerAcquittement(Donnees.Surveille cible) {
        var ack = acquittements.remove(cible);
        if (ack == null) {
            return;
        }
        effacer(() -> base.sql().sql("delete from acquittement where hote = ? and service = ?")
                .params(hote(cible), service(cible)).update());
        supprimerCommentaire(ack.commentaire());
        publier(cible);
    }

    public synchronized long planifierArret(Donnees.Surveille cible, long debut, long fin, boolean fixe, long duree,
            String auteur, String texte) {
        var a = new Arret(nouvelId(), hote(cible), service(cible), auteur, texte, horloge.getAsLong(), debut, fin, fixe,
                duree, 0);
        base.sql().sql("insert into arret values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(a.id(), a.hote(), a.service(), a.auteur(), a.texte(), a.saisiLe(), a.debut(), a.fin(),
                        a.fixe() ? 1 : 0, a.duree(), a.actifLe())
                .update();
        arrets.put(a.id(), a);
        publier(cible);
        tic();
        return a.id();
    }

    public synchronized void supprimerArret(long id) {
        retirerArret(id, "CANCELLED");
    }

    private void retirerArret(long id, String etape) {
        var a = arrets.remove(id);
        if (a != null) {
            effacer(() -> base.sql().sql("delete from arret where id = ?").param(id).update());
            donnees.trouver(a.hote(), a.service()).ifPresent(cible -> {
                publier(cible);
                if (a.actifLe() > 0) {
                    journal.arret(cible, etape);
                    annonce.accept(cible, "STOPPED".equals(etape) ? "DOWNTIMEEND" : "DOWNTIMECANCELLED");
                }
            });
        }
    }

    private void effacer(Runnable suppression) {
        // dans l'ordre : une suppression en attente ne doit pas effacer une saisie plus récente
        aRejouer.add(suppression);
        rejouer();
    }

    private void rejouer() {
        try {
            while (!aRejouer.isEmpty()) {
                aRejouer.getFirst().run();
                aRejouer.removeFirst();
            }
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(Suivi.class).error("Suppression en base refusée, rejouée plus tard", e);
        }
    }

    /** Démarre les downtimes dus et retire ceux qui sont finis. À appeler chaque seconde. */
    public synchronized void tic() {
        rejouer();
        long maintenant = horloge.getAsLong();
        for (var a : List.copyOf(arrets.values())) {
            boolean fini = a.actifLe() > 0 && !a.fixe() ? maintenant >= a.actifLe() + a.duree() : maintenant >= a.fin();
            if (fini) {
                retirerArret(a.id(), "STOPPED");
            } else if (a.actifLe() == 0 && maintenant >= a.debut() && (a.fixe() || enProbleme(a))) {
                var actif = a.active(maintenant);
                base.sql().sql("update arret set actif_le = ? where id = ?").params(maintenant, a.id()).update();
                arrets.put(a.id(), actif);
                donnees.trouver(a.hote(), a.service()).ifPresent(cible -> {
                    publier(cible);
                    journal.arret(cible, "STARTED");
                    annonce.accept(cible, "DOWNTIMESTART");
                });
            }
        }
    }

    @Override
    public synchronized void apres(Donnees.Surveille cible, Traitement.Transition t) {
        var ack = acquittements.get(cible);
        if (ack != null && (t.etat() == 0 || ack.genre() == 1 && t.connuAvant() && t.change())) {
            retirerAcquittement(cible);
        }
        if (t.etat() != 0 && arrets.values().stream()
                .anyMatch(a -> a.actifLe() == 0 && !a.fixe() && concerne(cible, a.hote(), a.service()))) {
            tic();
        }
    }

    private boolean enProbleme(Arret a) {
        return donnees.trouver(a.hote(), a.service())
                .map(c -> !Integer.valueOf(0).equals(c.ligne().get("state"))).orElse(false);
    }

    /** Recopie sur la ligne ce que Thruk lit directement sur l'hôte ou le service. */
    private void publier(Donnees.Surveille cible) {
        var ids = new ArrayList<Long>();
        var infos = new ArrayList<List<Object>>();
        for (var c : commentaires.values()) {
            if (concerne(cible, c.hote(), c.service())) {
                ids.add(c.id());
                infos.add(List.of(c.id(), c.auteur(), c.texte()));
            }
        }
        var idsArrets = new ArrayList<Long>();
        var infosArrets = new ArrayList<List<Object>>();
        int profondeur = 0;
        for (var a : arrets.values()) {
            if (concerne(cible, a.hote(), a.service())) {
                idsArrets.add(a.id());
                infosArrets.add(List.of(a.id(), a.auteur(), a.texte()));
                profondeur += a.actifLe() > 0 ? 1 : 0;
            }
        }
        var ack = acquittements.get(cible);
        cible.ligne().maj(Map.of(COMMENTS, ids, "comments_with_info", infos, DOWNTIMES, idsArrets,
                "downtimes_with_info", infosArrets, "scheduled_downtime_depth", profondeur,
                "acknowledged", ack == null ? 0 : 1, "acknowledgement_type", ack == null ? 0 : ack.genre()));
    }

    private synchronized List<Map<String, Object>> lignesCommentaires() {
        var lignes = new ArrayList<Map<String, Object>>();
        for (var c : commentaires.values()) {
            var v = Map.<String, Object>ofEntries(Map.entry("id", c.id()), Map.entry("author", c.auteur()),
                    Map.entry("comment", c.texte()), Map.entry("entry_time", c.saisiLe()),
                    Map.entry("entry_type", c.typeEntree()), Map.entry("type", 1), Map.entry("source", 1),
                    Map.entry("persistent", c.persistant() ? 1 : 0), Map.entry("is_service", c.service().isEmpty() ? 0 : 1));
            if (donnees.trouver(c.hote(), c.service()).isPresent()) {
                lignes.add(donnees.annexe(COMMENTS, v, c.hote(), c.service()));
            }
        }
        return lignes;
    }

    private synchronized List<Map<String, Object>> lignesArrets() {
        var lignes = new ArrayList<Map<String, Object>>();
        for (var a : arrets.values()) {
            var v = Map.<String, Object>ofEntries(Map.entry("id", a.id()), Map.entry("author", a.auteur()),
                    Map.entry("comment", a.texte()), Map.entry("entry_time", a.saisiLe()),
                    Map.entry("start_time", a.debut()), Map.entry("end_time", a.fin()),
                    Map.entry("fixed", a.fixe() ? 1 : 0), Map.entry("duration", a.duree()),
                    Map.entry("type", a.actifLe() > 0 ? 0 : 1), Map.entry("is_service", a.service().isEmpty() ? 0 : 1));
            if (donnees.trouver(a.hote(), a.service()).isPresent()) {
                lignes.add(donnees.annexe(DOWNTIMES, v, a.hote(), a.service()));
            }
        }
        return lignes;
    }

    private static boolean concerne(Donnees.Surveille cible, String hote, String service) {
        return hote(cible).equals(hote) && service(cible).equals(service);
    }

    private static String hote(Donnees.Surveille cible) {
        return cible.definition().hote();
    }

    private static String service(Donnees.Surveille cible) {
        return cible.definition().service() == null ? "" : cible.definition().service();
    }
}
