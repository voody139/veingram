package org.telegram.veingram.engine.ipc;

import org.telegram.veingram.engine.runtime.JsRuntime;
import org.telegram.veingram.engine.runtime.NativeRuntime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The app's end of a sandbox connection: a JsRuntime whose script runs in another process.
 *
 * The sandbox is not trusted. Everything it sends is decoded strictly and counted: a malformed or unexpected frame, a
 * flood of host calls, or a silence past the deadline ends the connection and the sandbox process is killed. The runtime
 * is then finished (isDead), and the plugin's session fails and is cleaned up by its owner.
 *
 * A call is synchronous for the calling thread: it sends the request, then serves the script's host calls (on this same
 * thread, so the host bridge behaves exactly as it does with an in-process runtime) until the result arrives.
 */
public final class RemoteRuntime implements JsRuntime, Transport.Listener {

    public static final class Limits {
        /** How long past the script's own deadline the sandbox may take to answer before it is considered hung. */
        public int graceMs = 500;
        public int maxHostCallsPerRequest = 500;
        public int maxHostCallsPerSecond = 4000;
        public int inboxCapacity = 64;
        public int createTimeoutMs = 5000;
        /** The host's own work (storage writes...) a request may add to its deadline, in total. */
        public int maxHostMsPerRequest = 2000;
    }

    private static final Object CLOSED = new Object();

    private final Transport transport;
    private final NativeRuntime.Host host;
    private final Limits limits;
    private final BlockingQueue<Object> inbox;
    private volatile boolean dead;
    private volatile boolean violated;
    private volatile boolean closing;
    private volatile boolean inRequest;
    private volatile Runnable deathListener;
    private final java.util.concurrent.atomic.AtomicBoolean deathReported = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile String closedReason = "the sandbox process ended";
    private int nextId = 1;
    private long windowStartNanos = System.nanoTime();
    private int windowCalls;

    public RemoteRuntime(Transport transport, NativeRuntime.Host host, Limits limits) {
        this.transport = transport;
        this.host = host;
        this.limits = limits;
        this.inbox = new LinkedBlockingQueue<>();
        transport.setListener(this);
    }

    /** Asks the sandbox to create the runtime. @return null on success, otherwise why it failed (the runtime is dead). */
    public synchronized String create(long memoryLimitBytes, long stackLimitBytes) {
        NativeRuntime.Result r = request(new Frame(Frame.CREATE, nextId++, memoryLimitBytes, stackLimitBytes),
                limits.createTimeoutMs);
        return r.ok() ? null : r.message;
    }

    @Override
    public synchronized NativeRuntime.Result load(String source, String name, int timeoutMs) {
        return request(new Frame(Frame.LOAD, nextId++, timeoutMs, 0, utf8(name), utf8(source)), timeoutMs);
    }

    @Override
    public synchronized NativeRuntime.Result call(String function, String argument, int timeoutMs) {
        return request(new Frame(Frame.CALL, nextId++, timeoutMs, 0, utf8(function), utf8(argument)), timeoutMs);
    }

    @Override
    public boolean isDead() {
        return dead || !transport.isOpen();
    }

    @Override
    public void setDeathListener(Runnable listener) {
        deathListener = listener;
        if (isDead()) {
            reportDeath();
        }
    }

    /** The sandbox went away between requests (a request in progress reports it through its own result). */
    private void reportDeath() {
        Runnable l = deathListener;
        if (l != null && !closing && !inRequest && deathReported.compareAndSet(false, true)) {
            l.run();
        }
    }

    @Override
    public void close() {
        closing = true;
        if (!dead) {
            dead = true;
            try {
                transport.send(new Frame(Frame.CLOSE, 0, 0, 0).encode());
            } catch (IOException ignored) {
                // the connection is already gone; kill() below finishes the job
            }
        }
        transport.kill();
    }

    // ---- transport thread ----

    @Override
    public void onFrame(byte[] data) {
        Frame frame;
        try {
            frame = Frame.decode(data);
        } catch (IOException e) {
            violation("malformed frame: " + e.getMessage());
            return;
        }
        if (frame.type == Frame.READY) {
            return; // the sandbox announcing itself; nothing waits on it
        }
        if (inbox.size() >= limits.inboxCapacity) {
            violation("the sandbox flooded the connection");
            return;
        }
        inbox.add(frame);
    }

    @Override
    public void onClosed(String reason) {
        if (reason != null && !violated) {
            closedReason = reason;
        }
        dead = true;
        inbox.add(CLOSED);
        reportDeath();
    }

    private void violation(String why) {
        if (!violated) {
            closedReason = "protocol violation: " + why;
        }
        violated = true;
        dead = true;
        transport.kill();
        inbox.add(CLOSED);
        reportDeath();
    }

    // ---- calling thread ----

    private NativeRuntime.Result request(Frame frame, int timeoutMs) {
        inRequest = true;
        try {
            return requestInner(frame, timeoutMs);
        } finally {
            inRequest = false;
        }
    }

    private NativeRuntime.Result requestInner(Frame frame, int timeoutMs) {
        if (dead) {
            return finished(NativeRuntime.DEAD, closedReason);
        }
        try {
            transport.send(frame.encode());
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("message too large")) {
                return finished(NativeRuntime.INVALID, e.getMessage()); // the request never left; the runtime is fine
            }
            return die(NativeRuntime.DEAD, e.getMessage(), true);
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos((long) timeoutMs + limits.graceMs);
        int hostCalls = 0;
        long hostNanos = 0;
        while (true) {
            Object item;
            try {
                item = inbox.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return die(NativeRuntime.DEAD, "interrupted while waiting for the sandbox", true);
            }
            if (item == null) {
                return die(NativeRuntime.TIMEOUT, "the sandbox did not answer within " + (timeoutMs + limits.graceMs)
                        + " ms and was killed", true);
            }
            if (item == CLOSED) {
                dead = true;
                return finished(NativeRuntime.DEAD, closedReason);
            }
            Frame in = (Frame) item;
            if (in.type == Frame.RESULT && in.id == frame.id) {
                return resultOf(in);
            }
            if (in.type != Frame.HOST_CALL) {
                return die(NativeRuntime.DEAD, "protocol violation: unexpected frame " + in.type, true);
            }
            if (++hostCalls > limits.maxHostCallsPerRequest || overRate()) {
                return die(NativeRuntime.DEAD, "the script made too many host calls", true);
            }
            long served = System.nanoTime();
            if (!serveHostCall(in)) {
                return die(NativeRuntime.DEAD, "the sandbox connection broke", true);
            }
            long spent = System.nanoTime() - served;
            hostNanos += spent;
            if (hostNanos > TimeUnit.MILLISECONDS.toNanos(limits.maxHostMsPerRequest)) {
                return die(NativeRuntime.TIMEOUT, "the script's host calls took over " + limits.maxHostMsPerRequest
                        + " ms", true);
            }
            deadline += spent; // time spent in the host's own work is not the script's, up to the limit above
        }
    }

    private boolean overRate() {
        long now = System.nanoTime();
        if (now - windowStartNanos > TimeUnit.SECONDS.toNanos(1)) {
            windowStartNanos = now;
            windowCalls = 0;
        }
        return ++windowCalls > limits.maxHostCallsPerSecond;
    }

    private boolean serveHostCall(Frame call) {
        byte[] method = call.field(0);
        byte[] args = call.field(1);
        Frame reply;
        if (method == null || args == null) {
            reply = new Frame(Frame.HOST_REPLY, call.id, 0, 0, utf8("malformed host call"));
        } else {
            try {
                byte[] answer = host.call(method, args);
                reply = new Frame(Frame.HOST_REPLY, call.id, 1, 0, answer);
            } catch (Throwable e) {
                String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                if (message.length() > 500) {
                    message = message.substring(0, 500);
                }
                reply = new Frame(Frame.HOST_REPLY, call.id, 0, 0, utf8(message));
            }
        }
        try {
            transport.send(reply.encode());
            return true;
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("message too large")) {
                try {
                    transport.send(new Frame(Frame.HOST_REPLY, call.id, 0, 0, utf8("the answer is too large")).encode());
                    return true;
                } catch (IOException again) {
                    return false;
                }
            }
            return false;
        }
    }

    private NativeRuntime.Result resultOf(Frame in) {
        int status = (int) in.a;
        if (in.a < NativeRuntime.OK || in.a > NativeRuntime.INVALID) {
            return die(NativeRuntime.DEAD, "protocol violation: status " + in.a, true);
        }
        String text = in.field(0) == null ? null : new String(in.field(0), StandardCharsets.UTF_8);
        String message = in.field(1) == null ? null : new String(in.field(1), StandardCharsets.UTF_8);
        if (status == NativeRuntime.TIMEOUT || status == NativeRuntime.OUT_OF_MEMORY || status == NativeRuntime.DEAD) {
            dead = true;
            closing = true; // reported through this result; the process ending after it is no separate death
            transport.kill();
        }
        return new NativeRuntime.Result(status, text, message);
    }

    private NativeRuntime.Result die(int status, String message, boolean kill) {
        dead = true;
        closing = true; // reported through the result of the request in progress
        if (violated) {
            message = closedReason; // the first cause is the one worth reporting
        }
        if (kill) {
            transport.kill();
        }
        return finished(status, message);
    }

    private static NativeRuntime.Result finished(int status, String message) {
        return new NativeRuntime.Result(status, null, message);
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
