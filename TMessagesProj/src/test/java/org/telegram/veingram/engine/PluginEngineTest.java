package org.telegram.veingram.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeNotNull;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.telegram.veingram.engine.ipc.ProcessSandboxFactory;
import org.telegram.veingram.engine.runtime.NativeRuntime;
import org.telegram.veingram.engine.runtime.RuntimeFactory;
import org.telegram.veingram.hooks.HookEvent;
import org.telegram.veingram.hooks.HookRegistry;
import org.telegram.veingram.hooks.HookType;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** The whole plugin lifecycle with the real QuickJS runtime. Needs -Dveingram.jslib (jni/veingram/test/run_jni.sh). */
public class PluginEngineTest {

    private static final RuntimeFactory IN_PROCESS = (id, mem, stack, host) -> new NativeRuntime(mem, stack, host);

    private File root;
    private PermissionTable perms;
    private HookRegistry hooks;
    private UiRegistry ui;
    private PluginEngine engine;
    private final List<Process> spawned = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        assumeNotNull(System.getProperty("veingram.jslib"));
        root = Files.createTempDirectory("vgengine").toFile();
        engine = newEngine(IN_PROCESS);
    }

    @After
    public void tearDown() {
        if (engine != null) {
            engine.stopAll();
        }
        for (Process p : spawned) {
            p.destroyForcibly();
        }
    }

    private PluginEngine newEngine(RuntimeFactory factory) throws Exception {
        perms = new PermissionTable("veingram:builtin");
        hooks = new HookRegistry(perms);
        ui = new UiRegistry();
        PluginInstaller.Policy policy = new PluginInstaller.Policy();
        policy.allowUnsigned = true;
        return new PluginEngine(root, policy, perms, hooks, ui, factory, 1);
    }

    static byte[] pkg(String id, String version, String js, String extraManifest, String... permissions) throws Exception {
        StringBuilder p = new StringBuilder();
        for (String s : permissions) {
            p.append(p.length() == 0 ? "" : ",").append('"').append(s).append('"');
        }
        String manifest = "{\"id\":\"" + id + "\",\"name\":\"T\",\"version\":\"" + version + "\",\"api_version\":1,"
                + "\"entry\":\"main.js\",\"permissions\":[" + p + "]" + (extraManifest == null ? "" : "," + extraManifest) + "}";
        Map<String, byte[]> files = new TreeMap<>();
        files.put("manifest.json", manifest.getBytes(StandardCharsets.UTF_8));
        files.put("main.js", js.getBytes(StandardCharsets.UTF_8));
        return TestPackages.zip(files);
    }

    private static Set<String> set(String... s) {
        return new HashSet<>(Arrays.asList(s));
    }

    private static HookEvent message(String text) {
        Map<String, Object> m = new HashMap<>();
        m.put("text", text);
        return new HookEvent(HookType.MESSAGE_RECEIVED, m);
    }

    private static final String RECORDER = "vg.on('onMessageReceived', function (e) { vg.storage.set('last', e.data.text); });"
            + "vg.registerMenuAction({id: 'm', title: 'M', target: 'message', onClick: function () {}});";

    @Test
    public void newPluginIsInstalledDisabledAndDoesNothing() throws Exception {
        engine.install(pkg("a.b", "1.0.0", RECORDER, null, "message.read", "storage.local", "ui.menu"));
        PluginEngine.Status s = engine.status("a.b");
        assertFalse(s.installed.enabled);
        assertFalse(s.running);
        assertEquals(set("message.read", "storage.local", "ui.menu"), s.notGranted);
        assertFalse(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
        assertTrue(ui.list("message").isEmpty());
    }

    @Test
    public void grantCannotExceedWhatTheManifestAsks() throws Exception {
        engine.install(pkg("a.b", "1.0.0", RECORDER, null, "message.read"));
        try {
            engine.enable("a.b", set("message.read", "network.fetch"));
            fail();
        } catch (SecurityException expected) {
        }
        assertFalse(engine.status("a.b").installed.enabled);
    }

    @Test
    public void enableRunsAndDisableRemovesEverything() throws Exception {
        engine.install(pkg("a.b", "1.0.0", RECORDER, null, "message.read", "storage.local", "ui.menu"));
        assertNull(engine.enable("a.b", set("message.read", "storage.local", "ui.menu")));
        assertTrue(engine.status("a.b").running);
        hooks.dispatch(message("hello"));
        assertEquals("\"hello\"", new PluginStorage(engine.installer().dataDir("a.b")).get("last"));
        assertEquals(1, ui.list("message").size());

        engine.disable("a.b");
        assertFalse(engine.status("a.b").running);
        assertFalse(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
        assertTrue(ui.list("message").isEmpty());
        assertFalse(perms.has("a.b", "message.read"));
    }

    @Test
    public void partialGrantIsEnforced() throws Exception {
        String js = "vg.on('onMessageReceived', function (e) { try { vg.storage.set('k', 1); vg.log('info', 'stored'); }"
                + " catch (x) { vg.log('info', 'denied'); } });";
        engine.install(pkg("a.b", "1.0.0", js, null, "message.read", "storage.local"));
        assertNull(engine.enable("a.b", set("message.read")));
        hooks.dispatch(message("x"));
        assertEquals(Collections.singletonList("info: denied"), engine.status("a.b").log);
    }

    @Test
    public void enabledPluginsAndGrantsSurviveARestartOfTheApp() throws Exception {
        String js = "vg.on('onMessageReceived', function (e) { vg.storage.set('last', e.data.text); });";
        engine.install(pkg("a.b", "1.0.0", js, null, "message.read", "storage.local", "ui.menu"));
        assertNull(engine.enable("a.b", set("message.read", "storage.local")));
        engine.stopAll();
        assertFalse(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));

        engine = newEngine(IN_PROCESS); // a new process: fresh registries
        engine.start();
        PluginEngine.Status s = engine.status("a.b");
        assertTrue(s.lastError, s.running);
        assertEquals(set("message.read", "storage.local"), s.granted);
        assertEquals(set("ui.menu"), s.notGranted);
        hooks.dispatch(message("after restart"));
        assertEquals("\"after restart\"", new PluginStorage(engine.installer().dataDir("a.b")).get("last"));
    }

    @Test
    public void uncaughtErrorFromAMissingPermissionStopsTheStart() throws Exception {
        engine.install(pkg("a.b", "1.0.0", RECORDER, null, "message.read", "storage.local", "ui.menu"));
        String error = engine.enable("a.b", set("message.read", "storage.local"));
        assertNotNull(error);
        assertTrue(error, error.contains("ui.menu"));
        assertFalse(engine.status("a.b").installed.enabled);
        assertFalse(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
    }

    @Test
    public void updateRestartsAndABrokenUpdateRollsBack() throws Exception {
        engine.install(pkg("a.b", "1.0.0", "vg.lifecycle({onEnable: function () { vg.log('info', 'v1'); }});", null));
        engine.enable("a.b", set());
        engine.install(pkg("a.b", "1.1.0", "vg.lifecycle({onEnable: function () { vg.log('info', 'v2'); }});", null));
        assertEquals("1.1.0", engine.status("a.b").installed.version);
        assertEquals(Collections.singletonList("info: v2"), engine.status("a.b").log);

        engine.install(pkg("a.b", "1.2.0", "this is not javascript (", null));
        PluginEngine.Status s = engine.status("a.b");
        assertEquals("1.1.0", s.installed.version);
        assertTrue(s.running);
        assertTrue(s.lastError, s.lastError.contains("rolled back"));
    }

    @Test
    public void updateAskingForMoreKeepsTheOldGrant() throws Exception {
        engine.install(pkg("a.b", "1.0.0", "", null, "message.read"));
        engine.enable("a.b", set("message.read"));
        engine.install(pkg("a.b", "2.0.0", "", null, "message.read", "storage.local"));
        PluginEngine.Status s = engine.status("a.b");
        assertTrue(s.running);
        assertEquals(set("storage.local"), s.notGranted);
        assertFalse(perms.has("a.b", "storage.local"));
    }

    @Test
    public void errorInOnEnableLeavesThePluginDisabled() throws Exception {
        engine.install(pkg("a.b", "1.0.0", RECORDER + "vg.lifecycle({onEnable: function () { throw new Error('nope'); }});",
                null, "message.read", "storage.local", "ui.menu"));
        String error = engine.enable("a.b", set("message.read", "storage.local", "ui.menu"));
        assertNotNull(error);
        assertTrue(error, error.contains("nope"));
        assertFalse(engine.status("a.b").installed.enabled);
        assertFalse(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
        assertTrue(ui.list("message").isEmpty());
    }

    @Test
    public void storageOfOnePluginIsNotTheOthers() throws Exception {
        engine.install(pkg("a.one", "1.0.0", "vg.storage.set('secret', 'one');", null, "storage.local"));
        engine.install(pkg("a.two", "1.0.0", "vg.log('info', String(vg.storage.get('secret')));", null, "storage.local"));
        engine.enable("a.one", set("storage.local"));
        engine.enable("a.two", set("storage.local"));
        assertEquals(Collections.singletonList("info: undefined"), engine.status("a.two").log);
    }

    @Test
    public void uninstallRemovesRegistrationsAndData() throws Exception {
        engine.install(pkg("a.b", "1.0.0", RECORDER, null, "message.read", "storage.local", "ui.menu"));
        engine.enable("a.b", set("message.read", "storage.local", "ui.menu"));
        hooks.dispatch(message("x"));
        File data = engine.installer().dataDir("a.b");
        assertTrue(new File(data, "storage.json").isFile());
        engine.uninstall("a.b");
        assertNull(engine.status("a.b"));
        assertFalse(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
        assertTrue(ui.list("message").isEmpty());
        assertFalse(data.exists());
        assertFalse(perms.has("a.b", "message.read"));
    }

    @Test
    public void dependenciesAreRespected() throws Exception {
        engine.install(pkg("a.base", "1.0.0", "", null));
        engine.install(pkg("a.addon", "1.0.0", "", "\"dependencies\":{\"a.base\":\"1.0.0\"}"));
        assertNotNull(engine.enable("a.addon", set()));
        assertNull(engine.enable("a.base", set()));
        assertNull(engine.enable("a.addon", set()));
        try {
            engine.disable("a.base");
            fail();
        } catch (PackageException e) {
            assertEquals(PackageException.Code.HAS_DEPENDENTS, e.code);
        }
    }

    @Test
    public void conflictsAreRespected() throws Exception {
        engine.install(pkg("a.one", "1.0.0", "", null));
        engine.install(pkg("a.two", "1.0.0", "", "\"conflicts\":[\"a.one\"]"));
        assertNull(engine.enable("a.one", set()));
        String error = engine.enable("a.two", set());
        assertNotNull(error);
        assertTrue(error, error.contains("conflicts"));
    }

    @Test
    public void tamperedSignedPackageIsRefused() throws Exception {
        KeyPair keys = TestPackages.newKeyPair();
        PluginInstaller.Policy policy = new PluginInstaller.Policy();
        policy.trust.add("k1", keys.getPublic());
        engine = new PluginEngine(root, policy, perms, hooks, ui, IN_PROCESS, 1);
        Map<String, byte[]> files = new TreeMap<>();
        files.put("manifest.json", ("{\"id\":\"a.b\",\"name\":\"T\",\"version\":\"1.0.0\",\"api_version\":1,"
                + "\"entry\":\"main.js\",\"permissions\":[]}").getBytes(StandardCharsets.UTF_8));
        files.put("main.js", "vg.log('info', 'ok');".getBytes(StandardCharsets.UTF_8));
        Map<String, byte[]> signed = TestPackages.sign(files, "k1", keys.getPrivate());
        signed.put("main.js", "vg.log('info', 'evil');".getBytes(StandardCharsets.UTF_8));
        try {
            engine.install(TestPackages.zip(signed));
            fail();
        } catch (PackageException e) {
            assertEquals(PackageException.Code.SIGNATURE_INVALID, e.code);
        }
        assertNull(engine.status("a.b"));
    }

    @Test
    public void startThatKilledTheAppTwiceIsNotRetried() throws Exception {
        engine.install(pkg("a.b", "1.0.0", RECORDER, null, "message.read", "storage.local", "ui.menu"));
        assertNull(engine.enable("a.b", set("message.read", "storage.local", "ui.menu")));
        engine.stopAll();
        File marker = new File(new File(root, "boot"), "a.b");
        marker.getParentFile().mkdirs();
        Files.write(marker.toPath(), "2".getBytes(StandardCharsets.UTF_8));
        engine = newEngine(IN_PROCESS);
        engine.start();
        PluginEngine.Status s = engine.status("a.b");
        assertFalse(s.running);
        assertFalse(s.installed.enabled);
        assertTrue(s.lastError, s.lastError.contains("stopped while starting"));
    }

    @Test
    public void reservedIdsAreRefused() throws Exception {
        for (String id : new String[] {"veingram.core", "org.telegram.messenger"}) {
            try {
                engine.install(pkg(id, "1.0.0", "", null));
                fail(id);
            } catch (PackageException e) {
                assertEquals(PackageException.Code.INVALID_MANIFEST, e.code);
            }
        }
    }

    @Test
    public void idsLikeTheRegistryFileDoNotBreakTheInstaller() throws Exception {
        engine.install(pkg("registry.json", "1.0.0", "", null));
        engine.install(pkg("registry.json.tmp", "1.0.0", "", null));
        engine.install(pkg("a.b", "1.0.0", "", null));
        assertNull(engine.enable("a.b", set()));
        assertEquals(3, engine.list().size());
    }

    @Test
    public void sandboxThatDiesBetweenCallsIsRestartedWithoutWaitingForAnEvent() throws Exception {
        engine = newEngine(ProcessSandboxFactory.create("normal", ProcessSandboxFactory.limits(), spawned));
        engine.install(pkg("a.b", "1.0.0", "vg.on('onMessageReceived', function () {});"
                + "vg.registerMenuAction({id: 'm', title: 'M', target: 'chat', onClick: function () {}});",
                null, "message.read", "ui.menu"));
        assertNull(engine.enable("a.b", set("message.read", "ui.menu")));
        spawned.get(0).destroyForcibly().waitFor(); // as the system's low-memory killer would
        long until = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < until && !(spawned.size() == 2 && engine.status("a.b").running)) {
            Thread.sleep(50);
        }
        PluginEngine.Status s = engine.status("a.b");
        assertTrue(s.lastError, s.running);
        assertEquals(2, spawned.size());
        assertTrue(s.installed.enabled);
        assertTrue(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
        assertEquals(1, ui.list("chat").size()); // the old session's entry gone, the new one's there
    }

    @Test
    public void pluginThatKeepsTimingOutIsRestartedThenDisabled() throws Exception {
        engine.install(pkg("a.b", "1.0.0", "vg.on('onMessageReceived', function () { for (;;) {} });", null,
                "message.read"));
        assertNull(engine.enable("a.b", set("message.read")));
        for (int round = 1; round <= PluginEngine.MAX_RESTARTS + 1; round++) {
            hooks.dispatch(message("x"));
            long until = System.currentTimeMillis() + 10_000;
            boolean last = round > PluginEngine.MAX_RESTARTS;
            while (System.currentTimeMillis() < until) {
                PluginEngine.Status s = engine.status("a.b");
                if (last ? !s.installed.enabled : s.running && s.lastError != null && s.lastError.startsWith("restarted")) {
                    break;
                }
                Thread.sleep(20);
            }
            PluginEngine.Status s = engine.status("a.b");
            if (!last) {
                assertTrue("round " + round + ": " + s.lastError, s.running);
                // the next round must see a fresh failure
                assertTrue(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
            } else {
                assertFalse(s.installed.enabled);
                assertFalse(s.running);
                assertTrue(s.lastError, s.lastError.contains("failures"));
                assertFalse(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
            }
        }
    }
}
