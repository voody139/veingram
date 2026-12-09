package org.telegram.veingram.engine.runtime;

/**
 * One plugin's JavaScript runtime, wherever it runs: in this process (NativeRuntime, used by tests and tools) or in the
 * sandbox process (RemoteRuntime). Once a call returns TIMEOUT, OUT_OF_MEMORY or DEAD the runtime is finished.
 */
public interface JsRuntime extends AutoCloseable {

    NativeRuntime.Result load(String source, String name, int timeoutMs);

    NativeRuntime.Result call(String function, String argument, int timeoutMs);

    boolean isDead();

    /**
     * Called once if the runtime dies on its own (its process ended or broke the protocol), not when it is closed.
     * An in-process runtime never does.
     */
    default void setDeathListener(Runnable listener) {
    }

    @Override
    void close();
}
