package com.homelab.app.domain;

public enum ScheduleType {
    CRON,
    CYCLIC,
    MANUAL,
    /** Appel HTTP externe authentifié par jeton ({@code POST /hooks/{id}}) : jamais planifié par le tick. */
    WEBHOOK
}
