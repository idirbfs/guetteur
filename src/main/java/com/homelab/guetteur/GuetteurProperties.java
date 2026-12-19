package com.homelab.guetteur;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("guetteur")
public record GuetteurProperties(@DefaultValue("") String configuration, @DefaultValue Execution execution,
        @DefaultValue Stockage base, @DefaultValue("365") int conservationJours, @DefaultValue Redis redis, @DefaultValue MesuresReglages mesures, @DefaultValue Workers workers, @DefaultValue Secours secours, @DefaultValue Partage partage,
        @DefaultValue Versionnee versionnee, @DefaultValue Export export, @DefaultValue Kafka kafka,
        @DefaultValue Metriques metriques, @DefaultValue Suivi suivi, @DefaultValue Notification notification) {
    private static final String BOUCLE_LOCALE = "127.0.0.1";


    /** {@code port} à 0 : pas de workers distants. */
    public record Workers(@DefaultValue("0") int port, @DefaultValue(BOUCLE_LOCALE) String adresse,
            @DefaultValue("") String jetons, @DefaultValue("") String magasin, @DefaultValue("") String motDePasse,
            @DefaultValue("") String temoin, @DefaultValue("15s") Duration surveillance,
            @DefaultValue("20s") Duration silenceMax, @DefaultValue("5s") Duration presentation,
            @DefaultValue("2000") int placesMax, @DefaultValue("10s") Duration marge,
            @DefaultValue("64") int presentationsSimultanees) {
    }

    /**
     * Plusieurs Guetteur se partagent les hôtes (voir {@code Partage} et {@code Repartiteur}). {@code total} à 1 : pas de
     * partage ; en mode dynamique, c'est le nombre maximal de réplicas. {@code indice} : de 0 à {@code total - 1}, ou
     * {@code auto} pour l'ordinal à la fin du nom d'hôte (« guetteur-1 »). {@code mode} : {@code statique} (hash du nom ou
     * {@code _REPLICA}) ou {@code dynamique} (le chef répartit selon la charge ; Redis requis).
     */
    public record Partage(@DefaultValue("1") int total, @DefaultValue("auto") String indice,
            @DefaultValue("statique") String mode, @DefaultValue("5s") Duration battement,
            @DefaultValue("15s") Duration presence, @DefaultValue("30s") Duration stabilisation,
            @DefaultValue("10m") Duration reevaluation, @DefaultValue("0.2") double seuil,
            @DefaultValue("0.1") double tolerance, @DefaultValue("60s") Duration transfert,
            @DefaultValue("10s") Duration isolement) {

        public Partage {
            if (!"statique".equals(mode) && !"dynamique".equals(mode)) {
                throw new IllegalArgumentException("guetteur.partage.mode = « " + mode + " » : statique ou dynamique");
            }
            if (dynamique(mode) && !isolement.isZero() && isolement.compareTo(presence) >= 0) {
                // les autres croient ce réplica mort au bout de « presence » : il doit avoir cessé de contrôler avant
                throw new IllegalArgumentException("guetteur.partage.isolement (" + isolement
                        + ") doit être inférieur à guetteur.partage.presence (" + presence + "), ou 0s pour ne jamais s'isoler");
            }
        }

        public boolean dynamique() {
            return dynamique(mode);
        }

        private static boolean dynamique(String mode) {
            return "dynamique".equals(mode);
        }
    }

    /**
     * Configuration versionnée en base (voir {@code docs/configuration-versionnee.md}). {@code racine} vide : fonction
     * inactive, {@code guetteur.configuration} est lu comme avant. {@code locale} : où chaque instance régénère les
     * {@code .cfg} de l'ensemble actif (vide : le répertoire temporaire du système). {@code port} à 0 : pas d'endpoint HTTP.
     */
    public record Versionnee(@DefaultValue("") String racine, @DefaultValue("") String locale,
            @DefaultValue("1m") Duration scrutation, @DefaultValue("5s") Duration activation,
            @DefaultValue("5s") Duration suivi, @DefaultValue("1h") Duration annonce, @DefaultValue("0") int port,
            @DefaultValue(BOUCLE_LOCALE) String adresse, @DefaultValue("") String jetons,
            @DefaultValue("") String magasin, @DefaultValue("") String motDePasse,
            @DefaultValue("15s") Duration dureeVerrou, @DefaultValue("2m") Duration attenteAmorcage,
            @DefaultValue("1000000") int corpsMax) {

        public boolean actif() {
            return !racine.isBlank();
        }
    }

    /**
     * Export CSV de l'état des services. {@code dossier} vide : pas d'export. Le fichier ({@code services.csv}, ou
     * {@code services-<indice>.csv} avec plusieurs réplicas, chacun écrivant les hôtes qu'il garde) est réécrit en entier
     * toutes les {@code intervalle}.
     */
    public record Export(@DefaultValue("") String dossier, @DefaultValue("1m") Duration intervalle,
            @DefaultValue("rw-r--r--") String droits, @DefaultValue("200000") int journalFileMax) {
    }

    /**
     * Publication de chaque contrôle sur un topic Kafka (JSON, clé {@code hote/service}). {@code serveurs} vide : pas de
     * publication. Chaque réplica publie ses propres contrôles.
     */
    public record Kafka(@DefaultValue("") String serveurs, @DefaultValue("guetteur.controles") String topic,
            @DefaultValue("10000") int fileMax, @DefaultValue("30s") Duration reessai,
            @DefaultValue("5s") Duration fermeture, @DefaultValue("all") String acks,
            @DefaultValue("20ms") Duration linger, @DefaultValue("2s") Duration attenteMax,
            @DefaultValue("10s") Duration delaiRequete, @DefaultValue("30s") Duration delaiLivraison) {
    }

    /** Métriques Prometheus ({@code GET /metrics}). {@code port} à 0 : pas de serveur. Hors boucle locale : à l'intérieur du cluster seulement. */
    public record Metriques(@DefaultValue("0") int port, @DefaultValue(BOUCLE_LOCALE) String adresse,
            @DefaultValue("3") int resultatsAttendus, @DefaultValue("60s") Duration fenetreEchec,
            @DefaultValue("10000") int objetsAvecSeries, @DefaultValue("1h") Duration fenetreRecente) {
    }

    public record Secours(@DefaultValue("false") boolean actif, @DefaultValue("guetteur:chef") String cle,
            @DefaultValue("15s") Duration duree) {
    }

    /** {@code url} : écriture au protocole InfluxDB ; {@code graphe} : lien posé sur chaque objet dans Thruk. */
    public record MesuresReglages(@DefaultValue("") String url, @DefaultValue("") String graphe,
            @DefaultValue("2s") Duration intervalle, @DefaultValue("200000") int fileMax, @DefaultValue("5000") int lot,
            @DefaultValue("3s") Duration delaiConnexion, @DefaultValue("10s") Duration delai) {
    }

    /** Sans URL : les états sont perdus à l'arrêt. */
    public record Redis(@DefaultValue("") String url, @DefaultValue("guetteur:etats") String cle,
            @DefaultValue("1s") Duration sauvegarde) {
    }

    /** Sans URL : H2 en mémoire. */
    public record Stockage(@DefaultValue("") String url, @DefaultValue("") String utilisateur,
            @DefaultValue("") String motDePasse, @DefaultValue("10") int connexionsMax) {
    }

    /** Tâches de fond du suivi : le « tic » (arrêts, acquittements), l'actualisation des périodes, la veille du journal. */
    public record Suivi(@DefaultValue("1s") Duration tic, @DefaultValue("30s") Duration periodes,
            @DefaultValue("30s") Duration journal, @DefaultValue("200000") int journalLignesMax) {
    }

    /** Envoi des notifications : cadence, abandon après un délai, attente maximale entre deux essais, lot par passage. */
    public record Notification(@DefaultValue("2s") Duration envoi, @DefaultValue("24h") Duration abandon,
            @DefaultValue("10m") Duration attenteMax, @DefaultValue("50") int lot) {
    }

    public record Execution(@DefaultValue("false") boolean active, @DefaultValue("200") int paralleles,
            @DefaultValue("10s") Duration delai, @DefaultValue("/usr/lib/nagios/plugins") List<Path> repertoiresPlugins,
            @DefaultValue("true") boolean nrpeInterne, @DefaultValue("5000") int parallelesReseau,
            @DefaultValue("8192") int sortieMax, @DefaultValue("8") int retoursParalleles,
            @DefaultValue("/usr/bin/setsid") String setsid, @DefaultValue("15s") Duration fraicheur,
            @DefaultValue("30s") Duration bilan) {
    }
}
