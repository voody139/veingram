package org.telegram.veingram.sandbox;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.IBinder;
import android.os.RemoteException;

import org.telegram.veingram.engine.ipc.Frame;
import org.telegram.veingram.engine.ipc.Transport;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The app's binding to one sandbox process, as a Transport for RemoteRuntime. The end of the binding, however it comes
 * (the process died, was killed, the binding was refused), is reported once through Listener#onClosed, and the binding
 * is released, which lets the system take the isolated process down.
 */
final class SandboxConnection implements Transport, ServiceConnection, IBinder.DeathRecipient {

    private final Context context;
    private final String instanceName;
    private final Executor callbacks;
    private final Runnable onReleased;
    private final CountDownLatch ready = new CountDownLatch(1);
    private final AtomicBoolean ended = new AtomicBoolean();
    private volatile IVeingramSandbox sandbox;
    private volatile Listener listener;
    private volatile String endReason;
    private boolean bound;

    private final IVeingramHost.Stub host = new IVeingramHost.Stub() {
        @Override
        public void frame(byte[] data) {
            Listener l = listener;
            if (l != null && data != null && !ended.get()) {
                l.onFrame(data);
            }
        }
    };

    /** @param instanceName Android 10+: the isolated instance (a process of its own); null to bind the service plainly. */
    SandboxConnection(Context context, String instanceName, Executor callbacks, Runnable onReleased) {
        this.context = context;
        this.instanceName = instanceName;
        this.callbacks = callbacks;
        this.onReleased = onReleased;
    }

    /** Binds and waits for the sandbox. Never on the UI thread (bindService's callbacks come there before Android 10). */
    void bind(Intent intent, long timeoutMs) throws Exception {
        int flags = Context.BIND_AUTO_CREATE;
        try {
            if (Build.VERSION.SDK_INT >= 29 && instanceName != null) {
                bound = context.bindIsolatedService(intent, flags, instanceName, callbacks, this);
            } else {
                bound = context.bindService(intent, this, flags);
            }
        } catch (RuntimeException e) {
            bound = false;
            end("bind failed: " + e);
            throw new Exception("the plugin sandbox could not be started: " + e.getMessage());
        }
        if (!bound) {
            end("bind refused");
            throw new Exception("the plugin sandbox service is unavailable");
        }
        if (!ready.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            kill();
            throw new Exception("the plugin sandbox did not start within " + timeoutMs + " ms");
        }
        if (sandbox == null) {
            throw new Exception("the plugin sandbox ended while starting: " + endReason);
        }
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder binder) {
        try {
            binder.linkToDeath(this, 0);
        } catch (RemoteException e) {
            end("died while connecting");
            return;
        }
        sandbox = IVeingramSandbox.Stub.asInterface(binder);
        ready.countDown();
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        end("the sandbox process died");
    }

    @Override
    public void onBindingDied(ComponentName name) {
        end("the sandbox binding died");
    }

    @Override
    public void onNullBinding(ComponentName name) {
        end("the sandbox refused the binding (not an isolated process?)");
    }

    @Override
    public void binderDied() {
        end("the sandbox process died");
    }

    // ---- Transport ----

    @Override
    public void setListener(Listener l) {
        boolean first = listener == null;
        listener = l;
        IVeingramSandbox s = sandbox;
        if (first && s != null) {
            try {
                s.connect(host);
            } catch (RemoteException e) {
                end("the sandbox process died");
            }
        }
    }

    @Override
    public void send(byte[] frame) throws IOException {
        if (frame.length > Frame.MAX_FRAME_BYTES) {
            throw new IOException("message too large (limit " + Frame.MAX_FRAME_BYTES + " bytes)");
        }
        IVeingramSandbox s = sandbox;
        if (s == null || ended.get()) {
            throw new IOException("connection closed");
        }
        try {
            s.frame(frame);
        } catch (RemoteException e) {
            end("the sandbox process died");
            throw new IOException("the sandbox process died", e);
        }
    }

    @Override
    public void kill() {
        IVeingramSandbox s = sandbox;
        if (s != null && !ended.get()) {
            try {
                s.kill(); // one-way: ends the process at once even while its script thread is stuck
            } catch (RemoteException ignored) {
                // already gone; end() below releases the binding either way
            }
        }
        end("killed by the app");
    }

    @Override
    public boolean isOpen() {
        IVeingramSandbox s = sandbox;
        return s != null && !ended.get() && s.asBinder().isBinderAlive();
    }

    private void end(String reason) {
        if (!ended.compareAndSet(false, true)) {
            return;
        }
        endReason = reason;
        IVeingramSandbox s = sandbox;
        if (s != null) {
            s.asBinder().unlinkToDeath(this, 0);
        }
        if (bound) {
            try {
                context.unbindService(this); // the system takes down an isolated process nobody binds
            } catch (RuntimeException ignored) {
                // not bound any more (the system dropped the binding first)
            }
        }
        ready.countDown();
        onReleased.run();
        Listener l = listener;
        if (l != null) {
            l.onClosed(reason);
        }
    }
}
