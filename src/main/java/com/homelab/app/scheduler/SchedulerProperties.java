package com.homelab.app.scheduler;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "scheduler")
public class SchedulerProperties {

    /** Active/désactive le tick automatique (les lancements manuels restent possibles). */
    private boolean enabled = true;

    /** Intervalle du tick en ms. */
    private long tickMs = 30000;

    /** Fuseau des calendriers et fenêtres de temps. */
    private String timezone = "Europe/Paris";

    /** Fenêtre de recherche (heures) au premier démarrage quand la stratégie de rattrapage est ALL. */
    private long catchupLookbackHours = 48;

    /** Nb max de créneaux traités par trigger et par tick (contrepoids au rattrapage massif). */
    private int maxSlotsPerTick = 64;

    /** Threads d'exécution locale (SHELL / HTTP). */
    private int workerThreads = 8;

    private final K8s k8s = new K8s();

    public static class K8s {
        /** Active l'exécuteur Kubernetes (Jobs). */
        private boolean enabled = false;

        /** Namespace de lancement des Jobs K8S. */
        private String namespace = "app0000";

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

        public String getWebhookUrl() {
            return webhookUrl;
        }

        public void setWebhookUrl(String webhookUrl) {
            this.webhookUrl = webhookUrl;
        }
    }

    private final Notifications notifications = new Notifications();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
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

    public int getWorkerThreads() {
        return workerThreads;
    }

    public void setWorkerThreads(int workerThreads) {
        this.workerThreads = workerThreads;
    }

    public K8s getK8s() {
        return k8s;
    }

    public Notifications getNotifications() {
        return notifications;
    }
}
