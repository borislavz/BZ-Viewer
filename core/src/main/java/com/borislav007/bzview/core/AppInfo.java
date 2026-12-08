package com.borislav007.bzview.core;

import android.content.Context;
import android.content.pm.PackageManager;

public final class AppInfo {

    private AppInfo() {
    }

    /** The last part of a version name, for example "16" for "1.0.16". */
    public static String minorVersion(String versionName) {
        if (versionName == null) {
            return "";
        }
        return versionName.substring(versionName.lastIndexOf('.') + 1);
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
