package com.homelab.app.agent;

/** État de la mise à jour d'un agent (supervision). */
public enum MajEtat { AUCUNE, DEMANDEE, TELECHARGEMENT, INSTALLATION, VERIFICATION, REUSSIE, ECHEC }
