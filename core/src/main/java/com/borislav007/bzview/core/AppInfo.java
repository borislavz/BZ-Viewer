package com.borislav007.bzview.core;

import android.content.Context;
import android.content.pm.PackageManager;

public final class AppInfo {

    private AppInfo() {
    }

    /** The versionName of the calling app, or an empty string when unknown. */
    public static String versionName(Context context) {
        try {
            String name = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
            return name == null ? "" : name;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }
}
