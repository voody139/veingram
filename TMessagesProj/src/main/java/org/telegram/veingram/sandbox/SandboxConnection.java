package org.telegram.veingram.sandbox;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.IBinder;
import android.os.RemoteException;

import org.telegram.veingram.engine.ipc.Frame;
import org.telegram.veingram.engine.ipc.FrameChunks;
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
    /** Set before binding: a callback may come before bindService returns (Android 10+, on `callbacks`). */
    private volatile boolean bindCalled;
    private final FrameChunks.Assembler incoming = new FrameChunks.Assembler();

    private final IVeingramHost.Stub host = new IVeingramHost.Stub() {
        @Override
        public void frame(byte[] data) {
            Listener l = listener;
            if (l == null || ended.get()) {
                return;
            }
            byte[] whole;
            try {
                whole = incoming.add(data); // one-way calls to this binder come one at a time
            } catch (IOException e) {
                kill(); // a sandbox that sends malformed pieces is not talked to any more
                return;
            }
            if (whole != null) {
                l.onFrame(whole);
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
        boolean bound;
        bindCalled = true;
        try {
            if (Build.VERSION.SDK_INT >= 29 && instanceName != null) {
                bound = context.bindIsolatedService(intent, flags, instanceName, callbacks, this);
            } else {
                bound = context.bindService(intent, this, flags);
            }
        } catch (RuntimeException e) {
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
        if (ended.get()) {
            return; // came after a timeout or a kill: the binding is already released
        }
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
    public synchronized void send(byte[] frame) throws IOException {
        if (frame.length > Frame.MAX_FRAME_BYTES) {
            throw new IOException("message too large (limit " + Frame.MAX_FRAME_BYTES + " bytes)");
        }
        IVeingramSandbox s = sandbox;
        if (s == null || ended.get()) {
            throw new IOException("connection closed");
        }
        try {
            for (byte[] piece : FrameChunks.split(frame)) {
                s.frame(piece);
            }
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
        try {
            IVeingramSandbox s = sandbox;
            if (s != null) {
                try {
                    s.asBinder().unlinkToDeath(this, 0);
                } catch (RuntimeException alreadyUnlinked) {
                    // NoSuchElementException from inside binderDied on some versions: nothing left to unlink
                }
            }
            if (bindCalled) {
                try {
                    context.unbindService(this); // the system takes down an isolated process nobody binds
                } catch (RuntimeException notBound) {
                    // the system dropped the binding first, or bindService refused it
                }
            }
        } finally {
            ready.countDown();
            onReleased.run();
            Listener l = listener;
            if (l != null) {
                l.onClosed(reason);
            }
        }
    }
}
