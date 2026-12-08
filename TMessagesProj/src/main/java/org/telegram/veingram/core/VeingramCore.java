package org.telegram.veingram.core;

import android.content.Context;

import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;
import org.telegram.veingram.hooks.HookEvent;
import org.telegram.veingram.hooks.HookRegistry;
import org.telegram.veingram.hooks.HookType;
import org.telegram.veingram.hooks.VeingramEventBridge;
import org.telegram.veingram.storage.VeingramPrefs;

import java.util.Collections;

/** Entry point of the Veingram layer: the client calls these few methods, everything else lives under `veingram`. */
public final class VeingramCore {

    /** Built-in code registers under this owner; plugins get their own ids and only the permissions they were granted. */
    public static final String BUILTIN_OWNER = "veingram.builtin";

    public static final int API_VERSION = 1;

    private static volatile boolean inited;
    private static VeingramPrefs prefs;
    private static HookRegistry hooks;

    private VeingramCore() {
    }

    /** From ApplicationLoader.postInitApplication, once, in the main process. */
    public static synchronized void init(Context context) {
        if (inited) {
            return;
        }
        prefs = new VeingramPrefs(context);
        HookRegistry registry = new HookRegistry(
                // Nothing but the built-in code holds permissions until the plugin runtime grants them per plugin.
                (ownerId, permission) -> BUILTIN_OWNER.equals(ownerId));
        registry.setLog(new HookRegistry.Log() {
            @Override
            public void d(String message) {
                FileLog.d("veingram: " + message);
            }

            @Override
            public void e(String message, Throwable error) {
                FileLog.e("veingram: " + message, error);
            }
        });
        hooks = registry;
        VeingramEventBridge.attach(registry);
        inited = true;
        fire(HookType.APPLICATION_START);
    }

    public static HookRegistry hooks() {
        return hooks;
    }

    /** Whether one of the signed-in accounts is the developer's. */
    public static boolean isDeveloperModeAllowed() {
        long[] ids = new long[UserConfig.MAX_ACCOUNT_COUNT];
        for (int a = 0; a < ids.length; a++) {
            UserConfig config = UserConfig.getInstance(a);
            ids[a] = config != null && config.isClientActivated() ? config.getClientUserId() : 0;
        }
        return VeingramAccess.anyDeveloper(ids);
    }

    public static boolean isDeveloperModeEnabled() {
        return inited && prefs.isDeveloperModeEnabled() && isDeveloperModeAllowed();
    }

    /** @return false, and nothing changes, when the signed-in accounts are not the developer's. */
    public static boolean setDeveloperModeEnabled(boolean enabled) {
        if (!inited || (enabled && !isDeveloperModeAllowed())) {
            return false;
        }
        prefs.setDeveloperModeEnabled(enabled);
        return true;
    }

    public static void onResume() {
        fire(HookType.APPLICATION_RESUME);
    }

    public static void onPause() {
        fire(HookType.APPLICATION_PAUSE);
    }

    public static void onDestroy() {
        fire(HookType.APPLICATION_SHUTDOWN);
    }

    private static void fire(HookType type) {
        HookRegistry registry = hooks;
        if (registry != null && registry.hasHandlers(type)) {
            registry.dispatch(new HookEvent(type, Collections.emptyMap()));
        }
    }
}
