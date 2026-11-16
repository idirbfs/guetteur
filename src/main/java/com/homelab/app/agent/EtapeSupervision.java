package com.homelab.app.agent;

/** Étape rapportée par le superviseur d'un agent. */
public enum EtapeSupervision {
    TELECHARGEMENT, INSTALLATION, VERIFICATION, ECHEC, SERVICE_ARRETE, SERVICE_DEMARRE, DESINSTALLATION
}
