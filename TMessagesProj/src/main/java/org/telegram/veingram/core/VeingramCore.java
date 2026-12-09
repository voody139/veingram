package org.telegram.veingram.core;

import android.content.Context;

import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;
import org.telegram.veingram.engine.PermissionTable;
import org.telegram.veingram.engine.PluginEngine;
import org.telegram.veingram.engine.PluginInstaller;
import org.telegram.veingram.engine.UiRegistry;
import org.telegram.veingram.hooks.HookEvent;
import org.telegram.veingram.hooks.HookKind;
import org.telegram.veingram.hooks.HookRegistry;
import org.telegram.veingram.hooks.HookType;
import org.telegram.veingram.hooks.VeingramEventBridge;
import org.telegram.veingram.sandbox.AndroidRuntimeFactory;
import org.telegram.veingram.storage.VeingramPrefs;

import java.io.File;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Entry point of the Veingram layer: the client calls these few methods, everything else lives under `veingram`.
 *
 * Nothing here may break the client: the engine starts on its own thread after the client's start, any failure of it
 * leaves the engine off (engineError says why) and the client runs as without plugins. With the Plugin Engine switch
 * off, no plugin runs and no sandbox process is started at all.
 */
public final class VeingramCore {

    /** Built-in code registers under this owner; plugins get their own ids and only the permissions they were granted. */
    public static final String BUILTIN_OWNER = "veingram:builtin";

    /** The newest plugin API this client implements. */
    public static final int API_VERSION = 1;
    /** Veingram's own version, against which manifests' min_version is checked. */
    public static final String VERSION = "1.0.0";

    private static volatile boolean inited;
    private static VeingramPrefs prefs;
    private static HookRegistry hooks;
    private static final PermissionTable permissions = new PermissionTable(BUILTIN_OWNER);
    private static final UiRegistry ui = new UiRegistry();
    private static final PluginInstaller.Policy policy = new PluginInstaller.Policy();
    private static volatile PluginEngine engine;
    private static volatile String engineError;

    /** Plugin engine work (install, enable, sandbox start): blocking, never on the UI thread. */
    private static final ExecutorService engineThread = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "veingram-engine");
        t.setDaemon(true);
        return t;
    });
    /**
     * Observer hooks run here, in order, off the UI thread. The queue is bounded: when handlers fall this far behind,
     * further events are dropped (and counted) rather than held in memory without limit.
     */
    private static final int HOOK_QUEUE = 1000;
    private static final java.util.concurrent.atomic.AtomicLong droppedEvents = new java.util.concurrent.atomic.AtomicLong();
    private static final ExecutorService hookThread = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0,
            java.util.concurrent.TimeUnit.MILLISECONDS, new java.util.concurrent.ArrayBlockingQueue<>(HOOK_QUEUE), r -> {
        Thread t = new Thread(r, "veingram-hooks");
        t.setDaemon(true);
        return t;
    }, (task, executor) -> droppedEvents.incrementAndGet());

    private VeingramCore() {
    }

    /** From ApplicationLoader.postInitApplication, once, in the main process. */
    public static synchronized void init(Context context) {
        if (inited) {
            return;
        }
        try {
            prefs = new VeingramPrefs(context);
            HookRegistry registry = new HookRegistry(permissions);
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
            VeingramEventBridge.attach(registry, hookThread);
            inited = true;
        } catch (Throwable error) {
            // The layer did not come up; the client goes on without it.
            FileLog.e("veingram: init failed", error);
            engineError = "init: " + error;
            return;
        }
        if (prefs.isPluginEngineEnabled()) {
            Context app = context.getApplicationContext();
            engineThread.execute(() -> startEngine(app));
        }
        fire(HookType.APPLICATION_START);
    }

    private static void startEngine(Context context) {
        try {
            policy.minApiVersion = 1;
            policy.maxApiVersion = API_VERSION;
            policy.hostVersion = VERSION;
            policy.allowUnsigned = isDeveloperModeEnabled();
            // The trust store is empty until the project's signing key is set up: only Developer Mode installs then.
            PluginEngine created = new PluginEngine(new File(context.getFilesDir(), "veingram"), policy, permissions,
                    hooks, ui, new AndroidRuntimeFactory(context), API_VERSION);
            created.start();
            engine = created;
        } catch (Throwable error) {
            FileLog.e("veingram: the plugin engine did not start", error);
            engineError = String.valueOf(error);
            engine = null;
        }
    }

    public static HookRegistry hooks() {
        return hooks;
    }

    public static UiRegistry ui() {
        return ui;
    }

    /** Null while the engine is off, starting or failed (engineError then says why it failed). */
    public static PluginEngine engine() {
        return engine;
    }

    /** Observer events dropped because the hook queue was full. */
    public static long droppedEvents() {
        return droppedEvents.get();
    }

    public static String engineError() {
        return engineError;
    }

    /** Runs engine work on the engine's thread. */
    public static void onEngineThread(Runnable work) {
        engineThread.execute(work);
    }

    public static boolean isPluginEngineEnabled() {
        return inited && prefs.isPluginEngineEnabled();
    }

    /** Off: every plugin is stopped and the sandboxes released at once; their enabled state is kept for when it is on. */
    public static void setPluginEngineEnabled(Context context, boolean enabled) {
        if (!inited) {
            return;
        }
        prefs.setPluginEngineEnabled(enabled);
        Context app = context.getApplicationContext();
        engineThread.execute(() -> {
            PluginEngine current = engine;
            if (!enabled && current != null) {
                current.stopAll();
                engine = null;
            } else if (enabled && current == null) {
                engineError = null;
                startEngine(app);
            }
        });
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
        policy.allowUnsigned = enabled; // installs from now on; installed plugins stay as they are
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

    /** Observer events go to the hook thread: the caller (the UI thread here) never waits for a handler. */
    private static void fire(HookType type) {
        HookRegistry registry = hooks;
        if (registry == null || !registry.hasHandlers(type)) {
            return;
        }
        HookEvent event = new HookEvent(type, Collections.emptyMap());
        if (type.kind == HookKind.OBSERVER) {
            registry.dispatchAsync(event, hookThread);
        } else {
            registry.dispatch(event);
        }
    }
}
