package org.telegram.veingram.engine.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNotNull;

import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.telegram.veingram.engine.PermissionTable;
import org.telegram.veingram.engine.PluginStorage;
import org.telegram.veingram.engine.UiRegistry;
import org.telegram.veingram.hooks.HookEvent;
import org.telegram.veingram.hooks.HookRegistry;
import org.telegram.veingram.hooks.HookType;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/** Needs the host build of libveingram_js: run jni/veingram/test/run_jni.sh. */
public class PluginSessionTest {

    static final RuntimeFactory FACTORY = (id, mem, stack, host) -> new NativeRuntime(mem, stack, host);

    private PermissionTable perms;
    private HookRegistry hooks;
    private UiRegistry ui;
    private File dir;
    private final AtomicReference<String> failure = new AtomicReference<>();
    private PluginSession session;

    @Before
    public void setUp() throws Exception {
        assumeNotNull(System.getProperty("veingram.jslib"));
        perms = new PermissionTable("veingram:builtin");
        hooks = new HookRegistry(perms);
        ui = new UiRegistry();
        dir = Files.createTempDirectory("vgsession").toFile();
    }

    @After
    public void tearDown() {
        if (session != null) {
            session.stop();
        }
    }

    private PluginSession start(String source, String... permissions) {
        perms.set("p.test", new HashSet<>(Arrays.asList(permissions)));
        PluginSession.Config c = new PluginSession.Config();
        c.pluginId = "p.test";
        c.entrySource = source;
        c.callTimeoutMs = 150;
        session = new PluginSession(c, FACTORY, perms, hooks, ui, new PluginStorage(dir), (id, why, idle) -> failure.set(why));
        String error = session.start();
        assertNull(error, error);
        return session;
    }

    private static HookEvent event(HookType t, Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return new HookEvent(t, m);
    }

    @Test
    public void observerReceivesData() {
        start("vg.on('onMessageReceived', function (e) { vg.storage.set('last', e.data.text); });",
                "message.read", "storage.local");
        hooks.dispatch(event(HookType.MESSAGE_RECEIVED, "text", "hi ☃"));
        assertEquals("hi ☃", new PluginStorage(dir).get("last").replace("\"", ""));
    }

    @Test
    public void cancellableHookCancels() {
        start("vg.on('onMessageSendRequested', function (e) { if (e.data.text === 'no') e.cancel(); });",
                "message.send.intercept");
        HookEvent no = event(HookType.MESSAGE_SEND_REQUESTED, "text", "no");
        HookEvent yes = event(HookType.MESSAGE_SEND_REQUESTED, "text", "yes");
        hooks.dispatch(no);
        hooks.dispatch(yes);
        assertTrue(no.isCancelled());
        assertFalse(yes.isCancelled());
    }

    @Test
    public void registrationWithoutPermissionIsRefused() {
        PluginSession s = start("var r = 'none'; try { vg.on('onMessageReceived', function () {}); }"
                + "catch (e) { r = String(e.message); } vg.log('info', r);");
        assertTrue(s.logLines().get(0), s.logLines().get(0).contains("does not hold 'message.read'"));
        assertFalse(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
    }

    @Test
    public void storageNeedsPermission() {
        PluginSession s = start("try { vg.storage.get('k'); vg.log('info', 'allowed'); }"
                + "catch (e) { vg.log('info', 'denied'); }");
        assertEquals("info: denied", s.logLines().get(0));
    }

    @Test
    public void handlerExceptionIsIsolated() {
        start("vg.on('onMessageReceived', function () { throw new Error('boom'); });", "message.read");
        hooks.dispatch(event(HookType.MESSAGE_RECEIVED, "text", "a"));
        assertTrue(session.isRunning());
        for (HookRegistry.Registration r : hooks.getRegistrations(HookType.MESSAGE_RECEIVED)) {
            assertEquals(1, r.getFailures());
        }
    }

    @Test
    public void infiniteLoopKillsTheSessionAndRemovesItsHooks() {
        start("vg.on('onMessageReceived', function () { for (;;) {} });", "message.read");
        hooks.dispatch(event(HookType.MESSAGE_RECEIVED, "text", "a"));
        assertFalse(session.isRunning());
        assertNotNull(failure.get());
        assertTrue(failure.get(), failure.get().contains("timed out"));
        assertFalse(hooks.hasHandlers(HookType.MESSAGE_RECEIVED));
    }

    @Test
    public void menuActionIsDeclaredAndClickReachesThePlugin() {
        PluginSession s = start("vg.registerMenuAction({id: 'copy', title: 'Copy plus', target: 'message',"
                + " onClick: function (c) { vg.log('info', 'clicked ' + c.messageId); }});", "ui.menu");
        assertEquals(1, ui.list("message").size());
        assertEquals("Copy plus", ui.list("message").get(0).title);
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("messageId", 42);
        s.action("copy", ctx);
        assertEquals("info: clicked 42", s.logLines().get(0));
        s.stop();
        assertEquals(0, ui.list("message").size());
    }

    @Test
    public void uiExtensionContributesItems() {
        start("vg.on('onMessageActionMenu', function (e) { e.contribute({title: 'x'}); });", "ui.menu");
        HookEvent e = event(HookType.MESSAGE_ACTION_MENU, "messageId", 1);
        hooks.dispatch(e);
        assertEquals(1, e.getContributions().size());
    }

    @Test
    public void rawHostIsNotReachableAndVgIsFrozen() {
        PluginSession s = start("vg.log('info', typeof __vg_host);"
                + "try { vg.on = 1; } catch (e) {} vg.log('info', typeof vg.on);"
                + "try { globalThis.vg = {}; } catch (e) {} vg.log('info', typeof vg.log);");
        assertEquals("info: undefined", s.logLines().get(0));
        assertEquals("info: function", s.logLines().get(1));
        assertEquals("info: function", s.logLines().get(2));
    }

    @Test
    public void lifecycleAndSettings() {
        PluginSession s = start("vg.lifecycle({onEnable: function () { vg.log('info', 'on ' + vg.apiVersion); },"
                + " onDisable: function () { vg.log('info', 'off'); }});");
        assertNull(s.lifecycle("onEnable", null));
        assertNull(s.lifecycle("onDisable", null));
        assertEquals("info: on 1", s.logLines().get(0));
        assertEquals("info: off", s.logLines().get(1));
    }

    @Test
    public void syntaxErrorInEntryFailsStart() {
        perms.set("p.test", new HashSet<>());
        PluginSession.Config c = new PluginSession.Config();
        c.pluginId = "p.test";
        c.entrySource = "function (";
        session = new PluginSession(c, FACTORY, perms, hooks, ui, new PluginStorage(dir), null);
        assertNotNull(session.start());
    }

    @Test
    public void hooksPerPluginAreCappedAndIdsAreNotReused() {
        PluginSession s = start("var n = 0; try { for (var i = 0; i < 100; i++) { vg.on('onMessageReceived', function () {}); n++; } }"
                + " catch (e) { vg.log('info', n + ' ' + e.message); }", "message.read");
        assertTrue(s.logLines().get(0), s.logLines().get(0).startsWith("info: " + PluginSession.MAX_HOOKS + " "));
        assertEquals(PluginSession.MAX_HOOKS, hooks.getRegistrations(HookType.MESSAGE_RECEIVED).size());
    }

    @Test
    public void logLevelMustBeKnown() {
        PluginSession s = start("try { vg.log('x'.repeat(100000), 'm'); } catch (e) { vg.log('warn', 'refused'); }");
        assertEquals(java.util.Collections.singletonList("warn: refused"), s.logLines());
    }

    @Test
    public void toolbarEntriesNeedTheToolbarPermission() {
        PluginSession s = start("try { vg.registerMenuAction({id: 't', title: 'T', target: 'toolbar', onClick: function () {}}); }"
                + " catch (e) { vg.log('info', e.message); }", "ui.menu");
        assertTrue(s.logLines().get(0), s.logLines().get(0).contains("ui.toolbar"));
        assertTrue(ui.list("toolbar").isEmpty());
    }

    @Test
    public void stoppingAnOldSessionLeavesTheNewOnesRegistrationsAlone() {
        String js = "vg.on('onMessageReceived', function () {});"
                + "vg.registerMenuAction({id: 'm', title: 'M', target: 'chat', onClick: function () {}});";
        PluginSession old = start(js, "message.read", "ui.menu");
        PluginSession.Config c = new PluginSession.Config();
        c.pluginId = "p.test";
        c.entrySource = js;
        PluginSession fresh = new PluginSession(c, FACTORY, perms, hooks, ui, new PluginStorage(dir), null);
        assertNull(fresh.start());
        assertEquals(2, hooks.getRegistrations(HookType.MESSAGE_RECEIVED).size());
        old.stop();
        assertEquals(1, hooks.getRegistrations(HookType.MESSAGE_RECEIVED).size());
        assertEquals(1, ui.list("chat").size());
        fresh.stop();
        assertEquals(0, ui.list("chat").size());
    }

    @Test
    public void stoppedSessionRefusesLateRegistrations() throws Exception {
        PluginSession s = start("", "storage.local");
        s.stop();
        try {
            s.call("storage.set".getBytes(), "{\"key\":\"k\",\"value\":\"1\"}".getBytes());
            org.junit.Assert.fail();
        } catch (IllegalStateException expected) {
        }
        assertNull(new PluginStorage(dir).get("k"));
    }
}
