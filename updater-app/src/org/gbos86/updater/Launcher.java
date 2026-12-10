package org.gbos86.updater;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Resources;

/**
 * Controls the app drawer alias (.LauncherEntry) and checks whether Android Settings can open MainActivity
 * either via stock android.settings.SYSTEM_UPDATE_SETTINGS (when staged in /system_ext/app) or via the legacy
 * additional_system_update_settings overlay. Refuses to hide if Settings has no path to MainActivity.
 */
final class Launcher {
    private Launcher() {}

    static final String SETTINGS = "com.android.settings";

    static ComponentName alias(Context c) { return new ComponentName(c, "org.gbos86.updater.LauncherEntry"); }

    static boolean hidden(Context c) {
        int s = c.getPackageManager().getComponentEnabledSetting(alias(c));
        if (s == PackageManager.COMPONENT_ENABLED_STATE_DISABLED) return true;
        if (s == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return false;
        // Manifest sets android:enabled="false" by default on .LauncherEntry.
        try {
            return !c.getPackageManager().getActivityInfo(alias(c), PackageManager.MATCH_DISABLED_COMPONENTS).enabled;
        } catch (Exception e) {
            return true;
        }
    }

    /** True when Android Settings can launch this updater cleanly (stock SYSTEM_UPDATE_SETTINGS or legacy overlay). */
    static boolean settingsEntry(Context c) {
        try {
            Intent intent = new Intent("android.settings.SYSTEM_UPDATE_SETTINGS");
            ResolveInfo ri = c.getPackageManager().resolveActivity(intent, PackageManager.MATCH_SYSTEM_ONLY);
            if (ri != null && ri.activityInfo != null && c.getPackageName().equals(ri.activityInfo.packageName)) {
                return true;
            }
        } catch (Exception ignored) {}
        try {
            Resources r = c.getPackageManager().getResourcesForApplication(SETTINGS);
            int on = r.getIdentifier("config_additional_system_update_setting_enable", "bool", SETTINGS);
            int pkg = r.getIdentifier("additional_system_update", "string", SETTINGS);
            int cls = r.getIdentifier("additional_system_update_menu", "string", SETTINGS);
            return on != 0 && pkg != 0 && cls != 0 && r.getBoolean(on) && c.getPackageName().equals(r.getString(pkg))
                    && MainActivity.class.getName().equals(r.getString(cls));
        } catch (Exception e) {
            return false;
        }
    }

    /** Hides or shows the icon. Refuses to hide while Settings has no entry. Returns a message for the user. */
    static String setHidden(Context c, boolean hide) {
        if (hide && !settingsEntry(c)) return "Not hidden: Settings has no path to System update yet, so the app would be unreachable.";
        c.getPackageManager().setComponentEnabledSetting(alias(c),
                hide ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED : PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP);
        String extra = "";
        try {
            Root.Result r = Root.call(c, "launcher", Root.extra("hide", hide ? "1" : "0"), null);
            if (!r.ok) extra = " (the app list may show an \"App info\" placeholder: " + r.body.trim() + ")";
        } catch (Exception e) {
            extra = " (the app list may show an \"App info\" placeholder: " + e.getMessage() + ")";
        }
        return (hide ? "Hidden from the app list. Open it from Settings > System > Software update > System update."
                : "Shown in the app list again.") + extra;
    }

    /** At boot: keep .LauncherEntry hidden when Settings reaches MainActivity; unhide only as a fallback if Settings cannot reach it. */
    static void ensureReachable(Context c) {
        if (hidden(c) && !settingsEntry(c)) {
            c.getPackageManager().setComponentEnabledSetting(alias(c), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP);
        } else if (!hidden(c) && settingsEntry(c)) {
            c.getPackageManager().setComponentEnabledSetting(alias(c), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
        }
    }
}
