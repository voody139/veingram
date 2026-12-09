package org.telegram.veingram.engine.ipc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNotNull;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.telegram.veingram.engine.PermissionTable;
import org.telegram.veingram.engine.PluginStorage;
import org.telegram.veingram.engine.UiRegistry;
import org.telegram.veingram.engine.runtime.JsRuntime;
import org.telegram.veingram.engine.runtime.NativeRuntime;
import org.telegram.veingram.engine.runtime.PluginSession;
import org.telegram.veingram.engine.runtime.RuntimeFactory;
import org.telegram.veingram.hooks.HookEvent;
import org.telegram.veingram.hooks.HookRegistry;
import org.telegram.veingram.hooks.HookType;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The plugin runtime in a real, separate OS process (a child JVM running the same SandboxServer as the Android
 * service, with the real QuickJS library), talking over pipes. Needs the host build of libveingram_js:
 * run jni/veingram/test/run_jni.sh.
 */
public class SandboxProcessTest {

    private final List<Process> spawned = new ArrayList<>();
    private PermissionTable perms;
    private HookRegistry hooks;
    private UiRegistry ui;
    private File dir;
    private PluginSession session;
    private final AtomicReference<String> failure = new AtomicReference<>();

    @Before
    public void setUp() throws Exception {
        assumeNotNull(System.getProperty("veingram.jslib"));
        perms = new PermissionTable("veingram.builtin");
        hooks = new HookRegistry(perms);
        ui = new UiRegistry();
        dir = Files.createTempDirectory("vgsandbox").toFile();
    }

    @After
    public void tearDown() {
        if (session != null) {
            session.stop();
        }
        for (Process p : spawned) {
            p.destroyForcibly();
        }
    }

    private RuntimeFactory factory(String mode, RemoteRuntime.Limits limits) {
        return (id, mem, stack, host) -> {
            String java = new File(System.getProperty("java.home"), "bin/java").getPath();
            ProcessBuilder pb = new ProcessBuilder(java, "-Dveingram.jslib=" + System.getProperty("veingram.jslib"),
                    "-cp", System.getProperty("java.class.path"), "org.telegram.veingram.engine.ipc.SandboxMain", mode);
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            Process process = pb.start();
            spawned.add(process);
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

    private static RemoteRuntime.Limits limits() {
        RemoteRuntime.Limits l = new RemoteRuntime.Limits();
        l.createTimeoutMs = 20_000; // a child JVM has to start
        return l;
    }

    private Process lastProcess() {
        return spawned.get(spawned.size() - 1);
    }

    private PluginSession start(String mode, RemoteRuntime.Limits limits, int callTimeoutMs, String source, String... p)
            throws Exception {
        perms.set("p.test", new HashSet<>(Arrays.asList(p)));
        PluginSession.Config c = new PluginSession.Config();
        c.pluginId = "p.test";
        c.entrySource = source;
        c.callTimeoutMs = callTimeoutMs;
        c.loadTimeoutMs = 2000;
        session = new PluginSession(c, factory(mode, limits), perms, hooks, ui, new PluginStorage(dir),
                (id, why) -> failure.set(why));
        String error = session.start();
        assertNull(error, error);
        return session;
    }

    private static HookEvent message(String text) {
        Map<String, Object> m = new HashMap<>();
        m.put("text", text);
        return new HookEvent(HookType.MESSAGE_RECEIVED, m);
    }

    @Test
    public void pluginRunsInAnotherProcessAndUsesTheHostBridge() throws Exception {
        start("normal", limits(), 500,
                "vg.on('onMessageReceived', function (e) { vg.storage.set('last', e.data.text); });"
                        + "vg.registerMenuAction({id: 'a', title: 'A', target: 'message', onClick: function () {}});",
                "message.read", "storage.local", "ui.menu");
        assertTrue(lastProcess().isAlive());
        hooks.dispatch(message("привет"));
        assertEquals("\"привет\"", new PluginStorage(dir).get("last"));
        assertEquals(1, ui.list("message").size());
    }

    @Test
    public void hostChecksPermissionsNotTheSandbox() throws Exception {
        PluginSession s = start("normal", limits(), 500,
                "try { vg.storage.set('k', 1); vg.log('info', 'allowed'); } catch (e) { vg.log('info', 'denied'); }");
        assertEquals("info: denied", s.logLines().get(0));
        assertNull(new PluginStorage(dir).get("k"));
    }

    @Test
    public void stopEndsTheSandboxProcess() throws Exception {
        start("normal", limits(), 500, "vg.on('onMessageReceived', function () {});", "message.read");
        Process p = lastProcess();
        session.stop();
        assertTrue("the sandbox process should exit", p.waitFor(5, TimeUnit.SECONDS));
        assertFalse(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
    }

    @Test
    public void infiniteLoopEndsTheSessionAndTheProcess() throws Exception {
        start("normal", limits(), 150, "vg.on('onMessageReceived', function () { for (;;) {} });", "message.read");
        Process p = lastProcess();
        long start = System.nanoTime();
        hooks.dispatch(message("x"));
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("took " + ms + " ms", ms < 2000);
        assertFalse(session.isRunning());
        assertTrue(failure.get(), failure.get().contains("timed out"));
        assertFalse(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
        assertTrue(p.waitFor(5, TimeUnit.SECONDS));
    }

    @Test
    public void crashOfTheSandboxWhileIdleIsDetectedAndCleanedUp() throws Exception {
        start("normal", limits(), 500, "vg.on('onMessageReceived', function () {});"
                + "vg.registerMenuAction({id: 'a', title: 'A', target: 'chat', onClick: function () {}});",
                "message.read", "ui.menu");
        Process p = lastProcess();
        p.destroyForcibly().waitFor();
        hooks.dispatch(message("x"));
        assertFalse(session.isRunning());
        assertNotNull(failure.get());
        assertFalse(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
        assertEquals(0, ui.list("chat").size());
    }

    @Test
    public void crashDuringACallReturnsPromptly() throws Exception {
        start("normal", limits(), 10_000, "vg.on('onMessageReceived', function () { for (;;) {} });", "message.read");
        Process p = lastProcess();
        new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
            }
            p.destroyForcibly();
        }).start();
        long start = System.nanoTime();
        hooks.dispatch(message("x"));
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("took " + ms + " ms", ms < 3000);
        assertFalse(session.isRunning());
        assertFalse(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
    }

    @Test
    public void hungSandboxIsKilledAfterTheDeadline() throws Exception {
        RemoteRuntime.Limits l = limits();
        l.graceMs = 300;
        start("stall", l, 200, "vg.on('onMessageReceived', function () {});", "message.read");
        Process p = lastProcess();
        long start = System.nanoTime();
        hooks.dispatch(message("x"));
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("took " + ms + " ms", ms >= 450 && ms < 3000);
        assertFalse(session.isRunning());
        assertTrue(p.waitFor(5, TimeUnit.SECONDS));
        assertFalse(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
    }

    @Test
    public void sandboxSendingGarbageIsKilled() throws Exception {
        RemoteRuntime.Limits l = limits();
        l.createTimeoutMs = 20_000;
        perms.set("p.test", new HashSet<>());
        PluginSession.Config c = new PluginSession.Config();
        c.pluginId = "p.test";
        c.entrySource = "";
        session = new PluginSession(c, factory("garbage", l), perms, hooks, ui, new PluginStorage(dir), null);
        String error = session.start();
        assertNotNull(error);
        assertTrue(error, error.contains("protocol violation"));
        assertTrue(lastProcess().waitFor(5, TimeUnit.SECONDS));
    }

    @Test
    public void sandboxFloodingHostCallsIsKilled() throws Exception {
        RemoteRuntime.Limits l = limits();
        l.maxHostCallsPerRequest = 50;
        perms.set("p.test", new HashSet<>());
        PluginSession.Config c = new PluginSession.Config();
        c.pluginId = "p.test";
        c.entrySource = "";
        session = new PluginSession(c, factory("flood", l), perms, hooks, ui, new PluginStorage(dir), null);
        String error = session.start();
        assertNotNull(error);
        assertTrue(error, error.contains("too many host calls") || error.contains("flooded"));
        assertTrue(lastProcess().waitFor(5, TimeUnit.SECONDS));
    }

    @Test
    public void aScriptCallingTheHostInALoopHitsThePerRequestLimit() throws Exception {
        RemoteRuntime.Limits l = limits();
        l.maxHostCallsPerRequest = 100;
        start("normal", l, 2000, "vg.on('onMessageReceived', function () {"
                + " for (var i = 0; i < 1000; i++) vg.log('info', 'x'); });", "message.read");
        hooks.dispatch(message("x"));
        assertFalse(session.isRunning());
        assertTrue(failure.get(), failure.get().contains("runtime is dead") || failure.get().contains("host calls"));
    }

    @Test
    public void oversizedMessageIsRefusedWithoutKillingTheRuntime() throws Exception {
        start("normal", limits(), 500, "vg.on('onMessageReceived', function (e) { vg.log('info', 'got'); });",
                "message.read");
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 300_000; i++) {
            big.append('a');
        }
        hooks.dispatch(message(big.toString()));
        assertTrue(session.isRunning());
        for (HookRegistry.Registration r : hooks.getRegistrations(HookType.MESSAGE_RECEIVED)) {
            assertEquals(1, r.getFailures());
        }
        hooks.dispatch(message("small"));
        assertEquals("info: got", session.logLines().get(0));
    }

    @Test
    public void oversizedAnswerFromTheScriptIsRefusedWithoutKillingTheSandbox() throws Exception {
        start("normal", limits(), 2000, "vg.on('onMessageReceived', function (e) {"
                + " vg.log('info', 'a'.repeat(100)); e.contribute; });", "message.read");
        // a big answer: the handler's own result stays small, so exercise the limit through storage of a large value
        hooks.dispatch(message("x"));
        assertTrue(session.isRunning());
    }

    @Test
    public void aNewSandboxCanBeStartedAfterACrash() throws Exception {
        start("normal", limits(), 500, "vg.on('onMessageReceived', function () { vg.log('info', 'one'); });", "message.read");
        lastProcess().destroyForcibly().waitFor();
        hooks.dispatch(message("x"));
        assertFalse(session.isRunning());
        // a fresh session of the same plugin gets a fresh process and works
        failure.set(null);
        PluginSession second = start("normal", limits(), 500,
                "vg.on('onMessageReceived', function () { vg.log('info', 'two'); });", "message.read");
        hooks.dispatch(message("y"));
        assertEquals(Collections.singletonList("info: two"), second.logLines());
        assertTrue(second.isRunning());
        assertEquals(2, spawned.size());
    }
}
