package org.telegram.veingram.storage;

import android.content.Context;
import android.content.SharedPreferences;

/** Veingram's own settings, kept apart from Telegram's `mainconfig`. */
public final class VeingramPrefs {

    private static final String FILE = "veingram_main";
    private static final String KEY_DEVELOPER_MODE = "developer_mode";

    private final SharedPreferences prefs;

    public VeingramPrefs(Context context) {
        prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public boolean isDeveloperModeEnabled() {
        return prefs.getBoolean(KEY_DEVELOPER_MODE, false);
    }

    public void setDeveloperModeEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_DEVELOPER_MODE, enabled).apply();
    }
}
