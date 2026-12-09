package org.telegram.veingram.engine.ipc;

import org.telegram.veingram.engine.runtime.RuntimeFactory;

import java.io.File;
import java.util.List;

/** Starts each runtime in a new child JVM running SandboxMain: a real process boundary for the JVM tests. */
public final class ProcessSandboxFactory {

    private ProcessSandboxFactory() {
    }

    public static RemoteRuntime.Limits limits() {
        RemoteRuntime.Limits l = new RemoteRuntime.Limits();
        l.createTimeoutMs = 20_000; // a child JVM has to start
        return l;
    }

    public static RuntimeFactory create(String mode, RemoteRuntime.Limits limits, List<Process> spawned) {
        return (id, mem, stack, host) -> {
            String java = new File(System.getProperty("java.home"), "bin/java").getPath();
            ProcessBuilder pb = new ProcessBuilder(java, "-Dveingram.jslib=" + System.getProperty("veingram.jslib"),
                    "-cp", System.getProperty("java.class.path"), "org.telegram.veingram.engine.ipc.SandboxMain", mode);
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            Process process = pb.start();
            synchronized (spawned) {
                spawned.add(process);
            }
            StreamTransport transport = new StreamTransport(process.getInputStream(), process.getOutputStream(),
                    process::destroyForcibly);
            RemoteRuntime remote = new RemoteRuntime(transport, host, limits);
            String error = remote.create(mem, stack);
            if (error != null) {
                remote.close();
                throw new Exception(error);
            }
            return remote;
        };
    }
}
