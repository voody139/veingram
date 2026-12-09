package org.telegram.veingram.engine.runtime;

/** Makes the runtime of one plugin session. The client's factory starts a runtime in a sandbox process. */
public interface RuntimeFactory {

    /** @throws Exception the runtime could not be started (no free sandbox, the service did not bind...). */
    JsRuntime create(String pluginId, long memoryLimitBytes, long stackLimitBytes, NativeRuntime.Host host) throws Exception;
}
