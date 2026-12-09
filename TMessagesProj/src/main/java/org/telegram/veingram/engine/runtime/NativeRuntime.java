package org.telegram.veingram.engine.runtime;

import java.nio.charset.StandardCharsets;

/**
 * One JavaScript engine for one plugin (see jni/veingram/vg_runtime.h for the rules it keeps). Calls are serialized; a
 * call that is cut off by its deadline or by the memory limit leaves the runtime dead, and the owner replaces it.
 *
 * Meant to be used only inside the isolated plugin process.
 */
public final class NativeRuntime implements JsRuntime {

    public static final int OK = 0;
    public static final int EXCEPTION = 1;
    public static final int TIMEOUT = 2;
    public static final int OUT_OF_MEMORY = 3;
    public static final int DEAD = 4;
    public static final int REFUSED = 5;
    public static final int INVALID = 6;

    /** The host side of the script's `__vg_host(method, text)`. A thrown exception becomes a JS Error in the script. */
    public interface Host {
        /** @return the answer as UTF-8 bytes, or null for none. */
        byte[] call(byte[] method, byte[] args) throws Exception;
    }

    public static final class Result {
        public final int status;
        /** The function's text answer; null when it returned none or failed. */
        public final String text;
        /** Why it failed; null on success. */
        public final String message;

        public Result(int status, String text, String message) {
            this.status = status;
            this.text = text;
            this.message = message;
        }

        public boolean ok() {
            return status == OK;
        }
    }

    private static volatile boolean loaded;

    /** Loads libveingram_js; on a JVM test, `-Dveingram.jslib=/path/libveingram_js.so` names the build of the host. */
    public static synchronized void ensureLoaded() {
        if (loaded) {
            return;
        }
        String path = System.getProperty("veingram.jslib");
        if (path != null) {
            System.load(path);
        } else {
            System.loadLibrary("veingram_js");
        }
        loaded = true;
    }

    private long handle;
    private final Host host; // kept reachable while the native side holds its own reference

    public NativeRuntime(long memoryLimitBytes, long stackLimitBytes, Host host) {
        ensureLoaded();
        this.host = host;
        handle = nativeCreate(memoryLimitBytes, stackLimitBytes, host);
        if (handle == 0) {
            throw new IllegalStateException("the JavaScript runtime could not be created");
        }
    }

    public synchronized Result load(String source, String name, int timeoutMs) {
        if (handle == 0) {
            return new Result(INVALID, null, "closed");
        }
        Object[] out = new Object[2];
        int status = nativeLoad(handle, source.getBytes(StandardCharsets.UTF_8), name.getBytes(StandardCharsets.UTF_8),
                timeoutMs, out);
        return result(status, out);
    }

    public synchronized Result call(String function, String argument, int timeoutMs) {
        if (handle == 0) {
            return new Result(INVALID, null, "closed");
        }
        Object[] out = new Object[2];
        int status = nativeCall(handle, function.getBytes(StandardCharsets.UTF_8),
                argument.getBytes(StandardCharsets.UTF_8), timeoutMs, out);
        return result(status, out);
    }

    public synchronized long memoryUsed() {
        return handle == 0 ? 0 : nativeMemoryUsed(handle);
    }

    public synchronized boolean isDead() {
        return handle == 0 || nativeIsDead(handle);
    }

    @Override
    public synchronized void close() {
        if (handle != 0) {
            nativeDestroy(handle);
            handle = 0;
        }
    }

    private static Result result(int status, Object[] out) {
        String text = out[0] == null ? null : new String((byte[]) out[0], StandardCharsets.UTF_8);
        String message = out[1] == null ? null : new String((byte[]) out[1], StandardCharsets.UTF_8);
        return new Result(status, text, message);
    }

    private static native long nativeCreate(long memoryLimit, long stackLimit, Host host);

    private static native int nativeLoad(long handle, byte[] source, byte[] name, int timeoutMs, Object[] out);

    private static native int nativeCall(long handle, byte[] function, byte[] argument, int timeoutMs, Object[] out);

    private static native long nativeMemoryUsed(long handle);

    private static native boolean nativeIsDead(long handle);

    private static native void nativeDestroy(long handle);
}
