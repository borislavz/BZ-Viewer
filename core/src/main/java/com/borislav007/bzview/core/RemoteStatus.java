package com.borislav007.bzview.core;

/**
 * Whether the camera phone can currently be reached from outside the home network, as the
 * camera reports it in its status text ({@code remoteState=} line; older cameras only send a
 * {@code remote=} line while Tailscale is up).
 */
public enum RemoteStatus {
    /** The camera has no remote access set up, or the status is not known yet. */
    NONE,
    /** The camera has a Tailscale address: viewers away from home can connect. */
    READY,
    /** Tailscale dropped; the camera is trying to reconnect it by itself. */
    DOWN,
    /** Tailscale is still down and a person has to open it on the camera phone. */
    ASSIST;

    public static final String KEY = "remoteState=";

    public static RemoteStatus parse(String statusText) {
        if (statusText == null) {
            return NONE;
        }
        boolean hasRemoteAddress = false;
        for (String line : statusText.split("\n")) {
            String t = line.trim();
            if (t.startsWith(KEY)) {
                switch (t.substring(KEY.length())) {
                    case "ready":
                        return READY;
                    case "down":
                        return DOWN;
                    case "assist":
                        return ASSIST;
                    default:
                        return NONE;
                }
            }
            if (t.startsWith("remote=")) {
                hasRemoteAddress = true;
            }
        }
        return hasRemoteAddress ? READY : NONE;
    }

    /** Value the camera writes after {@link #KEY}. */
    public String wireName() {
        switch (this) {
            case READY:
                return "ready";
            case DOWN:
                return "down";
            case ASSIST:
                return "assist";
            default:
                return "none";
        }
    }
}
