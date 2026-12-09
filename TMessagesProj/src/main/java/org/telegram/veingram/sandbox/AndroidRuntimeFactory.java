package org.telegram.veingram.sandbox;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Looper;

import org.telegram.veingram.engine.ipc.RemoteRuntime;
import org.telegram.veingram.engine.runtime.JsRuntime;
import org.telegram.veingram.engine.runtime.NativeRuntime;
import org.telegram.veingram.engine.runtime.RuntimeFactory;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Each plugin session's runtime in a sandbox process of its own (VeingramSandboxService). */
public final class AndroidRuntimeFactory implements RuntimeFactory {

    private static final long BIND_TIMEOUT_MS = 10_000;
    /** Android 10+: how many sandbox processes may run at once. */
    public static final int MAX_PROCESSES = 16;

    private static final Class<?>[] SLOTS = {
            VeingramSandboxService.Slot0.class, VeingramSandboxService.Slot1.class,
            VeingramSandboxService.Slot2.class, VeingramSandboxService.Slot3.class};

    private final Context context;
    private final ExecutorService callbacks = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "veingram-sandbox-binder");
        t.setDaemon(true);
        return t;
    });
    private final boolean[] slotTaken = new boolean[SLOTS.length];
    private int running;
    private long nextInstance;

    public AndroidRuntimeFactory(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public JsRuntime create(String pluginId, long memoryLimitBytes, long stackLimitBytes, NativeRuntime.Host host)
            throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("a plugin sandbox is never started on the UI thread");
        }
        Exception last = null;
        // One retry: before Android 10 a slot's previous process may still be going down when it is bound again.
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return start(memoryLimitBytes, stackLimitBytes, host);
            } catch (Exception e) {
                last = e;
                Thread.sleep(300);
            }
        }
        throw last;
    }

    private JsRuntime start(long memoryLimitBytes, long stackLimitBytes, NativeRuntime.Host host) throws Exception {
        final int slot;
        final String instance;
        final Intent intent;
        synchronized (this) {
            if (Build.VERSION.SDK_INT >= 29) {
                if (running >= MAX_PROCESSES) {
                    throw new Exception("too many plugins are running (" + MAX_PROCESSES + ")");
                }
                slot = -1;
                instance = "vg" + (++nextInstance);
                intent = new Intent(context, VeingramSandboxService.class);
            } else {
                int free = -1;
                for (int i = 0; i < slotTaken.length; i++) {
                    if (!slotTaken[i]) {
                        free = i;
                        break;
                    }
                }
                if (free < 0) {
                    throw new Exception("all " + SLOTS.length + " plugin sandboxes are in use (Android 9 and older)");
                }
                slotTaken[free] = true;
                slot = free;
                instance = null;
                intent = new Intent(context, SLOTS[free]);
            }
            running++;
        }
        SandboxConnection connection = new SandboxConnection(context, instance, callbacks, () -> release(slot));
        connection.bind(intent, BIND_TIMEOUT_MS);
        RemoteRuntime remote = new RemoteRuntime(connection, host, new RemoteRuntime.Limits());
        String error = remote.create(memoryLimitBytes, stackLimitBytes);
        if (error != null) {
            remote.close();
            throw new Exception(error);
        }
        return remote;
    }

    private synchronized void release(int slot) {
        if (slot >= 0) {
            slotTaken[slot] = false;
        }
        running--;
    }
}
