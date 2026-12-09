package org.telegram.veingram.engine.ipc;

import org.telegram.veingram.engine.runtime.NativeRuntime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The sandbox process's end of the connection: owns the one QuickJS runtime of this process and runs the app's
 * commands on a worker thread. Script host calls go back to the app as HOST_CALL frames; the sandbox itself holds no
 * plugin data, no credentials and no permissions, and can do nothing but run the script and ask.
 *
 * It trusts the app's frames no more than it has to: a frame it cannot decode ends the process.
 */
public final class SandboxServer implements Transport.Listener {

    /** How long a script's host call waits for the app. */
    private static final int HOST_WAIT_MS = 10_000;

    private final Transport transport;
    private final Runnable exit;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "veingram-js");
        t.setDaemon(true);
        return t;
    });
    private final LinkedBlockingQueue<Frame> hostReplies = new LinkedBlockingQueue<>();
    private volatile NativeRuntime runtime;
    private int nextHostId = 1;

    /** `exit` ends the process (Process.killProcess on Android); it may be called more than once. */
    public SandboxServer(Transport transport, Runnable exit) {
        this.transport = transport;
        this.exit = exit;
    }

    public void start() throws IOException {
        transport.setListener(this);
        transport.send(new Frame(Frame.READY, 0, 0, 0).encode());
    }

    @Override
    public void onFrame(byte[] data) {
        Frame frame;
        try {
            frame = Frame.decode(data);
        } catch (IOException e) {
            exit.run();
            return;
        }
        switch (frame.type) {
            case Frame.HOST_REPLY:
                hostReplies.add(frame);
                break;
            case Frame.CLOSE:
                exit.run();
                break;
            case Frame.CREATE:
            case Frame.LOAD:
            case Frame.CALL:
                worker.execute(() -> handle(frame));
                break;
            default:
                exit.run();
                break;
        }
    }

    @Override
    public void onClosed(String reason) {
        exit.run();
    }

    private void handle(Frame f) {
        NativeRuntime.Result result;
        try {
            switch (f.type) {
                case Frame.CREATE:
                    result = create(f);
                    break;
                case Frame.LOAD:
                    result = runtime == null ? invalid("no runtime") : runtime.load(str(f.field(1)), str(f.field(0)), (int) f.a);
                    break;
                default:
                    result = runtime == null ? invalid("no runtime") : runtime.call(str(f.field(0)), str(f.field(1)), (int) f.a);
                    break;
            }
        } catch (Throwable t) {
            result = invalid(String.valueOf(t));
        }
        try {
            byte[] encoded;
            try {
                encoded = new Frame(Frame.RESULT, f.id, result.status, 0, bytes(result.text), bytes(result.message)).encode();
            } catch (IOException tooLarge) {
                encoded = new Frame(Frame.RESULT, f.id, NativeRuntime.INVALID, 0, null, bytes("the answer is too large")).encode();
            }
            transport.send(encoded);
        } catch (IOException e) {
            exit.run();
        }
    }

    private NativeRuntime.Result create(Frame f) {
        if (runtime != null) {
            return invalid("runtime already created");
        }
        runtime = new NativeRuntime(f.a, f.b, this::hostCall);
        return new NativeRuntime.Result(NativeRuntime.OK, null, null);
    }

    private byte[] hostCall(byte[] method, byte[] args) throws Exception {
        int id = nextHostId++;
        transport.send(new Frame(Frame.HOST_CALL, id, 0, 0, method, args).encode());
        Frame reply = hostReplies.poll(HOST_WAIT_MS, TimeUnit.MILLISECONDS);
        if (reply == null || reply.id != id) {
            throw new Exception("the host did not answer");
        }
        if (reply.a != 1) {
            throw new Exception(reply.field(0) == null ? "host error" : str(reply.field(0)));
        }
        return reply.field(0);
    }

    private static NativeRuntime.Result invalid(String message) {
        return new NativeRuntime.Result(NativeRuntime.INVALID, null, message);
    }

    private static String str(byte[] b) {
        return b == null ? "" : new String(b, StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String s) {
        return s == null ? null : s.getBytes(StandardCharsets.UTF_8);
    }
}
