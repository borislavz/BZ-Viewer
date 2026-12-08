package com.borislav007.bzview.core;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

/** Talks to the Tailscale Android app: is it installed, is it connected, open it, ask it to connect. */
public final class TailscaleLink {

    public static final String PACKAGE = "com.tailscale.ipn";
    private static final String CONNECT_ACTION = "com.tailscale.ipn.CONNECT_VPN";
    private static final String RECEIVER = "com.tailscale.ipn.IPNReceiver";

    private TailscaleLink() {
    }

    public static boolean isInstalled(Context context) {
        try {
            context.getPackageManager().getPackageInfo(PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /** True while this phone holds a Tailscale (100.64.0.0/10) address on a VPN interface. */
    public static boolean isRunning() {
        return NetUtil.vpnIpv4() != null;
    }

    /** Intent that opens the Tailscale app, or null when it is not installed. */
    public static Intent launchIntent(Context context) {
        return context.getPackageManager().getLaunchIntentForPackage(PACKAGE);
    }

    /**
     * Intent for Tailscale's own "connect" broadcast. Tailscale documents it for automation
     * apps; it can be ignored when Tailscale is battery-restricted or was force-stopped.
     */
    public static Intent connectIntent() {
        return new Intent(CONNECT_ACTION).setComponent(new ComponentName(PACKAGE, RECEIVER));
    }

    public static void requestConnect(Context context) {
        try {
            context.sendBroadcast(connectIntent());
        } catch (RuntimeException ignored) {
            // Tailscale missing or refusing; the caller tells the user what to do.
        }
    }

    /**
     * Called when an app starts: when Tailscale is installed but not connected, asks it to
     * connect. Returns true when Tailscale is already up, false when a request was sent or
     * Tailscale is not installed.
     */
    public static boolean ensureUp(Context context) {
        if (isRunning()) {
            return true;
        }
        if (isInstalled(context)) {
            requestConnect(context);
        }
        return false;
    }
}
