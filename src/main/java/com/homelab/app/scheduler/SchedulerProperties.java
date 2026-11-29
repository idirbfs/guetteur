package com.homelab.app.scheduler;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "scheduler")
public class SchedulerProperties {

    /** Active/désactive le tick automatique (les lancements manuels restent possibles). */
    private boolean enabled = true;

    /** Intervalle du tick en ms. */
    private long tickMs = 30000;
    /**
     * Intervalle (ms) du tick rapide : tant qu'une production est active, le moteur la fait avancer à ce rythme
     * (sans recalculer les déclencheurs) ; au repos seul le tick complet (tick-ms) tourne. Une valeur supérieure ou
     * égale à tick-ms désactive le tick rapide.
     */
    private long tickFastMs = 2000;
    /** Nombre maximal de passes d'avancement d'un même tick (une passe = une transition par run). */
    private int maxPassesPerTick = 50;
    /**
     * Productions traitées par tranche dans une passe complète (#148) : entre deux tranches, les productions ciblées par un
     * événement (fin de run, créneau, relance) passent d'abord. 0 = pas de découpage.
     */
    private int avancementTranche = 200;
    /**
     * Durée maximale (ms) d'un avancement ciblé (#148) : au-delà, les productions restantes repartent en file et le verrou du
     * moteur est rendu (le tick complet et les créneaux ne sont plus affamés). 0 = sans limite.
     */
    private long avancementCibleBudgetMs = 500;
    /** Productions du filet (passe complète) avancées par passe quand aucun événement n'attend (#148). */
    private int avancementFiletTranche = 100;
    /**
     * Le filet reçoit une part au moins toutes les N ms, même quand des productions signalées attendent (#148) : sous charge il
     * n'était jamais servi, et une production au réveil perdu attendait des minutes. 0 = seulement quand rien n'est signalé.
     */
    private long avancementFiletDelaiMaxMs = 1000;
    /**
     * Voies d'avancement parallèles (#148) : les productions sont réparties en K voies ({@code id mod K}), avancées en parallèle
     * sous le même verrou du moteur ; une production n'est jamais avancée par deux voies. 1 = une seule passe à la fois.
     */
    private int avancementVoies = 1;
    /** Regroupement (ms) des réveils du moteur : une rafale de fins d'exécution ne déclenche qu'un avancement. */
    private long reveilRegroupementMs = 25;

    /** Fuseau des calendriers et fenêtres de temps. */
    private String timezone = "Europe/Paris";

    /** Fenêtre de recherche (heures) au premier démarrage quand la stratégie de rattrapage est ALL. */
    private long catchupLookbackHours = 48;

    /** Nb max de créneaux traités par trigger et par tick (contrepoids au rattrapage massif). */
    private int maxSlotsPerTick = 64;

    /** Durée au-delà de laquelle un run RUNNING local (SHELL/HTTP) est réconcilié DONE_KO (jalon 2). */
    private int maxReconciliationMinutes = 15;

    /** TTL du lease de leader du tick. */
    private long leaseTtlMs = 90000;
    /** Fenêtre (ms) pendant laquelle une acquisition réussie du lease n'est pas refaite en base (#148). 0 = toujours. */
    private long leaseCacheMs = 5000;

    /** Threads d'exécution locale (SHELL / HTTP). */
    private int workerThreads = 8;

    /**
     * Timeout (s) d'un run dont le job ne fixe pas {@code timeoutSeconds} : SHELL, SSH, SQL_SCRIPT, SFTP, FILE_WATCH,
     * AGENT ; sert aussi au seuil de réconciliation des runs orphelins (timeout + 5 min). HTTP, EMAIL et MESSAGE ont le
     * leur ({@code scheduler.http.timeout-defaut-secondes}…).
     */
    private int timeoutDefautSecondes = 3600;

    public int getTimeoutDefautSecondes() {
        return timeoutDefautSecondes;
    }

    public void setTimeoutDefautSecondes(int timeoutDefautSecondes) {
        this.timeoutDefautSecondes = Math.max(1, timeoutDefautSecondes);
    }

    /** Timeout (s) effectif d'un job : le sien s'il est fixé, sinon {@link #timeoutDefautSecondes}. Toujours >= 1. */
    public int timeoutDe(Integer timeoutDuJob) {
        return Math.max(1, timeoutDuJob != null ? timeoutDuJob : timeoutDefautSecondes);
    }

    /** Threads de création des productions dues (un lot de chaînes par tâche) ; plafonné à Hikari moins 10 %. 1 = séquentiel. */
    private int creationThreads = 16;
    /** Nombre de déclencheurs (chaînes) créés dans une même transaction : un commit (fsync) par lot au lieu d'un par chaîne. 1 = un commit par chaîne. */
    private int creationLot = 20;
    /** Threads de démarrage des runs (traitement des productions d'une passe) ; plafonné à Hikari moins 10 %. 1 = séquentiel. */
    private int demarrageThreads = 16;
    /** Nombre de transitions PENDING -> RUNNING (ou WAITING -> PENDING) regroupées dans une même transaction. 1 = un commit par run. */
    private int demarrageLot = 50;
    /** Chaînes dont le graphe des dépendances est gardé en mémoire (clé : version de la chaîne, #158). 0 = pas de cache. */
    private int grapheCacheMaxChaines = 20000;
    /** Attente maximale (ms) pour regrouper les fins de runs des fils d'exécution en une transaction (#159). 0 = une par fin. */
    private long finsRegroupementMs = 10;
    /** Fils qui écrivent les fins de runs par lot (un seul plafonnait à ~200 fins/s par réplique en mode redis). S'applique PAR shard. */
    private int finsThreads = 4;

    private final K8s k8s = new K8s();

    private final Secrets secrets = new Secrets();

    private final Email email = new Email();

    private final Webhook webhook = new Webhook();

    public Webhook getWebhook() {
        return webhook;
    }

    /** Déclencheurs WEBHOOK : limites de débit (par réplique, fenêtre fixe d'une minute). */
    public static class Webhook {
        /** Appels acceptés par minute et par déclencheur (au-delà : 429). */
        private int limiteParMinute = 30;
        /** Échecs d'authentification par minute et par adresse distante (au-delà : 429, même avec le bon jeton). */
        private int echecsParMinute = 10;

        public int getLimiteParMinute() {
            return limiteParMinute;
        }

        public void setLimiteParMinute(int limiteParMinute) {
            this.limiteParMinute = limiteParMinute;
        }

        public int getEchecsParMinute() {
            return echecsParMinute;
        }

        public void setEchecsParMinute(int echecsParMinute) {
            this.echecsParMinute = echecsParMinute;
        }
    }

    public Email getEmail() {
        return email;
    }

    public static class Email {
        /** Active les jobs EMAIL (SMTP) ; lu par {@code @ConditionalOnProperty} sur {@code EmailExecutor}. */
        private boolean enabled = false;

        /**
         * Fichier PEM facultatif : certificats d'une autorité interne (mkcert…) qui s'ajoutent aux autorités du JVM
         * pour valider le TLS des serveurs SMTP. La validation du certificat reste toujours active.
         */
        private String caFile = "";

        /** Délai global (s) d'un envoi quand le job ne fixe pas {@code timeoutSeconds}. */
        private int timeoutDefautSecondes = 60;

        /** Délai (s) du test de connexion SMTP (bouton « tester » et vérification avant publication). */
        private int delaiTestSecondes = 10;

        public int getTimeoutDefautSecondes() { return timeoutDefautSecondes; }
        public void setTimeoutDefautSecondes(int v) { this.timeoutDefautSecondes = Math.max(1, v); }
        public int getDelaiTestSecondes() { return delaiTestSecondes; }
        public void setDelaiTestSecondes(int v) { this.delaiTestSecondes = Math.max(1, v); }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getCaFile() {
            return caFile;
        }

        public void setCaFile(String caFile) {
            this.caFile = caFile;
        }
    }
    private final Sftp sftp = new Sftp();

    private final Filewatch filewatch = new Filewatch();

    private final Simulation simulation = new Simulation();

    public Simulation getSimulation() {
        return simulation;
    }

    /** Jobs SIMULE des tests de charge ({@code scheduler.simulation.*}, #127). */
    public static class Simulation {
        /** Active les jobs SIMULE (exécuteur et création) ; jamais en production. */
        private boolean enabled = false;
        /**
         * Fils des minuteurs de fin des jobs SIMULE (mode poll). Un seul fil concluait tous les runs d'une réplique (3 lectures
         * Redis + 1 lecture postgres chacun) : plafond de ~800 fins/s sur 4 répliques, quelle que soit la demande.
         */
        private int minuteurs = 8;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getMinuteurs() { return minuteurs; }
        public void setMinuteurs(int v) { this.minuteurs = Math.max(1, v); }
    }

    public Secrets getSecrets() {
        return secrets;
    }

    public Sftp getSftp() {
        return sftp;
    }

    public Filewatch getFilewatch() {
        return filewatch;
    }

    /** Jobs SFTP ({@code scheduler.sftp.*}) ; l'activation passe par {@code scheduler.sftp.enabled}. */
    public static class Sftp {
        /** Racine locale confinée de tout accès au système de fichiers du pod ; vide = type SFTP refusé. */
        private String localRoot = "";

        /** Plafond de taille d'un transfert (octets) ; le payload d'un job peut le réduire, pas le dépasser. */
        private long maxFileBytes = 1024L * 1024 * 1024;

        /** Plafond du nombre d'entrées renvoyées par une opération LIST. */
        private int maxEntries = 1000;

        public String getLocalRoot() {
            return localRoot;
        }

        public void setLocalRoot(String localRoot) {
            this.localRoot = localRoot;
        }

        public long getMaxFileBytes() {
            return maxFileBytes;
        }

        public void setMaxFileBytes(long maxFileBytes) {
            this.maxFileBytes = maxFileBytes;
        }

        public int getMaxEntries() {
            return maxEntries;
        }

        public void setMaxEntries(int maxEntries) {
            this.maxEntries = maxEntries;
        }
    }

    /** Jobs FILE_WATCH ({@code scheduler.filewatch.*}) ; l'activation passe par {@code scheduler.filewatch.enabled}. */
    public static class Filewatch {
        /** Racine locale confinée de la surveillance locale ; vide = celle de {@code scheduler.sftp.local-root}. */
        private String localRoot = "";

        /** Durée maximale d'un contrôle distant (connexion, authentification et lecture comprises), en secondes. */
        private int checkTimeoutSeconds = 30;

        public String getLocalRoot() {
            return localRoot;
        }

        public void setLocalRoot(String localRoot) {
            this.localRoot = localRoot;
        }

        public int getCheckTimeoutSeconds() {
            return checkTimeoutSeconds;
        }

        public void setCheckTimeoutSeconds(int checkTimeoutSeconds) {
            this.checkTimeoutSeconds = checkTimeoutSeconds;
        }
    }

    public static class Secrets {
        /** Fournisseur des secrets des connexions : {@code env} (variables d'environnement) ou {@code k8s}. */
        private String provider = "env";

        public String getProvider() {
            return provider;
        }

        public void setProvider(String provider) {
            this.provider = provider;
        }
    }

    public static class K8s {
        /** Active l'exécuteur Kubernetes (Jobs). */
        private boolean enabled = false;

        /** Namespace de lancement des Jobs K8S. */
        private String namespace = "app0000";

        /**
         * Nombre maximal de runs K8S_JOB en cours (RUNNING) en même temps, toutes productions confondues : les runs prêts
         * au-delà restent PENDING jusqu'à ce qu'une place se libère. Protège l'API Kubernetes et le cluster.
         */
        private int maxConcurrent = 40;

        /** Threads qui créent les Jobs dans le cluster (la création ne bloque plus le tick). */
        private int dispatchThreads = 16;

        /**
         * Surveillance des Jobs (watch) : délai (ms) entre deux tentatives de reconnexion, et période du réveil de secours
         * tant que le watch est coupé (le moteur relit alors l'état des Jobs toutes les 500 ms).
         */
        private long watchDelaiMs = 500;

        public long getWatchDelaiMs() {
            return watchDelaiMs;
        }

        public void setWatchDelaiMs(long watchDelaiMs) {
            this.watchDelaiMs = watchDelaiMs;
        }

        /**
         * Durée (s) pendant laquelle Kubernetes garde un Job terminé (et ses pods, donc leurs logs) avant de le supprimer
         * ({@code ttlSecondsAfterFinished}) ; 0 : jamais supprimé. Sans cela, chaque exécution laisse un Job et un pod.
         */
        private int ttlApresFinSecondes = 21600;

        public int getTtlApresFinSecondes() {
            return ttlApresFinSecondes;
        }

        public void setTtlApresFinSecondes(int ttlApresFinSecondes) {
            this.ttlApresFinSecondes = ttlApresFinSecondes;
        }

        /** Durée (s) au-delà de laquelle un run RUNNING sans Job référencé est déclaré perdu (redémarrage pendant la création). */
        private int creationPerdueApresSecondes = 300;

        public int getMaxConcurrent() {
            return maxConcurrent;
        }

        public void setMaxConcurrent(int maxConcurrent) {
            this.maxConcurrent = maxConcurrent;
        }

        public int getDispatchThreads() {
            return dispatchThreads;
        }

        public void setDispatchThreads(int dispatchThreads) {
            this.dispatchThreads = dispatchThreads;
        }

        public int getCreationPerdueApresSecondes() {
            return creationPerdueApresSecondes;
        }

        public void setCreationPerdueApresSecondes(int creationPerdueApresSecondes) {
            this.creationPerdueApresSecondes = creationPerdueApresSecondes;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getNamespace() {
            return namespace;
        }

        public void setNamespace(String namespace) {
            this.namespace = namespace;
        }
    }

    public static class Notifications {
        /** URL d'un webhook notifié en cas d'échec (vide = désactivé). */
        private String webhookUrl = "";

        /** Délai maximal d'une tentative d'envoi (connexion + réponse), en ms. */
        private long timeoutMs = 5000;

        /** Pause avant la 2e tentative (doublée avant la 3e), en ms. */
        private long retryPauseMs = 500;

        /** Nombre de tentatives d'envoi d'une alerte (1 = aucun nouvel essai). */
        private int tentatives = 3;

        /** Threads d'envoi des alertes (les envois ne bloquent jamais le moteur). */
        private int threads = 2;

        /** Alertes en attente d'envoi ; file pleine = alerte abandonnée (journalisée). */
        private int file = 200;

        public int getTentatives() { return tentatives; }
        public void setTentatives(int v) { this.tentatives = Math.max(1, v); }
        public int getThreads() { return threads; }
        public void setThreads(int v) { this.threads = Math.max(1, v); }
        public int getFile() { return file; }
        public void setFile(int v) { this.file = Math.max(1, v); }

        public long getTimeoutMs() {
            return timeoutMs;
        }

        public void setTimeoutMs(long timeoutMs) {
            this.timeoutMs = timeoutMs;
        }

        public long getRetryPauseMs() {
            return retryPauseMs;
        }

        public void setRetryPauseMs(long retryPauseMs) {
            this.retryPauseMs = retryPauseMs;
        }

        public String getWebhookUrl() {
            return webhookUrl;
        }

        public void setWebhookUrl(String webhookUrl) {
            this.webhookUrl = webhookUrl;
        }
    }

    private final Notifications notifications = new Notifications();

    /** Sécurité : OIDC, groupe requis, profils et droits (type d'objet × application). */
    public static class Security {
        /** Désactivé par défaut (homelab mono-opérateur) : à activer avec un issuer OIDC. */
        private boolean enabled = false;

        /** Issuer OIDC (Keycloak/autre) — obligatoire si enabled. */
        private String issuerUri = "";

        /** Groupe Keycloak dont les membres seuls accèdent à l'API. */
        private String groupeRequis = "ordonnanceur";

        /** Claim du jeton qui porte les groupes. */
        private String groupsClaim = "groups";

        /** Client OIDC de l'interface : le claim {@code azp} du jeton doit lui être égal. */
        private String clientId = "app0000-ui";

        /** Identifiants (preferred_username) toujours ADMIN ; obligatoire quand la sécurité est activée. */
        private java.util.List<String> adminsInitiaux = new java.util.ArrayList<>();

        /** URL de la console Keycloak de gestion des utilisateurs (donnée à l'interface). */
        private String consoleUtilisateursUrl = "";

        public String getGroupeRequis() { return groupeRequis; }
        public void setGroupeRequis(String groupeRequis) { this.groupeRequis = groupeRequis; }
        public String getGroupsClaim() { return groupsClaim; }
        public void setGroupsClaim(String groupsClaim) { this.groupsClaim = groupsClaim; }
        public String getClientId() { return clientId; }
        public void setClientId(String clientId) { this.clientId = clientId; }
        public java.util.List<String> getAdminsInitiaux() { return adminsInitiaux; }
        public void setAdminsInitiaux(java.util.List<String> adminsInitiaux) {
            this.adminsInitiaux = adminsInitiaux == null ? new java.util.ArrayList<>() : adminsInitiaux;
        }
        public String getConsoleUtilisateursUrl() { return consoleUtilisateursUrl; }
        public void setConsoleUtilisateursUrl(String consoleUtilisateursUrl) { this.consoleUtilisateursUrl = consoleUtilisateursUrl; }

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getIssuerUri() { return issuerUri; }
        public void setIssuerUri(String issuerUri) { this.issuerUri = issuerUri; }
    }

    private final Security security = new Security();

    /** Publication des conceptions : voir {@link Publication}. */
    public static class Publication {
        /**
         * Vrai (défaut) : aucune conception ne se publie directement, même pour un administrateur. Elle se propose
         * (« prêt pour la production »), ses dépendances externes sont vérifiées, puis un titulaire du droit MEP la met en
         * production depuis le mode « MEPs ». Faux : publication directe permise (tests, développement).
         */
        private boolean propositionObligatoire = true;

        /** Threads des vérifications externes d'une proposition (une par job contrôlé, en parallèle). */
        private int verificationThreads = 8;

        /** Durée maximale (s) d'une vérification externe ; au-delà, le contrôle est rouge (« délai dépassé »). */
        private int verificationDelaiSecondes = 12;

        /** Délai (ms) d'ouverture TCP vers l'hôte d'un job HTTP lors de la vérification. */
        private int verificationDelaiTcpMs = 5000;

        public int getVerificationThreads() { return verificationThreads; }
        public void setVerificationThreads(int v) { this.verificationThreads = Math.max(1, v); }
        public int getVerificationDelaiSecondes() { return verificationDelaiSecondes; }
        public void setVerificationDelaiSecondes(int v) { this.verificationDelaiSecondes = Math.max(1, v); }
        public int getVerificationDelaiTcpMs() { return verificationDelaiTcpMs; }
        public void setVerificationDelaiTcpMs(int v) { this.verificationDelaiTcpMs = Math.max(1, v); }

        public boolean isPropositionObligatoire() {
            return propositionObligatoire;
        }

        public void setPropositionObligatoire(boolean propositionObligatoire) {
            this.propositionObligatoire = propositionObligatoire;
        }
    }

    private final Publication publication = new Publication();

    /** Sous-chaînes (étapes SUB_CHAIN). */
    public static class SubChain {
        /** Profondeur d'imbrication maximale : plus long chemin chaîne -> chaîne cible, en arcs. */
        private int maxDepth = 5;
        /**
         * Durée (ms) pendant laquelle le dernier filet à l'exécution réutilise le graphe des sous-chaînes (#170) ; la conception
         * le relit toujours en entier. 0 = relu à chaque lancement.
         */
        private long grapheCacheMs = 30_000;

        public int getMaxDepth() {
            return maxDepth;
        }

        public long getGrapheCacheMs() {
            return grapheCacheMs;
        }

        public void setGrapheCacheMs(long grapheCacheMs) {
            this.grapheCacheMs = grapheCacheMs;
        }

        public void setMaxDepth(int maxDepth) {
            this.maxDepth = maxDepth;
        }
    }

    private final SubChain subchain = new SubChain();

    /** Agents d'exécution distants ({@code scheduler.agents.*}). */
    public static class Agents {
        /** Active la connexion des agents (WebSocket, remise des runs) ; l'API de déclaration reste disponible. */
        private boolean enabled = true;
        /** Version du protocole agent supportée ; un agent annonçant une autre version est refusé (INCOMPATIBLE). */
        private int protocole = 1;
        /** Intervalle (s) des battements annoncé aux agents. */
        private int battementSecondes = 10;
        /** Un agent sans contact depuis plus de ce délai (s) est hors ligne. */
        private int horsLigneSecondes = 30;
        /** Nombre maximal de runs simultanés d'un agent créé sans {@code runsMax}. */
        private int runsMaxParDefaut = 10;
        /** Délai (s) avant de renvoyer un LANCER resté sans RECU. */
        private int renvoiSecondes = 60;
        /** Période (ms) de la relecture « filet » des runs à remettre. */
        private long relectureMs = 5000;
        /** Fils de remise : agents remis en parallèle (une seule remise à la fois PAR agent). */
        private int remiseThreads = 4;
        /** Période (ms) du balayage des productions anticipées : préparation des LANCER et réveil de remise à l'heure. 0 : désactivé. */
        private long preparationScanMs = 500;
        /** Durée de vie (s) d'un LANCER préparé à l'avance ; au-delà il est écarté et reconstruit. */
        private int lancerPrepareSecondes = 60;
        /** Nombre maximal de LANCER préparés gardés en mémoire (les plus anciens sont écartés). */
        private int lancerPrepareMax = 5000;
        /** Délai (s) d'indisponibilité avant l'alerte « agent hors ligne ». */
        private int alerteHorsLigneSecondes = 120;
        /** Période (s) du ping WebSocket envoyé par le serveur à chaque session d'agent (garde la connexion ouverte). */
        private int pingSecondes = 20;
        /** Une session d'agent sans battement valide depuis ce délai (s) est fermée (connexion à moitié morte). */
        private int silenceMaxSecondes = 45;
        /** Une session d'agent sans BONJOUR accepté ce délai (s) après son ouverture est fermée. */
        private int attenteBonjourSecondes = 10;
        /**
         * Fenêtre (ms) de limitation des {@code AGENT_UPDATED} dus aux runs remis ou terminés : au plus un par agent et par
         * fenêtre, le dernier changement étant toujours annoncé en fin de fenêtre. 0 = un événement par changement.
         */
        private long evenementRunsMs = 1000;
        /** Période (ms) de la surveillance des agents (alerte « hors ligne », une notification par coupure). */
        private long surveillanceMs = 30000;
        /** Un superviseur est « présent » si son dernier contact date de moins de ce délai (s). */
        private int superviseurPresenceSecondes = 120;
        /**
         * Une mise à jour (agent ou superviseur) commencée et sans rapport depuis ce délai (min) peut être abandonnée par
         * un administrateur.
         */
        private int majAbandonMinutes = 15;

        public long getSurveillanceMs() { return surveillanceMs; }
        public void setSurveillanceMs(long v) { this.surveillanceMs = Math.max(1000, v); }
        public int getSuperviseurPresenceSecondes() { return superviseurPresenceSecondes; }
        public void setSuperviseurPresenceSecondes(int v) { this.superviseurPresenceSecondes = Math.max(1, v); }
        public int getMajAbandonMinutes() { return majAbandonMinutes; }
        public void setMajAbandonMinutes(int v) { this.majAbandonMinutes = Math.max(1, v); }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getProtocole() {
            return protocole;
        }

        public void setProtocole(int protocole) {
            this.protocole = protocole;
        }

        public int getBattementSecondes() {
            return battementSecondes;
        }

        public void setBattementSecondes(int battementSecondes) {
            this.battementSecondes = battementSecondes;
        }

        public int getHorsLigneSecondes() {
            return horsLigneSecondes;
        }

        public void setHorsLigneSecondes(int horsLigneSecondes) {
            this.horsLigneSecondes = horsLigneSecondes;
        }

        public int getRunsMaxParDefaut() {
            return runsMaxParDefaut;
        }

        public void setRunsMaxParDefaut(int runsMaxParDefaut) {
            this.runsMaxParDefaut = runsMaxParDefaut;
        }

        public int getRenvoiSecondes() {
            return renvoiSecondes;
        }

        public void setRenvoiSecondes(int renvoiSecondes) {
            this.renvoiSecondes = renvoiSecondes;
        }

        public int getRemiseThreads() {
            return remiseThreads;
        }

        public void setRemiseThreads(int remiseThreads) {
            this.remiseThreads = remiseThreads;
        }

        public long getPreparationScanMs() {
            return preparationScanMs;
        }

        public void setPreparationScanMs(long preparationScanMs) {
            this.preparationScanMs = Math.max(0, preparationScanMs);
        }

        public int getLancerPrepareSecondes() {
            return lancerPrepareSecondes;
        }

        public void setLancerPrepareSecondes(int lancerPrepareSecondes) {
            this.lancerPrepareSecondes = Math.max(1, lancerPrepareSecondes);
        }

        public int getLancerPrepareMax() {
            return lancerPrepareMax;
        }

        public void setLancerPrepareMax(int lancerPrepareMax) {
            this.lancerPrepareMax = Math.max(1, lancerPrepareMax);
        }

        public long getRelectureMs() {
            return relectureMs;
        }

        public void setRelectureMs(long relectureMs) {
            this.relectureMs = relectureMs;
        }

        public int getAlerteHorsLigneSecondes() {
            return alerteHorsLigneSecondes;
        }

        public void setAlerteHorsLigneSecondes(int alerteHorsLigneSecondes) {
            this.alerteHorsLigneSecondes = alerteHorsLigneSecondes;
        }

        public int getPingSecondes() {
            return pingSecondes;
        }

        public void setPingSecondes(int pingSecondes) {
            this.pingSecondes = pingSecondes;
        }

        public int getSilenceMaxSecondes() {
            return silenceMaxSecondes;
        }

        public void setSilenceMaxSecondes(int silenceMaxSecondes) {
            this.silenceMaxSecondes = silenceMaxSecondes;
        }

        public int getAttenteBonjourSecondes() {
            return attenteBonjourSecondes;
        }

        public void setAttenteBonjourSecondes(int attenteBonjourSecondes) {
            this.attenteBonjourSecondes = attenteBonjourSecondes;
        }

        public long getEvenementRunsMs() {
            return evenementRunsMs;
        }

        public void setEvenementRunsMs(long evenementRunsMs) {
            this.evenementRunsMs = evenementRunsMs;
        }
    }

    private final Agents agents = new Agents();

    public Agents getAgents() {
        return agents;
    }

    /** Arrêt propre d'une instance du serveur ({@code scheduler.vidange.*}). */
    public static class Vidange {
        /** Attente maximale de la fin des runs locaux de l'instance avant de les arrêter (échec, retries appliqués). */
        private int maxSecondes = 900;
        /**
         * Vidange à l'arrêt du contexte (SIGTERM). Désactivée dans les tests : à la fermeture de la JVM de test, les
         * contextes se ferment après la base qu'ils partagent, et chaque requête attendrait le délai de connexion.
         */
        private boolean aLArret = true;

        public boolean isALArret() { return aLArret; }
        public void setALArret(boolean v) { this.aLArret = v; }
        /** Période du battement de l'instance dans {@code instance_serveur}. */
        private int battementSecondes = 5;
        /** Une instance sans battement depuis cette durée est considérée arrêtée (ses runs locaux sont orphelins). */
        private int silenceMaxSecondes = 30;
        /** Les lignes d'instances arrêtées ou muettes depuis ce délai (h) sont supprimées de {@code instance_serveur}. */
        private int oubliInstancesHeures = 24;

        public int getOubliInstancesHeures() { return oubliInstancesHeures; }
        public void setOubliInstancesHeures(int v) { this.oubliInstancesHeures = Math.max(1, v); }
        public int getMaxSecondes() { return maxSecondes; }
        public void setMaxSecondes(int v) { this.maxSecondes = v; }
        public int getBattementSecondes() { return battementSecondes; }
        public void setBattementSecondes(int v) { this.battementSecondes = v; }
        public int getSilenceMaxSecondes() { return silenceMaxSecondes; }
        public void setSilenceMaxSecondes(int v) { this.silenceMaxSecondes = v; }
    }

    private final Vidange vidange = new Vidange();

    public Vidange getVidange() {
        return vidange;
    }

    public SubChain getSubchain() {
        return subchain;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getTickFastMs() {
        return tickFastMs;
    }

    public void setTickFastMs(long tickFastMs) {
        this.tickFastMs = tickFastMs;
    }

    public long getReveilRegroupementMs() {
        return reveilRegroupementMs;
    }

    public void setReveilRegroupementMs(long reveilRegroupementMs) {
        this.reveilRegroupementMs = reveilRegroupementMs;
    }

    public int getAvancementVoies() {
        return avancementVoies;
    }

    public void setAvancementVoies(int avancementVoies) {
        this.avancementVoies = avancementVoies;
    }

    public long getAvancementFiletDelaiMaxMs() {
        return avancementFiletDelaiMaxMs;
    }

    public void setAvancementFiletDelaiMaxMs(long avancementFiletDelaiMaxMs) {
        this.avancementFiletDelaiMaxMs = avancementFiletDelaiMaxMs;
    }

    public int getAvancementFiletTranche() {
        return avancementFiletTranche;
    }

    public void setAvancementFiletTranche(int avancementFiletTranche) {
        this.avancementFiletTranche = avancementFiletTranche;
    }

    public long getAvancementCibleBudgetMs() {
        return avancementCibleBudgetMs;
    }

    public void setAvancementCibleBudgetMs(long avancementCibleBudgetMs) {
        this.avancementCibleBudgetMs = avancementCibleBudgetMs;
    }

    public int getAvancementTranche() {
        return avancementTranche;
    }

    public void setAvancementTranche(int avancementTranche) {
        this.avancementTranche = avancementTranche;
    }

    public int getMaxPassesPerTick() {
        return maxPassesPerTick;
    }

    public void setMaxPassesPerTick(int maxPassesPerTick) {
        this.maxPassesPerTick = maxPassesPerTick;
    }

    public long getTickMs() {
        return tickMs;
    }

    public void setTickMs(long tickMs) {
        this.tickMs = tickMs;
    }

    public String getTimezone() {
        return timezone;
    }

    public void setTimezone(String timezone) {
        this.timezone = timezone;
    }

    public long getCatchupLookbackHours() {
        return catchupLookbackHours;
    }

    public void setCatchupLookbackHours(long catchupLookbackHours) {
        this.catchupLookbackHours = catchupLookbackHours;
    }

    public int getMaxSlotsPerTick() {
        return maxSlotsPerTick;
    }

    public void setMaxSlotsPerTick(int maxSlotsPerTick) {
        this.maxSlotsPerTick = maxSlotsPerTick;
    }

    public int getMaxReconciliationMinutes() {
        return maxReconciliationMinutes;
    }

    public void setMaxReconciliationMinutes(int maxReconciliationMinutes) {
        this.maxReconciliationMinutes = maxReconciliationMinutes;
    }

    public long getLeaseCacheMs() {
        return leaseCacheMs;
    }

    public void setLeaseCacheMs(long leaseCacheMs) {
        this.leaseCacheMs = leaseCacheMs;
    }

    public long getLeaseTtlMs() {
        return leaseTtlMs;
    }

    public void setLeaseTtlMs(long leaseTtlMs) {
        this.leaseTtlMs = leaseTtlMs;
    }

    public int getCreationThreads() {
        return creationThreads;
    }

    public void setCreationThreads(int creationThreads) {
        this.creationThreads = creationThreads;
    }

    public int getCreationLot() {
        return creationLot;
    }

    public void setCreationLot(int creationLot) {
        this.creationLot = creationLot;
    }

    public int getDemarrageThreads() {
        return demarrageThreads;
    }

    public void setDemarrageThreads(int demarrageThreads) {
        this.demarrageThreads = demarrageThreads;
    }

    public int getGrapheCacheMaxChaines() {
        return grapheCacheMaxChaines;
    }

    public void setGrapheCacheMaxChaines(int grapheCacheMaxChaines) {
        this.grapheCacheMaxChaines = grapheCacheMaxChaines;
    }

    public int getFinsThreads() {
        return finsThreads;
    }

    public void setFinsThreads(int finsThreads) {
        this.finsThreads = Math.max(1, finsThreads);
    }

    public long getFinsRegroupementMs() {
        return finsRegroupementMs;
    }

    public void setFinsRegroupementMs(long finsRegroupementMs) {
        this.finsRegroupementMs = finsRegroupementMs;
    }

    public int getDemarrageLot() {
        return demarrageLot;
    }

    public void setDemarrageLot(int demarrageLot) {
        this.demarrageLot = demarrageLot;
    }

    public int getWorkerThreads() {
        return workerThreads;
    }

    public void setWorkerThreads(int workerThreads) {
        this.workerThreads = workerThreads;
    }

    /** Jobs SHELL : environnement du processus et répertoire de travail (voir {@code ShellEnvironnement}). */
    public static class Shell {
        /**
         * Variables d'environnement du pod transmises au shell ; toutes les autres (DB_PASSWORD, secrets Kubernetes
         * injectés, jetons) sont retirées. Les variables de l'application et de la chaîne s'y ajoutent.
         */
        private java.util.List<String> variablesHeritees = new java.util.ArrayList<>(
                java.util.List.of("PATH", "LANG", "LC_ALL", "TZ"));

        /** Racine des répertoires de travail (un sous-répertoire par run, supprimé ensuite) ; vide = répertoire temporaire. */
        private String workDir = "";

        public java.util.List<String> getVariablesHeritees() { return variablesHeritees; }
        public void setVariablesHeritees(java.util.List<String> v) {
            this.variablesHeritees = v == null ? new java.util.ArrayList<>() : v;
        }
        public String getWorkDir() { return workDir; }
        public void setWorkDir(String workDir) { this.workDir = workDir == null ? "" : workDir; }
    }

    private final Shell shell = new Shell();

    /** Jobs HTTP : filtrage des destinations (anti-SSRF, voir {@code FiltreSortantHttp}). */
    public static class Http {
        /**
         * Exceptions au refus : motifs de noms d'hôtes ({@code *.homelab.local}, {@code vault.vault.svc.cluster.local}) ou
         * réseaux CIDR ({@code 10.43.0.0/16}, {@code 192.168.20.5}). Un hôte désigné ici est joignable même si son adresse
         * est dans une plage refusée.
         */
        private java.util.List<String> hotesAutorises = new java.util.ArrayList<>();

        /** Vrai : seuls les hôtes de {@link #hotesAutorises} sont joignables (liste blanche exclusive). */
        private boolean modeStrict = false;

        /** Plages refusées en plus du bouclage, du link-local (métadonnées cloud) et de l'adresse nulle : services Kubernetes. */
        private java.util.List<String> reseauxRefuses = new java.util.ArrayList<>(java.util.List.of(
                "10.96.0.0/12", "10.43.0.0/16", "fc00::/7", "0.0.0.0/8"));

        /** Suffixes de noms refusés (services Kubernetes, métadonnées). */
        private java.util.List<String> suffixesRefuses = new java.util.ArrayList<>(java.util.List.of(
                ".svc", ".cluster.local", ".internal", "localhost"));

        /** Nombre maximal de redirections suivies (chacune est revérifiée). */
        private int maxRedirections = 5;

        /** Timeout (s) d'un appel HTTP dont le job ne fixe pas {@code timeoutSeconds}. */
        private int timeoutDefautSecondes = 60;

        public int getTimeoutDefautSecondes() { return timeoutDefautSecondes; }
        public void setTimeoutDefautSecondes(int v) { this.timeoutDefautSecondes = Math.max(1, v); }
        public java.util.List<String> getHotesAutorises() { return hotesAutorises; }
        public void setHotesAutorises(java.util.List<String> v) {
            this.hotesAutorises = v == null ? new java.util.ArrayList<>() : v;
        }
        public boolean isModeStrict() { return modeStrict; }
        public void setModeStrict(boolean modeStrict) { this.modeStrict = modeStrict; }
        public java.util.List<String> getReseauxRefuses() { return reseauxRefuses; }
        public void setReseauxRefuses(java.util.List<String> v) {
            this.reseauxRefuses = v == null ? new java.util.ArrayList<>() : v;
        }
        public java.util.List<String> getSuffixesRefuses() { return suffixesRefuses; }
        public void setSuffixesRefuses(java.util.List<String> v) {
            this.suffixesRefuses = v == null ? new java.util.ArrayList<>() : v;
        }
        public int getMaxRedirections() { return maxRedirections; }
        public void setMaxRedirections(int maxRedirections) { this.maxRedirections = Math.max(0, maxRedirections); }
    }

    private final Http http = new Http();

    public Shell getShell() {
        return shell;
    }

    public Http getHttp() {
        return http;
    }

    public K8s getK8s() {
        return k8s;
    }

    public Notifications getNotifications() {
        return notifications;
    }

    public Security getSecurity() {
        return security;
    }

    public Publication getPublication() {
        return publication;
    }

    private final Creneaux creneaux = new Creneaux();

    public Creneaux getCreneaux() {
        return creneaux;
    }

    /** Création anticipée des productions (voir {@code TriggerScheduler}, {@code ReveilCreneaux}). */
    public static class Creneaux {
        /**
         * Les créneaux CRON / CYCLIC qui tombent dans {@code ]maintenant ; maintenant + anticipation]} sont matérialisés dès
         * maintenant (production et runs WAITING, {@code production.scheduled_at} = instant du créneau) ; les runs partent
         * à l'instant du créneau. 0 : création à l'heure du créneau (comportement historique).
         */
        private long anticipationMs = 10000;

        public long getAnticipationMs() {
            return anticipationMs;
        }

        public void setAnticipationMs(long anticipationMs) {
            this.anticipationMs = Math.max(0, anticipationMs);
        }

        /**
         * Nombre de jours examinés pour trouver le prochain créneau CYCLIC (réveil à l'heure exacte). Un déclencheur sans
         * créneau dans cet horizon n'est pas reprogrammé : le tick complet reste le filet.
         */
        private int horizonCycliqueJours = 3;
        /**
         * Vrai : la grille des créneaux d'un déclencheur CYCLIC est décalée d'un nombre de secondes propre au déclencheur (inférieur à
         * son pas). Sans décalage, tous les déclencheurs de même pas et de même début de fenêtre tirent à la même seconde et créent
         * en rafale des milliers de runs prêts d'un coup.
         */
        private boolean etalementCyclique = false;

        public int getHorizonCycliqueJours() { return horizonCycliqueJours; }
        public void setHorizonCycliqueJours(int v) { this.horizonCycliqueJours = Math.max(1, v); }
        public boolean isEtalementCyclique() { return etalementCyclique; }
        public void setEtalementCyclique(boolean v) { this.etalementCyclique = v; }
    }

    private final Limites limites = new Limites();

    public Limites getLimites() {
        return limites;
    }

    /** Limite de productions simultanées par application (voir {@code LimitesProductions}). */
    public static class Limites {
        /** Durée (ms) pendant laquelle les plafonds lus en base sont gardés en mémoire ; une écriture locale rafraîchit tout de suite. */
        private long cacheMs = 5000;

        public long getCacheMs() { return cacheMs; }
        public void setCacheMs(long v) { this.cacheMs = Math.max(0, v); }
    }

    private final Message message = new Message();

    public Message getMessage() {
        return message;
    }

    /** Jobs MESSAGE (Kafka) ; l'activation passe par {@code scheduler.message.enabled} ({@code @ConditionalOnProperty}). */
    public static class Message {
        /** Délai (s) d'une publication dont le job ne fixe pas {@code timeoutSeconds} (plafonné à 24 h). */
        private int timeoutDefautSecondes = 60;

        public int getTimeoutDefautSecondes() { return timeoutDefautSecondes; }
        public void setTimeoutDefautSecondes(int v) { this.timeoutDefautSecondes = Math.max(1, v); }
    }

    private final Sql sql = new Sql();

    public Sql getSql() {
        return sql;
    }

    /** Jobs SQL_SCRIPT ; l'activation passe par {@code scheduler.sql.enabled} ({@code @ConditionalOnProperty}). */
    public static class Sql {
        /** Délai (s) d'ouverture de la connexion JDBC ({@code DriverManager.setLoginTimeout}). */
        private int loginTimeoutSecondes = 30;

        public int getLoginTimeoutSecondes() { return loginTimeoutSecondes; }
        public void setLoginTimeoutSecondes(int v) { this.loginTimeoutSecondes = Math.max(1, v); }
    }

    /** Période (ms) de relecture en base des jauges de parallélisme et des agents ({@code scheduler.metriques-ms}). */
    private long metriquesMs = 5000;

    public long getMetriquesMs() {
        return metriquesMs;
    }

    public void setMetriquesMs(long metriquesMs) {
        this.metriquesMs = Math.max(100, metriquesMs);
    }

    private final Moteur moteur = new Moteur();

    public Moteur getMoteur() {
        return moteur;
    }

    /** Moteur d'exécution : mode (postgres, ancien moteur, ou redis) et connexion au magasin Redis ({@code MagasinRedis}). */
    public static class Moteur {
        /** {@code postgres} (ancien moteur) ou {@code redis} (état des productions et runs actifs dans Redis). */
        private String mode = "postgres";
        /** Avec {@code mode=redis} : {@code redis} (MagasinRedis) ou {@code memoire} (MagasinMemoire, tests seulement). */
        private String magasin = "redis";
        /** Hôte Redis (mode redis) ; vide si on passe par des sentinelles. */
        private String redisHote = "";
        private int redisPort = 6379;
        /** Sentinelles {@code hote:port,hote:port} ; prioritaires sur {@code redis-hote}. */
        private String redisSentinelles = "";
        /**
         * Instances Redis du moteur (une par shard), séparées par des virgules, chacune {@code hote:port} avec un suffixe
         * facultatif {@code /base} ({@code localhost:6379/14}, sans suffixe : {@code redis-base}) ; vide = un seul Redis
         * (redis-hote / redis-port). Incompatible avec {@code redis-sentinelles} dès qu'il y a plus d'une instance.
         */
        private String redisHotes = "";
        /** Index (dans {@code redis-hotes}) de l'instance coordinatrice : registre global, files d'agents, instances, jetons. */
        private int redisCoordinateur = 0;
        /** Nom du maître suivi par les sentinelles. */
        private String redisMaitre = "";
        private int redisBase = 1;
        /** Mot de passe : uniquement par SCHEDULER_MOTEUR_REDISMOTDEPASSE (secret), jamais dans le fichier. */
        private String redisMotDePasse = "";
        /** Répliques qui doivent acquitter (WAIT) une transition de démarrage avant tout lancement. */
        private int waitReplicas = 1;
        /** Délai (ms) de ce WAIT. */
        private int waitMs = 500;
        /** Durée de vie (s) du battement d'une réplique. */
        private int instanceTtlS = 10;
        /** Productions terminées archivées en base par lot. */
        private int archiveLot = 500;
        /** Fils de l'archiveur par réplique pour lire, purger et accuser en parallèle les productions d'un lot. */
        private int archiveThreads = 8;
        /** Pause (ms) entre deux cycles de l'archiveur (productions terminées du magasin copiées dans postgres). */
        private long archiveMs = 1000;
        /** Délai (s) après lequel une demande d'archivage livrée sans accusé (crash, échec) est reprise par une réplique. */
        private int archiveReclamationS = 60;
        /** Durée (s) pendant laquelle les clés d'unicité et de dernière occurrence d'une production archivée sont gardées. */
        private long archiveGardeS = 172800;
        /** Pause (ms) entre deux cycles de la boucle de consommation d'une réplique (évaluation, prise, démarrage). */
        private int priseMs = 10;
        /** Runs pris au plus par type et par cycle. */
        private int priseLot = 200;
        /** Notifications de barrière entre shards livrées au plus par shard et par cycle du relais (plusieurs shards). */
        private int relaisBarriereLot = 200;
        /** Entrées de jetons de ressources examinées au plus par balayage et par shard (le reste est repris au balayage suivant). */
        private int balayageRessourcesPlafond = 500;
        /** Délai maximal (ms) avant le prochain examen d'un run qui garde ses jetons de ressources. */
        private long reexamenJetonsMs = 60_000;
        /** Période (ms) du balayage des jetons de ressources et du réveil de secours des attentes (plusieurs shards). */
        private long secoursRessourcesMs = 5_000;
        /** Fils qui évaluent en parallèle les productions dues d'un cycle (une évaluation = quelques allers-retours Redis). S'applique PAR shard. */
        private int evaluationThreads = 32;
        /** Vrai : l'évaluation des productions tourne dans sa propre boucle, en parallèle de la prise et du lancement des runs. */
        private boolean evaluationSeparee = true;
        /** Fils qui lancent en parallèle les runs d'un lot pris (chaque lancement relit chaîne, étape et job dans postgres). */
        private int lancementThreads = 16;
        /** Boucles de prise et de lancement par réplique ET PAR shard (la première fait aussi l'entretien) : plusieurs vident une rafale de runs prêts plus vite. */
        private int priseBoucles = 1;
        /** Runs par tranche de préchargement de la configuration (chaînes, étapes, jobs) ; les tranches d'un lot sont lues en parallèle. */
        private int prechargementTranche = 100;
        /** Durée de validité (ms) de la configuration d'un job en cache (priorité, ressources, retries) : un job modifié est pris en compte après ce délai. */
        private long configValiditeMs = 30_000;
        /** Nombre maximal de configurations de job en cache (vidé au-delà) : à porter au nombre de jobs actifs pour que le cache serve. */
        private int configBorne = 100_000;
        /** Âge (ms) à partir duquel un run pris mais jamais démarré est remis dans sa file (réplique morte entre prise et démarrage). */
        private long prisePerimeeMs = 30_000;
        /** Connexions Redis dédiées au démarrage (script + WAIT sur la même connexion), au plus autant de lots à la fois. */
        private int waitConnexions = 4;
        /** Période (ms) du balayage des runs orphelins (instances sans battement) et des échéances de suivi des runs. */
        private long orphelinsMs = 10_000;
        /**
         * Validité (ms) de la lecture d'ensemble du magasin que garde {@code LecteurRedis} pour les durées prévues (une fois
         * par job, sans index) : 0 = jamais de cache. Les écrans de liste ne l'utilisent pas.
         */
        private int lectureCacheMs = 1000;
        /** Validité (ms) des compteurs d'exploitation calculés depuis le magasin (un parcours de toutes les productions actives). */
        private int compteursCacheMs = 15000;

        /** Période (s) du filet de réévaluation : une production active non évaluée depuis ce délai est remise à évaluer. */
        private int reevaluationSecuriteS = 300;
        /** Productions actives examinées au plus par passe du filet de réévaluation. */
        private int reevaluationLot = 2000;

        public int getReevaluationSecuriteS() { return reevaluationSecuriteS; }
        public void setReevaluationSecuriteS(int v) { this.reevaluationSecuriteS = Math.max(1, v); }
        public int getReevaluationLot() { return reevaluationLot; }
        public void setReevaluationLot(int v) { this.reevaluationLot = Math.max(1, v); }

        public int getCompteursCacheMs() { return compteursCacheMs; }
        public void setCompteursCacheMs(int v) { this.compteursCacheMs = Math.max(0, v); }
        public int getLectureCacheMs() { return lectureCacheMs; }
        public void setLectureCacheMs(int v) { this.lectureCacheMs = Math.max(0, v); }

        public String getMode() { return mode; }
        public void setMode(String v) { this.mode = v == null ? "postgres" : v; }
        public String getMagasin() { return magasin; }
        public void setMagasin(String v) { this.magasin = v == null ? "redis" : v; }
        public String getRedisHote() { return redisHote; }
        public void setRedisHote(String v) { this.redisHote = v == null ? "" : v; }
        public int getRedisPort() { return redisPort; }
        public void setRedisPort(int v) { this.redisPort = v; }
        public String getRedisSentinelles() { return redisSentinelles; }
        public void setRedisSentinelles(String v) { this.redisSentinelles = v == null ? "" : v; }
        public String getRedisHotes() { return redisHotes; }
        public void setRedisHotes(String v) { this.redisHotes = v == null ? "" : v; }
        /** Nombre d'instances Redis (shards) : entrées non vides de {@code redis-hotes}, 1 si vide. */
        public int shards() {
            long n = java.util.Arrays.stream(redisHotes.split(",")).filter(h -> !h.isBlank()).count();
            return n == 0 ? 1 : (int) n;
        }
        public int getRedisCoordinateur() { return redisCoordinateur; }
        public void setRedisCoordinateur(int v) { this.redisCoordinateur = v; }
        public String getRedisMaitre() { return redisMaitre; }
        public void setRedisMaitre(String v) { this.redisMaitre = v == null ? "" : v; }
        public int getRedisBase() { return redisBase; }
        public void setRedisBase(int v) { this.redisBase = Math.max(0, v); }
        public String getRedisMotDePasse() { return redisMotDePasse; }
        public void setRedisMotDePasse(String v) { this.redisMotDePasse = v == null ? "" : v; }
        public int getWaitReplicas() { return waitReplicas; }
        public void setWaitReplicas(int v) { this.waitReplicas = Math.max(0, v); }
        public int getWaitMs() { return waitMs; }
        public void setWaitMs(int v) { this.waitMs = Math.max(0, v); }
        public int getInstanceTtlS() { return instanceTtlS; }
        public void setInstanceTtlS(int v) { this.instanceTtlS = Math.max(1, v); }
        public int getArchiveLot() { return archiveLot; }
        public void setArchiveLot(int v) { this.archiveLot = Math.max(1, v); }
        public int getArchiveThreads() { return archiveThreads; }
        public void setArchiveThreads(int v) { this.archiveThreads = Math.max(1, v); }
        public long getArchiveMs() { return archiveMs; }
        public void setArchiveMs(long v) { this.archiveMs = Math.max(1, v); }
        public int getArchiveReclamationS() { return archiveReclamationS; }
        public void setArchiveReclamationS(int v) { this.archiveReclamationS = Math.max(1, v); }
        public long getArchiveGardeS() { return archiveGardeS; }
        public void setArchiveGardeS(long v) { this.archiveGardeS = Math.max(0, v); }
        public int getPriseMs() { return priseMs; }
        public void setPriseMs(int v) { this.priseMs = Math.max(1, v); }
        public boolean isEvaluationSeparee() { return evaluationSeparee; }
        public void setEvaluationSeparee(boolean v) { this.evaluationSeparee = v; }
        public int getEvaluationThreads() { return evaluationThreads; }
        public void setEvaluationThreads(int v) { this.evaluationThreads = Math.max(1, v); }
        public int getLancementThreads() { return lancementThreads; }
        public void setLancementThreads(int v) { this.lancementThreads = Math.max(1, v); }
        public int getPriseBoucles() { return priseBoucles; }
        public void setPriseBoucles(int v) { this.priseBoucles = Math.max(1, v); }
        public int getPrechargementTranche() { return prechargementTranche; }
        public void setPrechargementTranche(int v) { this.prechargementTranche = Math.max(1, v); }
        public long getConfigValiditeMs() { return configValiditeMs; }
        public void setConfigValiditeMs(long v) { this.configValiditeMs = Math.max(0, v); }
        public int getConfigBorne() { return configBorne; }
        public void setConfigBorne(int v) { this.configBorne = Math.max(1, v); }
        public int getRelaisBarriereLot() { return relaisBarriereLot; }
        public void setRelaisBarriereLot(int v) { this.relaisBarriereLot = Math.max(1, v); }
        public int getBalayageRessourcesPlafond() { return balayageRessourcesPlafond; }
        public void setBalayageRessourcesPlafond(int v) { this.balayageRessourcesPlafond = Math.max(1, v); }
        public long getReexamenJetonsMs() { return reexamenJetonsMs; }
        public void setReexamenJetonsMs(long v) { this.reexamenJetonsMs = Math.max(1000, v); }
        public long getSecoursRessourcesMs() { return secoursRessourcesMs; }
        public void setSecoursRessourcesMs(long v) { this.secoursRessourcesMs = Math.max(100, v); }
        public int getPriseLot() { return priseLot; }
        public void setPriseLot(int v) { this.priseLot = Math.max(1, v); }
        public long getPrisePerimeeMs() { return prisePerimeeMs; }
        public void setPrisePerimeeMs(long v) { this.prisePerimeeMs = Math.max(1000, v); }
        public int getWaitConnexions() { return waitConnexions; }
        public void setWaitConnexions(int v) { this.waitConnexions = Math.max(1, v); }
        public long getOrphelinsMs() { return orphelinsMs; }
        public void setOrphelinsMs(long v) { this.orphelinsMs = Math.max(100, v); }

        private final ContrePression contrePression = new ContrePression();

        public ContrePression getContrePression() { return contrePression; }

        /**
         * Contre-pression globale (#259, mode redis) : quand le moteur est en retard, les créneaux CYCLIC sont ignorés jusqu'au
         * retour à la normale (hystérésis). Désactivée par défaut.
         */
        public static class ContrePression {
            /** Faux : aucun créneau n'est jamais ignoré pour cause de retard du moteur. */
            private boolean enabled = false;
            /** Retard moyen de démarrage (ms) à partir duquel la contre-pression s'active. */
            private long retardEntreeMs = 60_000;
            /** Retard moyen de démarrage (ms) sous lequel elle peut cesser (ramené à l'entrée s'il la dépasse). */
            private long retardSortieMs = 15_000;
            /** Runs RUNNING + prêts en file (tous shards) à partir desquels elle s'active ; 0 = ignoré. */
            private long plafondRunsActifs = 0;
            /** Productions actives (tous shards) à partir desquelles elle s'active ; 0 = ignoré. */
            private long plafondProductionsActives = 0;
            /** Sortie des plafonds sous ce pourcentage du plafond. */
            private int sortiePourcent = 80;
            /** Durée minimale (ms) d'activation avant toute sortie (anti-battement). */
            private long dureeMinimaleMs = 60_000;
            /** Fenêtre (ms) du retard moyen et période minimale entre deux mesures dans Redis. */
            private long fenetreMs = 10_000;

            public boolean isEnabled() { return enabled; }
            public void setEnabled(boolean v) { this.enabled = v; }
            public long getRetardEntreeMs() { return retardEntreeMs; }
            public void setRetardEntreeMs(long v) { this.retardEntreeMs = Math.max(1, v); }
            public long getRetardSortieMs() { return retardSortieMs; }
            public void setRetardSortieMs(long v) { this.retardSortieMs = Math.max(0, v); }
            public long getPlafondRunsActifs() { return plafondRunsActifs; }
            public void setPlafondRunsActifs(long v) { this.plafondRunsActifs = Math.max(0, v); }
            public long getPlafondProductionsActives() { return plafondProductionsActives; }
            public void setPlafondProductionsActives(long v) { this.plafondProductionsActives = Math.max(0, v); }
            public int getSortiePourcent() { return sortiePourcent; }
            public void setSortiePourcent(int v) { this.sortiePourcent = Math.max(1, Math.min(100, v)); }
            public long getDureeMinimaleMs() { return dureeMinimaleMs; }
            public void setDureeMinimaleMs(long v) { this.dureeMinimaleMs = Math.max(0, v); }
            public long getFenetreMs() { return fenetreMs; }
            public void setFenetreMs(long v) { this.fenetreMs = Math.max(100, v); }
        }
    }

    private final Metriques metriques = new Metriques();

    public Metriques getMetriques() {
        return metriques;
    }

    /** Métriques de SLA des démarrages et durées de runs ({@code MetriquesSla}). */
    public static class Metriques {
        /** Seuil (ms) au-delà duquel un démarrage compte dans {@code scheduler_sla_depasse_total}. */
        private long slaDemarrageMs = 1000;
        /** Retard (ms) au-delà duquel un démarrage est classé {@code origine=reprise}. */
        private long retardMaxMs = 3_600_000;
        /** Mesures en attente de calcul (un thread dédié) ; file pleine = mesure ignorée. */
        private int slaFile = 256;
        /**
         * Valeurs distinctes de l'étiquette {@code chaine} gardées par les métriques {@code scheduler_*} ; au-delà, les chaînes
         * suivantes sont comptées sous {@code chaine="autres"} (à 10 000 chaînes : 52 Mo par scrape, Prometheus tué par manque de mémoire).
         */
        private int chainesMax = 200;

        public int getChainesMax() { return chainesMax; }
        public void setChainesMax(int v) { this.chainesMax = Math.max(1, v); }
        public long getSlaDemarrageMs() { return slaDemarrageMs; }
        public void setSlaDemarrageMs(long v) { this.slaDemarrageMs = Math.max(0, v); }
        public long getRetardMaxMs() { return retardMaxMs; }
        public void setRetardMaxMs(long v) { this.retardMaxMs = Math.max(0, v); }
        public int getSlaFile() { return slaFile; }
        public void setSlaFile(int v) { this.slaFile = Math.max(1, v); }
    }

    private final Runs runs = new Runs();

    public Runs getRuns() {
        return runs;
    }

    /** Page Runs : cumuls par minute/heure/jour ({@code CumulRuns}) et cache des statistiques ({@code StatistiquesRuns}). */
    public static class Runs {
        /** Période (ms) du calcul des cumuls. */
        private long cumulMs = 10000;
        /** Runs lus au plus par passage de cumul. */
        private int cumulLot = 50000;
        /** Marge (ms) de relecture des fins récentes (transactions validées en retard). */
        private long cumulMargeMs = 120000;
        /** Durée (ms) de cache des statistiques calculées. */
        private long statsCacheMs = 2000;

        public long getCumulMs() { return cumulMs; }
        public void setCumulMs(long v) { this.cumulMs = v; }
        public int getCumulLot() { return cumulLot; }
        public void setCumulLot(int v) { this.cumulLot = Math.max(1, v); }
        public long getCumulMargeMs() { return cumulMargeMs; }
        public void setCumulMargeMs(long v) { this.cumulMargeMs = Math.max(0, v); }
        public long getStatsCacheMs() { return statsCacheMs; }
        public void setStatsCacheMs(long v) { this.statsCacheMs = Math.max(0, v); }
    }

    private final Exploitation exploitation = new Exploitation();

    public Exploitation getExploitation() {
        return exploitation;
    }

    /** Écran Exploitation (#265) : file des incidents ({@code IncidentsService}). */
    public static class Exploitation {
        /** Retard (ms) au-delà du créneau de la production après lequel un run en attente ou retenu devient un incident. */
        private long seuilAttenteMs = 900000;
        /** Validité (ms) de la lecture d'ensemble du magasin (mode redis) pour la file ; 0 = pas de cache. */
        private long incidentsCacheMs = 2000;
        /** Dépassement de durée : un run RUNNING devient un incident au-delà de durée prévue × ce facteur. */
        private double facteurDepassement = 2.0;
        /** Sans durée prévue (trop peu d'exécutions) : durée (ms) au-delà de laquelle un run RUNNING est un incident ; 0 = jamais. */
        private long dureeMaxSansReferenceMs = 14400000;
        /** Incidents renvoyés au plus (les plus anciens d'abord). */
        private int incidentsMax = 500;

        public long getSeuilAttenteMs() { return seuilAttenteMs; }
        public void setSeuilAttenteMs(long v) { this.seuilAttenteMs = Math.max(0, v); }
        public long getIncidentsCacheMs() { return incidentsCacheMs; }
        public void setIncidentsCacheMs(long v) { this.incidentsCacheMs = Math.max(0, v); }
        public double getFacteurDepassement() { return facteurDepassement; }
        public void setFacteurDepassement(double v) { this.facteurDepassement = Math.max(1.0, v); }
        public long getDureeMaxSansReferenceMs() { return dureeMaxSansReferenceMs; }
        public void setDureeMaxSansReferenceMs(long v) { this.dureeMaxSansReferenceMs = Math.max(0, v); }
        public int getIncidentsMax() { return incidentsMax; }
        public void setIncidentsMax(int v) { this.incidentsMax = Math.max(1, v); }
    }

    private final DureePrevue dureePrevue = new DureePrevue();

    public DureePrevue getDureePrevue() {
        return dureePrevue;
    }

    /** Durée prévue d'un job (alerte ON_OVERRUN, métriques SLA) : voir {@code ExpectedDurationService}. */
    public static class DureePrevue {
        /** Nombre de dernières exécutions DONE_OK moyennées. */
        private int fenetre = 10;
        /** Nombre minimal d'exécutions exploitables avant de calculer une durée prévue (sinon : aucune). */
        private int minEchantillons = 3;

        public int getFenetre() { return fenetre; }
        public void setFenetre(int v) { this.fenetre = Math.max(1, v); }
        public int getMinEchantillons() { return minEchantillons; }
        public void setMinEchantillons(int v) { this.minEchantillons = Math.max(1, v); }
    }

    private final Base base = new Base();

    public Base getBase() {
        return base;
    }

    /** Écritures du moteur en base (#160). */
    public static class Base {
        /**
         * {@code SET LOCAL synchronous_commit = off} dans les seules transactions du moteur dont la perte se rejoue d'elle-même
         * (voir {@code CommitAsynchrone}). PostgreSQL seulement ; ignoré ailleurs.
         */
        private boolean commitAsynchrone = false;

        public boolean isCommitAsynchrone() { return commitAsynchrone; }
        public void setCommitAsynchrone(boolean v) { this.commitAsynchrone = v; }
    }

    private final Retention retention = new Retention();

    public Retention getRetention() {
        return retention;
    }

    /** Rétention des données (voir {@code PurgeRetention}) : durées en jours, une valeur <= 0 conserve sans limite. */
    public static class Retention {
        /** Passage automatique (sur la réplique porteuse du lease) ; le passage manuel reste possible. */
        private boolean enabled = true;
        private int productionsJours = 90;
        private int logsJours = 30;
        private int auditJours = 365;
        private int propositionsJours = 180;
        /** Lignes (productions, runs…) supprimées par transaction. */
        private int lotTaille = 500;
        /** Lots maximum par catégorie et par passage ; le passage suivant reprend. */
        private int maxLotsParPassage = 200;
        private long pauseEntreLotsMs = 50;
        private long intervalleMinutes = 60;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getProductionsJours() { return productionsJours; }
        public void setProductionsJours(int v) { this.productionsJours = v; }
        public int getLogsJours() { return logsJours; }
        public void setLogsJours(int v) { this.logsJours = v; }
        public int getAuditJours() { return auditJours; }
        public void setAuditJours(int v) { this.auditJours = v; }
        public int getPropositionsJours() { return propositionsJours; }
        public void setPropositionsJours(int v) { this.propositionsJours = v; }
        public int getLotTaille() { return lotTaille; }
        public void setLotTaille(int v) { this.lotTaille = v; }
        public int getMaxLotsParPassage() { return maxLotsParPassage; }
        public void setMaxLotsParPassage(int v) { this.maxLotsParPassage = v; }
        public long getPauseEntreLotsMs() { return pauseEntreLotsMs; }
        public void setPauseEntreLotsMs(long v) { this.pauseEntreLotsMs = v; }
        public long getIntervalleMinutes() { return intervalleMinutes; }
        public void setIntervalleMinutes(long v) { this.intervalleMinutes = v; }
    }
}
