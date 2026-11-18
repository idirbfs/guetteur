package com.homelab.app.agent.protocole;

import java.time.Instant;
import java.util.regex.Pattern;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Messages échangés entre le serveur et un agent d'exécution (WebSocket, JSON, {@code protocole = 1}). Un
 * {@code record} par valeur du champ JSON {@code "type"} ; la sérialisation et la lecture sont dans
 * {@link CodecMessages}. Le format JSON est un contrat partagé avec le projet de l'agent.
 *
 * <p>Les collections ne sont jamais nulles (une valeur absente devient une collection vide) ; les champs
 * documentés « facultatif » peuvent être nuls. Aucune de ces classes ne doit exposer de secret dans son
 * {@code toString()} : {@link Lancer} masque ses variables, {@link Fini} n'affiche pas la sortie du script.
 */
public sealed interface MessageAgent {

    /** Agent vers serveur, premier message d'une connexion. {@code enCours} : lancements vivants chez l'agent ;
     * {@code resultats} : résultats non acquittés à (ré)appliquer. {@code java}, {@code os}, {@code hote} et
     * {@code ts} sont facultatifs. {@code capacites} : fonctions optionnelles de l'agent (par exemple
     * {@code MAJ_SUPERVISEUR}) ; absent ou nul = aucune. {@code instance} : identifiant de l'installation de l'agent
     * (UUID), facultatif ; l'accesseur rend {@code null} ou une valeur déjà validée ({@code ^[A-Za-z0-9-]{1,36}$}) :
     * toute autre valeur est ramenée à {@code null} (jamais une erreur). */
    record Bonjour(String nom, String version, int protocole, String java, String os, String hote, Instant ts,
                   List<String> enCours, List<Fini> resultats, List<String> capacites, String instance,
                   boolean vidange)
            implements MessageAgent {
        private static final Pattern FORME_INSTANCE =
                Pattern.compile("^[A-Za-z0-9-]{1,36}$");

        public Bonjour {
            Objects.requireNonNull(nom, "nom");
            Objects.requireNonNull(version, "version");
            enCours = enCours == null ? List.of() : List.copyOf(enCours);
            resultats = resultats == null ? List.of() : List.copyOf(resultats);
            capacites = capacites == null ? List.of() : List.copyOf(capacites);
            instance = instance != null && FORME_INSTANCE.matcher(instance).matches() ? instance : null;
        }

        /** Forme hors vidange ({@code vidange} : l'agent se reconnecte pendant son arrêt, voir {@link Vidange}). */
        public Bonjour(String nom, String version, int protocole, String java, String os, String hote, Instant ts,
                       List<String> enCours, List<Fini> resultats, List<String> capacites, String instance) {
            this(nom, version, protocole, java, os, hote, ts, enCours, resultats, capacites, instance, false);
        }

        /** Forme sans instance. */
        public Bonjour(String nom, String version, int protocole, String java, String os, String hote, Instant ts,
                       List<String> enCours, List<Fini> resultats, List<String> capacites) {
            this(nom, version, protocole, java, os, hote, ts, enCours, resultats, capacites, null);
        }

        /** Ancienne forme, sans capacités. */
        public Bonjour(String nom, String version, int protocole, String java, String os, String hote, Instant ts,
                       List<String> enCours, List<Fini> resultats) {
            this(nom, version, protocole, java, os, hote, ts, enCours, resultats, List.of());
        }
    }

    /** Serveur vers agent : mise à jour du superviseur (à n'envoyer qu'à un agent ayant annoncé la capacité
     * {@code MAJ_SUPERVISEUR}). */
    record MajSuperviseur(long ordreId, String version, String sha256, long taille, int javaMinimum)
            implements MessageAgent {
    }

    /** Étape rapportée par l'agent pour une mise à jour du superviseur. */
    enum EtapeMaj { TELECHARGEMENT, INSTALLATION, VERIFICATION, ECHEC }

    /** Agent vers serveur : avancement d'une mise à jour du superviseur. {@code message} et
     * {@code versionInstallee} sont facultatifs. */
    record RapportMajSuperviseur(long ordreId, EtapeMaj etape, String message, String versionInstallee)
            implements MessageAgent {
        public RapportMajSuperviseur {
            Objects.requireNonNull(etape, "etape");
        }
    }

    /**
     * Agent vers serveur : l'agent s'arrête (systemctl stop/restart, arrêt du service Windows) et se vide d'abord ; plus
     * aucun run ne lui est remis (suspension posée par la vidange, levée à son retour).
     */
    record Vidange() implements MessageAgent {
    }

    /** Serveur vers agent, réponse au {@link Bonjour} accepté. */
    record Bienvenue(int runsMax, boolean suspendu, int battementSecondes) implements MessageAgent {
    }

    /** Serveur vers agent, {@link Bonjour} refusé (protocole incompatible) ; la connexion est ensuite fermée. */
    record Refus(String raison) implements MessageAgent {
        public Refus {
            Objects.requireNonNull(raison, "raison");
        }
    }

    /** Agent vers serveur, toutes les 10 s. {@code ts} facultatif (mesure du décalage d'horloge). */
    record Battement(Instant ts, int runsEnCours) implements MessageAgent {
    }

    /**
     * Serveur vers agent, ordre de lancement d'un script. {@code variables} peut contenir des secrets : elles
     * sont masquées dans {@link #toString()} et ne doivent jamais être journalisées.
     */
    record Lancer(String lancementId, long runId, String script, List<String> args, Map<String, String> variables,
                  int timeoutSeconds) implements MessageAgent {
        public Lancer {
            Objects.requireNonNull(lancementId, "lancementId");
            Objects.requireNonNull(script, "script");
            args = args == null ? List.of() : List.copyOf(args);
            // Ordre d'insertion conservé (JSON déterministe) ; copie non modifiable.
            variables = variables == null ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(variables));
        }

        /** Ni les valeurs ni même les noms des variables : seulement leur nombre. */
        @Override
        public String toString() {
            return "Lancer[lancementId=" + lancementId + ", runId=" + runId + ", script=" + script
                    + ", args=" + args + ", variables=<" + variables.size() + " masquée(s)>"
                    + ", timeoutSeconds=" + timeoutSeconds + "]";
        }
    }

    /** Agent vers serveur, accusé de remise d'un {@link Lancer}. */
    record Recu(String lancementId) implements MessageAgent {
        public Recu {
            Objects.requireNonNull(lancementId, "lancementId");
        }
    }

    /** Agent vers serveur, le process est lancé. {@code pid} et {@code ts} facultatifs. */
    record Demarre(String lancementId, Long pid, Instant ts) implements MessageAgent {
        public Demarre {
            Objects.requireNonNull(lancementId, "lancementId");
        }
    }

    /**
     * Agent vers serveur, résultat d'un lancement. {@code ts}, {@code finSortie} (fin de la sortie, 24 000
     * caractères au plus côté agent) et {@code motif} sont facultatifs ; {@code motif} nul = le code retour décide.
     */
    record Fini(String lancementId, int code, Instant ts, String finSortie, Motif motif) implements MessageAgent {

        /** Raison particulière de la fin d'un lancement. */
        public enum Motif { REFUSE, INTERROMPU, DELAI, ARRETE }

        public Fini {
            Objects.requireNonNull(lancementId, "lancementId");
        }

        /** La sortie du script peut contenir des secrets et être volumineuse : seule sa taille est affichée. */
        @Override
        public String toString() {
            return "Fini[lancementId=" + lancementId + ", code=" + code + ", ts=" + ts
                    + ", finSortie=" + (finSortie == null ? "null" : "<" + finSortie.length() + " caractère(s)>")
                    + ", motif=" + motif + "]";
        }
    }

    /** Serveur vers agent, le résultat est enregistré : l'agent peut l'oublier. */
    record Acquitte(String lancementId) implements MessageAgent {
        public Acquitte {
            Objects.requireNonNull(lancementId, "lancementId");
        }
    }

    /** Serveur vers agent, arrêt demandé (l'agent répond par un {@link Fini} de motif {@code ARRETE}). */
    record Arreter(String lancementId) implements MessageAgent {
        public Arreter {
            Objects.requireNonNull(lancementId, "lancementId");
        }
    }

    /** Serveur vers agent, information : l'agent est (dé)suspendu côté serveur. */
    record Suspension(boolean suspendu) implements MessageAgent {
    }
}
