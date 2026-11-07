package com.homelab.app.domain;

public enum RunStatus {
    WAITING,
    PENDING,
    RUNNING,
    DONE_OK,
    DONE_KO,
    ABORTED,
    HELD,
    SKIPPED
}
