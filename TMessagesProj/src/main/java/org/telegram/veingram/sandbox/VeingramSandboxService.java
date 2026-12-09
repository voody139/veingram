package org.telegram.veingram.sandbox;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;

import org.telegram.veingram.engine.ipc.Frame;
import org.telegram.veingram.engine.ipc.FrameChunks;
import org.telegram.veingram.engine.ipc.SandboxServer;
import org.telegram.veingram.engine.ipc.Transport;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * The process a plugin's JavaScript runs in: android:isolatedProcess, so it runs under its own throwaway uid with no
 * permissions (no network), no access to the app's files, accounts or settings, and none of the client started (see
 * ApplicationLoader). It holds one QuickJS runtime (SandboxServer) for one plugin; whatever the plugin asks of the app
 * goes back as a frame, and the app checks it.
 *
 * Android 10 and newer: one declared service, a process per plugin (Context#bindIsolatedService with an instance
 * name). Android 6 to 9: no instance names, so the Slot services below, each its own process; at most SLOT_COUNT
 * plugins run at once there.
 *
 * What isolatedProcess does not give: it is not a seccomp filter (unlike the widget engine's), so native code that
 * escaped QuickJS could still make any system call the isolated uid may, and before Android 10 an isolated process can
 * still read world-readable paths. The plugin runtime itself has no file, network or OS API at all; this process is the
 * second wall, not the only one.
 */
public class VeingramSandboxService extends Service {

    private static final String TAG = "VeingramSandbox";
    static final String PROCESS_MARK = ":vgsandbox";
    public static final int SLOT_COUNT = 4;

    public static final class Slot0 extends VeingramSandboxService {
    }

    public static final class Slot1 extends VeingramSandboxService {
    }

    public static final class Slot2 extends VeingramSandboxService {
    }

    public static final class Slot3 extends VeingramSandboxService {
    }

    private static final Object LOCK = new Object();
    private static boolean connected;
    private static volatile Transport.Listener listener;
    private static final FrameChunks.Assembler incoming = new FrameChunks.Assembler();
    private static volatile String processName;

    /** True in a sandbox process, where the client must not start (ApplicationLoader). */
    public static boolean isSandboxProcess() {
        String name = processName;
        if (name == null) {
            try (InputStream input = new FileInputStream("/proc/self/cmdline")) {
                byte[] buffer = new byte[256];
                int length = input.read(buffer);
                int end = 0;
                while (end < Math.max(0, length) && buffer[end] != 0) {
                    end++;
                }
                name = new String(buffer, 0, end, StandardCharsets.UTF_8);
            } catch (Exception error) {
                name = "";
            }
            processName = name;
        }
        return name.contains(PROCESS_MARK);
    }

    private int appUid() {
        return getApplicationInfo().uid;
    }

    private final IVeingramSandbox.Stub binder = new IVeingramSandbox.Stub() {
        @Override
        public void connect(IVeingramHost host) {
            if (Binder.getCallingUid() != appUid() || host == null) {
                return;
            }
            synchronized (LOCK) {
                if (connected) {
                    exitNow(); // one app connection per process, ever
                    return;
                }
                connected = true;
            }
            try {
                host.asBinder().linkToDeath(VeingramSandboxService::exitNow, 0);
            } catch (RemoteException e) {
                exitNow();
                return;
            }
            HostTransport transport = new HostTransport(host);
            try {
                new SandboxServer(transport, VeingramSandboxService::exitNow).start();
            } catch (IOException | RuntimeException e) {
                Log.e(TAG, "start", e);
                exitNow();
            }
        }

        @Override
        public void frame(byte[] data) {
            if (Binder.getCallingUid() != appUid() || data == null) {
                return;
            }
            Transport.Listener l = listener;
            if (l == null) {
                return;
            }
            byte[] whole;
            try {
                whole = incoming.add(data); // one-way calls to this binder come one at a time
            } catch (IOException e) {
                exitNow();
                return;
            }
            if (whole != null) {
                l.onFrame(whole);
            }
        }

        @Override
        public void kill() {
            if (Binder.getCallingUid() == appUid()) {
                exitNow();
            }
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        if (Build.VERSION.SDK_INT >= 28 && !android.os.Process.isIsolated()) {
            // Declared isolated in the manifest; a build that dropped the attribute does not get a runtime.
            Log.e(TAG, "not an isolated process: refusing to run plugins here");
            return null;
        }
        return binder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        exitNow(); // the app let go: nothing of the plugin outlives its session
        return false;
    }

    static void exitNow() {
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    /** Frames to the app through its IVeingramHost. */
    private static final class HostTransport implements Transport {
        private final IVeingramHost host;

        HostTransport(IVeingramHost host) {
            this.host = host;
        }

        @Override
        public void setListener(Listener l) {
            listener = l;
        }

        @Override
        public synchronized void send(byte[] frame) throws IOException {
            if (frame.length > Frame.MAX_FRAME_BYTES) {
                throw new IOException("message too large (limit " + Frame.MAX_FRAME_BYTES + " bytes)");
            }
            try {
                for (byte[] piece : FrameChunks.split(frame)) {
                    host.frame(piece);
                }
            } catch (RemoteException e) {
                throw new IOException("the app is gone", e);
            }
        }

        @Override
        public void kill() {
            exitNow();
        }

        @Override
        public boolean isOpen() {
            return host.asBinder().isBinderAlive();
        }
    }
}
