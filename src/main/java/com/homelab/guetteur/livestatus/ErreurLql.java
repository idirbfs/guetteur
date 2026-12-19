package com.homelab.guetteur.livestatus;

public class ErreurLql extends RuntimeException {

    private final int code;

    public ErreurLql(int code, String message) {
        super(message);
        this.code = code;
    }

    public ErreurLql(int code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public int code() {
        return code;
    }
}
