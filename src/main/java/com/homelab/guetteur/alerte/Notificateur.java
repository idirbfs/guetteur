package com.homelab.guetteur.alerte;

import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.config.ErreurConfiguration;
import com.homelab.guetteur.execution.Executant;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import com.homelab.guetteur.suivi.Base;
import com.homelab.guetteur.suivi.Journal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Décide qui prévenir, écrit chaque demande en base, puis l'envoie par la commande de notification du contact.
 * Livraison « au moins une fois » : une demande n'est marquée envoyée qu'après le succès de la commande.
 */
public class Notificateur implements Traitement.Observateur {
    private static final String CURRENT_NOTIFICATION_NUMBER = "current_notification_number";
    private static final String LAST_NOTIFICATION = "last_notification";
    private static final String STATE = "state";
    private static final String PLUGIN_OUTPUT = "plugin_output";


    private static final Logger LOG = LoggerFactory.getLogger(Notificateur.class);
    private static final Pattern MACRO = Pattern.compile("\\$([A-Z0-9_]+)\\$");
    private static final Set<String> MACROS = Set.of("NOTIFICATIONTYPE", "NOTIFICATIONNUMBER", "NOTIFICATIONAUTHOR",
            "NOTIFICATIONCOMMENT", "CONTACTNAME", "CONTACTALIAS", "CONTACTEMAIL", "CONTACTPAGER", "HOSTNAME",
            "HOSTALIAS", "HOSTADDRESS", "HOSTSTATE", "HOSTOUTPUT", "SERVICEDESC", "SERVICESTATE", "SERVICEOUTPUT",
            "SERVICEPERFDATA", "HOSTPERFDATA", "LONGDATETIME", "SHORTDATETIME", "DATE", "TIME", "TIMET");
    private static final List<String> ETATS_SERVICE = List.of("OK", "WARNING", "CRITICAL", "UNKNOWN");
    private static final List<String> ETATS_HOTE = List.of("UP", "DOWN", "UNREACHABLE");
    private volatile long abandonApresS = 86_400;
    private volatile long attenteMaxS = 600;
    private volatile int lot = 50;

    private record Demande(long id, String hote, String service, String contact, String commande, String arguments,
            int etat, String sortie, int essais, long creeLe) {
    }

    private final Base base;
    private final Donnees donnees;
    private final Journal journal;
    private final Executant executant;
    private final LongSupplier horloge;
    private final Supplier<LocalDateTime> heure;
    private volatile Map<String, List<Configuration.Escalade>> escalades;
    /** État annoncé par la dernière alerte d'un objet, et heure avant laquelle ne rien envoyer. */
    private final Map<Donnees.Surveille, Integer> etatsAnnonces = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Donnees.Surveille, Long> pasAvant = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile Predicate<Donnees.Surveille> bloque = cible -> false;

    public Notificateur(Base base, Donnees donnees, Journal journal, Executant executant, LongSupplier horloge,
            Supplier<LocalDateTime> heure) {
        this.base = base;
        this.donnees = donnees;
        this.journal = journal;
        this.executant = executant;
        this.horloge = horloge;
        this.heure = heure;
        var configuration = donnees.configuration();
        escalades = escaladesDe(configuration);
        verifier(configuration);
        verifierChemins(configuration, executant);
        // répartition dynamique : les escalades sont celles des hôtes du moment, et rien ne reste des hôtes partis
        donnees.surChangement(new Donnees.Ecouteur() {
            @Override
            public void configurationChangee() {
                escalades = escaladesDe(donnees.configuration());
            }

            @Override
            public void retires(List<Donnees.Surveille> objets) {
                etatsAnnonces.keySet().removeAll(objets);
                pasAvant.keySet().removeAll(objets);
            }
        });
    }

    private static Map<String, List<Configuration.Escalade>> escaladesDe(Configuration configuration) {
        var parObjet = new HashMap<String, List<Configuration.Escalade>>();
        configuration.escalades().forEach(e -> parObjet
                .computeIfAbsent(e.hote() + "\n" + e.service(), k -> new ArrayList<>()).add(e));
        return parObjet;
    }

    private static void verifierChemins(Configuration configuration, Executant executant) {
        configuration.contacts().values().forEach(c -> Stream
                .concat(c.commandesHote().stream(), c.commandesService().stream()).forEach(commande -> {
                    String plugin = configuration.commandes().get(commande.split("!")[0]).getFirst();
                    for (var ressource : configuration.ressources().entrySet()) {
                        plugin = plugin.replace(ressource.getKey(), ressource.getValue());
                    }
                    if (!plugin.contains("$") && !executant.permet(plugin)) {
                        throw new ErreurConfiguration("commande de notification " + commande
                                + " : programme non autorisé : " + plugin);
                    }
                }));
    }

    /** Refuse une commande de notification qui cite une macro inconnue. */
    public static void verifier(Configuration configuration) {
        configuration.contacts().values().forEach(c -> {
            c.commandesHote().forEach(commande -> verifier(configuration, commande));
            c.commandesService().forEach(commande -> verifier(configuration, commande));
        });
    }

    /** Une macro inconnue doit arrêter le démarrage, pas faire partir un message tronqué la nuit. */
    private static void verifier(Configuration configuration, String commande) {
        for (String argument : configuration.commandes().get(commande.split("!")[0])) {
            Matcher m = MACRO.matcher(argument);
            while (m.find()) {
                String nom = m.group(1);
                if (!MACROS.contains(nom) && !nom.matches("(USER|ARG)\\d+|_(HOST|SERVICE)\\w+")) {
                    throw new ErreurConfiguration("commande de notification " + commande + " : macro inconnue : $"
                            + nom + "$");
                }
            }
        }
    }

    /**
     * @param abandon délai après lequel une notification qui échoue est abandonnée
     * @param attenteMax attente maximale entre deux essais (elle croît de 30 s par essai)
     * @param lot demandes envoyées par passage
     */
    public Notificateur avecReglages(java.time.Duration abandon, java.time.Duration attenteMax, int lot) {
        this.abandonApresS = abandon.toSeconds();
        this.attenteMaxS = attenteMax.toSeconds();
        this.lot = lot;
        return this;
    }

    /** Silence imposé de l'extérieur : les dépendances. */
    public void bloquerSi(Predicate<Donnees.Surveille> condition) {
        this.bloque = condition;
    }

    public void retarder(Donnees.Surveille cible, long jusqua) {
        pasAvant.put(cible, jusqua);
    }

    @Override
    public void apres(Donnees.Surveille cible, Traitement.Transition t) {
        var ligne = cible.ligne();
        int numero = entier(ligne.get(CURRENT_NOTIFICATION_NUMBER));
        if (t.etat() == 0) {
            retablir(cible, numero);
            return;
        }
        if (t.type() != 1 || !aAnnoncer(cible, t, numero)) {
            return;
        }
        if (demander(cible, "PROBLEM", numero + 1, "", "") > 0) {
            etatsAnnonces.put(cible, t.etat());
            ligne.maj(Map.of(CURRENT_NOTIFICATION_NUMBER, numero + 1, LAST_NOTIFICATION, horloge.getAsLong()));
        }
    }

    /** Retour à l'état normal après un problème annoncé : prévenir, puis remettre le compteur à zéro. */
    private void retablir(Donnees.Surveille cible, int numero) {
        if (numero <= 0) {
            return;
        }
        etatsAnnonces.remove(cible);
        if (permis(cible) && accepte(cible.definition().options().optionsNotification(), 'r')) {
            demander(cible, "RECOVERY", numero, "", "");
        }
        cible.ligne().maj(Map.of(CURRENT_NOTIFICATION_NUMBER, 0, LAST_NOTIFICATION, 0L));
    }

    /** Un problème HARD doit-il donner lieu à une notification maintenant (premier avis, nouvel état ou rappel) ? */
    private boolean aAnnoncer(Donnees.Surveille cible, Traitement.Transition t, int numero) {
        var ligne = cible.ligne();
        var options = cible.definition().options();
        long maintenant = horloge.getAsLong();
        long derniere = ligne.get(LAST_NOTIFICATION) instanceof Number n ? n.longValue() : 0;
        long intervalle = intervalle(cible, numero);
        // inconnu après un redémarrage : si une alerte était déjà partie, c'était pour l'état d'avant ce résultat
        Integer annonce = etatsAnnonces.getOrDefault(cible, numero > 0 ? t.etatAvant() : -1);
        boolean nouvelEtat = annonce != t.etat();
        boolean rappel = derniere > 0 && intervalle > 0 && maintenant - derniere >= intervalle;
        if (!(derniere == 0 || nouvelEtat || rappel)) {
            return false;
        }
        long depuis = ligne.get("last_hard_state_change") instanceof Number n ? n.longValue() : maintenant;
        return maintenant - depuis >= options.delaiNotification().toSeconds()
                && maintenant >= pasAvant.getOrDefault(cible, 0L)
                && permis(cible)
                && entier(ligne.get("acknowledged")) != 1
                && accepte(options.optionsNotification(), lettre(cible, t.etat()));
    }

    /** Acquittement, downtime, oscillation, message manuel. */
    public void annoncer(Donnees.Surveille cible, String type, String auteur, String commentaire) {
        boolean pendantUnArret = type.startsWith("DOWNTIME") || "CUSTOM".equals(type);
        if (permisSauf(cible, pendantUnArret, type.startsWith("FLAPPING"))) {
            demander(cible, type, entier(cible.ligne().get(CURRENT_NOTIFICATION_NUMBER)), auteur, commentaire);
        }
    }

    private boolean permis(Donnees.Surveille cible) {
        return permisSauf(cible, false, false);
    }

    private boolean permisSauf(Donnees.Surveille cible, boolean ignorerArret, boolean ignorerOscillation) {
        var ligne = cible.ligne();
        boolean service = cible.definition().service() != null;
        return entier(donnees.statut().get("enable_notifications")) == 1
                && entier(ligne.get("notifications_enabled")) == 1
                && (ignorerOscillation || entier(ligne.get("is_flapping")) == 0)
                && (ignorerArret || entier(ligne.get("scheduled_downtime_depth")) == 0
                        && (!service || entier(ligne.get("host_scheduled_downtime_depth")) == 0))
                && (!service || entier(ligne.get("host_state")) == 0)
                && donnees.dansLaPeriode(cible.definition().options().periodeNotification(), heure.get())
                && !bloque.test(cible);
    }

    private List<Configuration.Escalade> escaladesActives(Donnees.Surveille cible, int numero) {
        int etat = entier(cible.ligne().get(STATE));
        char lettre = etat == 0 ? 'r' : lettre(cible, etat);
        var d = cible.definition();
        return escalades.getOrDefault(d.hote() + "\n" + (d.service() == null ? "" : d.service()), List.of()).stream()
                .filter(e -> numero >= e.premiere() && (e.derniere() == 0 || numero <= e.derniere())
                        && donnees.dansLaPeriode(e.periode(), heure.get())
                        && accepte(e.options(), lettre))
                .toList();
    }

    /** Délai avant le rappel, en secondes : celui du prochain rang, escalade comprise. */
    private long intervalle(Donnees.Surveille cible, int numeroEnvoye) {
        return escaladesActives(cible, numeroEnvoye).stream().mapToLong(e -> e.intervalle().toSeconds()).min()
                .orElse(cible.definition().options().intervalleNotification().toSeconds());
    }

    /** Rend le nombre de demandes écrites. */
    private int demander(Donnees.Surveille cible, String type, int numero, String auteur, String commentaire) {
        var configuration = donnees.configuration();
        boolean service = cible.definition().service() != null;
        int etat = entier(cible.ligne().get(STATE));
        char lettre = lettreDuType(type, cible, etat);
        int ecrites = 0;
        for (String nom : destinataires(cible, numero, configuration)) {
            var contact = configuration.contacts().get(nom);
            if (!doitPrevenir(contact, service, lettre)) {
                continue;
            }
            for (String commande : service ? contact.commandesService() : contact.commandesHote()) {
                ecrireDemande(cible, nom, commande, contact, type, numero, auteur, commentaire);
                ecrites++;
            }
        }
        return ecrites;
    }

    /** Les contacts de l'objet, ou ceux de l'escalade qui s'applique à ce rang de notification. */
    private Set<String> destinataires(Donnees.Surveille cible, int numero, Configuration configuration) {
        var destinataires = new LinkedHashSet<String>();
        var actives = escaladesActives(cible, numero);
        for (var e : actives) {
            destinataires.addAll(e.contacts());
            e.groupesContacts().forEach(g -> destinataires.addAll(configuration.groupesContacts().get(g).membres()));
        }
        if (actives.isEmpty()) {
            for (Object c : (List<?>) cible.ligne().get("contacts")) {
                destinataires.add((String) c);
            }
        }
        return destinataires;
    }

    /** Lettre d'option de notification que ce type d'avis doit respecter ; espace : aucune. */
    private static char lettreDuType(String type, Donnees.Surveille cible, int etat) {
        return switch (type) {
            case "RECOVERY" -> 'r';
            case "FLAPPINGSTART", "FLAPPINGSTOP" -> 'f';
            case "DOWNTIMESTART", "DOWNTIMEEND", "DOWNTIMECANCELLED" -> 's';
            case "PROBLEM" -> lettre(cible, etat);
            default -> ' ';
        };
    }

    private boolean doitPrevenir(Configuration.Contact contact, boolean service, char lettre) {
        if (contact == null || !(service ? contact.notificationsService() : contact.notificationsHote())) {
            return false;
        }
        if (!donnees.dansLaPeriode(service ? contact.periodeService() : contact.periodeHote(), heure.get())) {
            return false;
        }
        return lettre == ' ' || accepte(service ? contact.optionsService() : contact.optionsHote(), lettre);
    }

    private void ecrireDemande(Donnees.Surveille cible, String nom, String commande, Configuration.Contact contact,
            String type, int numero, String auteur, String commentaire) {
        var d = cible.definition();
        boolean service = d.service() != null;
        int etat = entier(cible.ligne().get(STATE));
        var arguments = arguments(commande, cible, contact, type, numero, auteur, commentaire);
        String objet = service ? d.hote() + ";" + d.service() : d.hote();
        String nomEtat = (service ? ETATS_SERVICE : ETATS_HOTE).get(etat);
        base.sql().sql("insert into notification (cree_le, hote, service, contact, commande, arguments, etat,"
                        + " resume, sortie, statut, essais, prochain_le, replica) values (?, ?, ?, ?, ?, ?, ?, ?, ?, "
                        + "'ATTENTE', 0, 0, ?)")
                .params(horloge.getAsLong(), d.hote(), service ? d.service() : "", nom, commande,
                        JsonMapper.shared().writeValueAsString(arguments), etat,
                        nom + " " + type + " " + numero + " " + objet + " " + nomEtat,
                        String.valueOf(cible.ligne().get(PLUGIN_OUTPUT)).replace("\0", ""), base.replica())
                .update();
    }

    private List<String> arguments(String commande, Donnees.Surveille cible, Configuration.Contact contact,
            String type, int numero, String auteur, String commentaire) {
        var d = cible.definition();
        boolean service = d.service() != null;
        var ligne = cible.ligne();
        var hote = service ? donnees.trouver(d.hote(), "").orElseThrow().ligne() : ligne;
        var maintenant = heure.get();
        var macros = new HashMap<String, String>();
        macros.put("NOTIFICATIONTYPE", type);
        macros.put("NOTIFICATIONNUMBER", String.valueOf(numero));
        macros.put("NOTIFICATIONAUTHOR", auteur);
        macros.put("NOTIFICATIONCOMMENT", commentaire);
        macros.put("CONTACTNAME", contact.nom());
        macros.put("CONTACTALIAS", contact.alias());
        macros.put("CONTACTEMAIL", contact.email());
        macros.put("CONTACTPAGER", contact.pager());
        macros.put("HOSTNAME", d.hote());
        macros.put("HOSTALIAS", d.alias());
        macros.put("HOSTADDRESS", d.adresse());
        macros.put("HOSTSTATE", ETATS_HOTE.get(entier(hote.get(STATE))));
        macros.put("HOSTOUTPUT", String.valueOf(hote.get(PLUGIN_OUTPUT)));
        macros.put("HOSTPERFDATA", String.valueOf(hote.get("perf_data")));
        macros.put("SERVICEDESC", service ? d.service() : "");
        macros.put("SERVICESTATE", service ? ETATS_SERVICE.get(entier(ligne.get(STATE))) : "");
        macros.put("SERVICEOUTPUT", service ? String.valueOf(ligne.get(PLUGIN_OUTPUT)) : "");
        macros.put("SERVICEPERFDATA", service ? String.valueOf(ligne.get("perf_data")) : "");
        macros.put("LONGDATETIME", maintenant.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        macros.put("SHORTDATETIME", maintenant.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        macros.put("DATE", maintenant.toLocalDate().toString());
        macros.put("TIME", maintenant.format(DateTimeFormatter.ofPattern("HH:mm:ss")));
        macros.put("TIMET", String.valueOf(horloge.getAsLong()));
        d.options().variables().forEach((n, v) -> macros.put((service ? "_SERVICE" : "_HOST") + n, v));
        String[] parties = commande.split("(?<!\\\\)!", -1);
        for (int i = 1; i < parties.length; i++) {
            macros.put("ARG" + i, parties[i]);
        }
        donnees.configuration().ressources().forEach((n, v) -> macros.put(n.substring(1, n.length() - 1), v));
        return donnees.configuration().commandes().get(parties[0]).stream()
                .map(a -> MACRO.matcher(a)
                        .replaceAll(m -> Matcher.quoteReplacement(macros.getOrDefault(m.group(1), ""))))
                .toList();
    }

    /** Envoie toutes les demandes dues. À appeler régulièrement, d'un seul fil. */
    public void envoyer() {
        // un échec repousse la demande dans le futur : la boucle se termine
        int envoyees;
        do {
            envoyees = envoyerUnLot();
        } while (envoyees == lot);
    }

    private int envoyerUnLot() {
        // répartition dynamique : une notification en attente suit son hôte, pas le réplica qui l'a créée
        var parametres = base.parHote() ? List.<Object>of(horloge.getAsLong(), base.hotes(), lot)
                : List.<Object>of(horloge.getAsLong(), base.replica(), lot);
        var demandes = base.sql()
                .sql("select * from notification where statut = 'ATTENTE' and prochain_le <= ? and "
                        + (base.parHote() ? "hote = any(?)" : "replica = ?") + " order by id limit ?")
                .params(parametres)
                .query((r, n) -> new Demande(r.getLong("id"), r.getString("hote"), r.getString("service"),
                        r.getString("contact"), r.getString("commande"), r.getString("arguments"), r.getInt("etat"),
                        r.getString("sortie"), r.getInt("essais"), r.getLong("cree_le")))
                .list();
        // en parallèle : une commande lente ne doit pas retenir les autres alertes ; close() attend la fin
        var traitees = new AtomicInteger();
        try (var fils = Executors.newVirtualThreadPerTaskExecutor()) {
            demandes.forEach(d -> fils.submit(() -> {
                try {
                    envoyer(d);
                    traitees.incrementAndGet();
                } catch (RuntimeException e) {
                    LOG.error("Notification {} non traitée", d.id(), e);
                }
            }));
        }
        return traitees.get();
    }

    private void envoyer(Demande d) {
        var arguments = JsonMapper.shared().readValue(d.arguments(), new TypeReference<List<String>>() { });
        var resultat = executant.executer(arguments);
        if (resultat == null) {
            return;
        }
        if (resultat.code() == 0) {
            base.sql().sql("update notification set statut = 'ENVOYEE', essais = essais + 1 where id = ?")
                    .param(d.id()).update();
            boolean service = !d.service().isEmpty();
            String nomEtat = (service ? ETATS_SERVICE : ETATS_HOTE).get(d.etat());
            String options = d.contact() + ";" + (service ? d.hote() + ";" + d.service() : d.hote()) + ";" + nomEtat
                    + ";" + nomSeul(d.commande()) + ";" + d.sortie();
            journal.ecrire(new Journal.Evenement(horloge.getAsLong(), Journal.NOTIFICATION,
                    service ? "SERVICE NOTIFICATION" : "HOST NOTIFICATION", d.hote(), d.service(), d.contact(),
                    nomSeul(d.commande()), d.etat(), "", 0, d.sortie(), options));
            return;
        }
        int essais = d.essais() + 1;
        long maintenant = horloge.getAsLong();
        boolean abandon = maintenant - d.creeLe() >= abandonApresS;
        base.sql().sql("update notification set statut = ?, essais = ?, prochain_le = ? where id = ?")
                .params(abandon ? "ECHEC" : "ATTENTE", essais,
                        maintenant + Math.min(attenteMaxS, 30L * essais), d.id()).update();
        LOG.error("Notification {} vers {} en échec (essai {}{}), code {}", nomSeul(d.commande()), d.contact(),
                essais, abandon ? ", abandonnée" : "", resultat.code());
    }

    /** Les arguments d'une commande peuvent porter un jeton ou un mot de passe. */
    private static String nomSeul(String commande) {
        return commande.split("!")[0];
    }

    private static char lettre(Donnees.Surveille cible, int etat) {
        return cible.definition().service() == null ? (etat == 1 ? 'd' : 'u')
                : switch (etat) {
                    case 1 -> 'w';
                    case 2 -> 'c';
                    default -> 'u';
                };
    }

    private static boolean accepte(Set<Character> options, char lettre) {
        return options.contains(lettre);
    }

    private static int entier(Object valeur) {
        return valeur instanceof Number n ? n.intValue() : 0;
    }
}
