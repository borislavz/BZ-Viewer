package com.borislav007.bzview.camera;

/**
 * Decides when remote access (Tailscale) counts as lost, and when to ask Tailscale to
 * reconnect. Call {@link #check} on a fixed tick; it holds no Android types so it can be tested.
 */
final class RemoteWatch {

    /** Consecutive ticks without a VPN address before it counts as lost (rides out Wi-Fi changes). */
    static final int GRACE_TICKS = 2;
    static final int MAX_ATTEMPTS = 6;
    static final long RETRY_INTERVAL_MS = 5 * 60 * 1000L;
    /**
     * Ticks of being down (after the first reconnect request) before a person is asked to help.
     * With a 30 s tick this is about two minutes: long enough for Tailscale to answer the request.
     */
    static final int ASSIST_TICKS = GRACE_TICKS + 4;

    /** What the caller should do after a check. */
    static final class Result {
        /** The lost/restored or assistance-needed state flipped: refresh notifications and the screen. */
        final boolean changed;
        /** Send Tailscale a connect request now. */
        final boolean reconnect;

        Result(boolean changed, boolean reconnect) {
            this.changed = changed;
            this.reconnect = reconnect;
        }
    }

    private static final Result NOTHING = new Result(false, false);

    private boolean lost;
    private int downTicks;
    private int attempts;
    private long lastAttemptMs;

    boolean isLost() {
        return lost;
    }

    /** Tailscale is still down although it was asked to reconnect: a person must open it. */
    boolean needsAssist() {
        return lost && attempts >= 1 && downTicks >= ASSIST_TICKS;
    }

    void reset() {
        lost = false;
        downTicks = 0;
        attempts = 0;
    }

    /**
     * @param up    this phone currently has a Tailscale address
     * @param armed Tailscale is installed and has worked on this phone before, so a drop matters
     */
    Result check(boolean up, boolean armed, long nowMs) {
        if (up) {
            boolean wasLost = lost;
            reset();
            return wasLost ? new Result(true, false) : NOTHING;
        }
        if (!armed) {
            reset();
            return NOTHING;
        }
        boolean assistBefore = needsAssist();
        downTicks++;
        if (downTicks < GRACE_TICKS) {
            return NOTHING;
        }
        boolean changed = !lost;
        lost = true;
        boolean reconnect = attempts < MAX_ATTEMPTS
                && (attempts == 0 || nowMs - lastAttemptMs >= RETRY_INTERVAL_MS);
        if (reconnect) {
            attempts++;
            lastAttemptMs = nowMs;
        }
        changed |= needsAssist() != assistBefore;
        return changed || reconnect ? new Result(changed, reconnect) : NOTHING;
    }
}
