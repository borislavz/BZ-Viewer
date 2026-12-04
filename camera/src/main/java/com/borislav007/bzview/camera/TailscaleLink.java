package com.borislav007.bzview.camera;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

import androidx.annotation.Nullable;

/** Talks to the Tailscale Android app: is it installed, open it, ask it to connect. */
final class TailscaleLink {

    static final String PACKAGE = "com.tailscale.ipn";
    private static final String CONNECT_ACTION = "com.tailscale.ipn.CONNECT_VPN";
    private static final String RECEIVER = "com.tailscale.ipn.IPNReceiver";

    private TailscaleLink() {
    }

    static boolean isInstalled(Context context) {
        try {
            context.getPackageManager().getPackageInfo(PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /** Intent that opens the Tailscale app, or null when it is not installed. */
    @Nullable
    static Intent launchIntent(Context context) {
        return context.getPackageManager().getLaunchIntentForPackage(PACKAGE);
    }

    /**
     * Intent for Tailscale's own "connect" broadcast. Tailscale documents it for automation
     * apps; it can be ignored when Tailscale is battery-restricted or was force-stopped.
     */
    static Intent connectIntent() {
        return new Intent(CONNECT_ACTION).setComponent(new ComponentName(PACKAGE, RECEIVER));
    }

    static void requestConnect(Context context) {
        try {
            context.sendBroadcast(connectIntent());
        } catch (RuntimeException ignored) {
            // Tailscale missing or refusing; the alert notification tells the user what to do.
        }
    }
}
