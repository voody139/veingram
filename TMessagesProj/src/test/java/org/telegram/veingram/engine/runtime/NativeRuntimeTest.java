package org.telegram.veingram.engine.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNotNull;

import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Needs the host build of libveingram_js: run jni/veingram/test/run_jni.sh, which sets -Dveingram.jslib. */
public class NativeRuntimeTest {

    private static final long MB = 1024 * 1024;

    @Before
    public void requiresLibrary() {
        assumeNotNull(System.getProperty("veingram.jslib"));
    }

    private static NativeRuntime runtime(NativeRuntime.Host host) {
        return new NativeRuntime(16 * MB, 512 * 1024, host);
    }

    private static final NativeRuntime.Host NO_HOST = (method, args) -> {
        throw new UnsupportedOperationException("no host");
    };

    private static String str(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    @Test
    public void callsAFunctionAndReturnsText() {
        try (NativeRuntime rt = runtime(NO_HOST)) {
            assertTrue(rt.load("function hi(s){ return 'hi ' + s; }", "plugin.js", 1000).ok());
            NativeRuntime.Result r = rt.call("hi", "there", 1000);
            assertTrue(r.message, r.ok());
            assertEquals("hi there", r.text);
        }
    }

    @Test
    public void textSurvivesTheBoundaryIncludingEmojiAndNul() {
        try (NativeRuntime rt = runtime(NO_HOST)) {
            rt.load("function id(s){ return s; }", "plugin.js", 1000);
            String text = "Привет 😀 中文 a\u0000b";
            NativeRuntime.Result r = rt.call("id", text, 1000);
            assertTrue(r.message, r.ok());
            assertEquals(text, r.text);
        }
    }

    @Test
    public void syntaxAndRuntimeErrorsAreReported() {
        try (NativeRuntime rt = runtime(NO_HOST)) {
            NativeRuntime.Result bad = rt.load("function (", "plugin.js", 1000);
            assertEquals(NativeRuntime.EXCEPTION, bad.status);
            assertTrue(bad.message != null && !bad.message.isEmpty());
            rt.load("function t(){ throw new Error('boom'); }", "plugin.js", 1000);
            NativeRuntime.Result r = rt.call("t", "", 1000);
            assertEquals(NativeRuntime.EXCEPTION, r.status);
            assertTrue(r.message, r.message.contains("boom"));
            assertFalse(rt.isDead());
        }
    }

    @Test
    public void hostCallReceivesBytesAndAnswers() {
        List<String> seen = new ArrayList<>();
        try (NativeRuntime rt = runtime((method, args) -> {
            seen.add(str(method) + "|" + str(args));
            return ("ok:" + str(args)).getBytes(StandardCharsets.UTF_8);
        })) {
            rt.load("function f(s){ return __vg_host('storage.get', s); }", "plugin.js", 1000);
            NativeRuntime.Result r = rt.call("f", "ключ 😀", 1000);
            assertEquals("ok:ключ 😀", r.text);
            assertEquals("storage.get|ключ 😀", seen.get(0));
        }
    }

    @Test
    public void hostExceptionBecomesACatchableScriptError() {
        try (NativeRuntime rt = runtime((method, args) -> {
            throw new SecurityException("permission denied: network.fetch");
        })) {
            rt.load("function f(){ try { __vg_host('network.fetch', 'x'); return 'no'; } catch (e) { return String(e); } }",
                    "plugin.js", 1000);
            NativeRuntime.Result r = rt.call("f", "", 1000);
            assertTrue(r.message, r.ok());
            assertTrue(r.text, r.text.contains("permission denied: network.fetch"));
            // and uncaught, it ends the call with that message
            rt.load("function g(){ __vg_host('network.fetch', 'x'); }", "plugin.js", 1000);
            NativeRuntime.Result g = rt.call("g", "", 1000);
            assertEquals(NativeRuntime.EXCEPTION, g.status);
            assertTrue(g.message, g.message.contains("permission denied"));
        }
    }

    @Test
    public void hostReturningNullGivesEmptyText() {
        try (NativeRuntime rt = runtime((method, args) -> null)) {
            rt.load("function f(){ return 'got[' + __vg_host('m', '') + ']'; }", "plugin.js", 1000);
            assertEquals("got[]", rt.call("f", "", 1000).text);
        }
    }

    @Test
    public void infiniteLoopTimesOutAndKillsTheRuntime() {
        try (NativeRuntime rt = runtime(NO_HOST)) {
            rt.load("function spin(){ for(;;){} } function ok(){ return 'ok'; }", "plugin.js", 1000);
            long t0 = System.nanoTime();
            NativeRuntime.Result r = rt.call("spin", "", 150);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertEquals(NativeRuntime.TIMEOUT, r.status);
            assertTrue("took " + ms + " ms", ms < 1500);
            assertTrue(rt.isDead());
            assertEquals(NativeRuntime.DEAD, rt.call("ok", "", 1000).status);
        }
    }

    @Test
    public void memoryLimitIsEnforced() {
        try (NativeRuntime rt = new NativeRuntime(4 * MB, 512 * 1024, NO_HOST)) {
            rt.load("function bomb(){ var a=[]; for(;;){ a.push(new Array(1000).fill(1)); } }", "plugin.js", 1000);
            NativeRuntime.Result r = rt.call("bomb", "", 5000);
            assertEquals(r.message, NativeRuntime.OUT_OF_MEMORY, r.status);
            assertTrue(rt.isDead());
        }
    }

    @Test
    public void closeIsIdempotentAndLaterUseIsRefused() {
        NativeRuntime rt = runtime(NO_HOST);
        rt.load("function f(){ return 'x'; }", "plugin.js", 1000);
        rt.close();
        rt.close();
        assertEquals(NativeRuntime.INVALID, rt.call("f", "", 1000).status);
        assertTrue(rt.isDead());
        assertNull(rt.call("f", "", 1000).text);
    }

    @Test
    public void concurrentCallsAreSerialized() throws Exception {
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger overlap = new AtomicInteger();
        try (NativeRuntime rt = runtime((method, args) -> {
            if (inside.incrementAndGet() > 1) {
                overlap.incrementAndGet();
            }
            Thread.sleep(2);
            inside.decrementAndGet();
            return args;
        })) {
            rt.load("function f(s){ return __vg_host('m', s); }", "plugin.js", 1000);
            Thread[] threads = new Thread[6];
            AtomicInteger good = new AtomicInteger();
            for (int i = 0; i < threads.length; i++) {
                final String arg = "t" + i;
                threads[i] = new Thread(() -> {
                    for (int k = 0; k < 20; k++) {
                        if (arg.equals(rt.call("f", arg, 2000).text)) {
                            good.incrementAndGet();
                        }
                    }
                });
                threads[i].start();
            }
            for (Thread t : threads) {
                t.join();
            }
            assertEquals(0, overlap.get());
            assertEquals(120, good.get());
        }
    }

    @Test
    public void manyRuntimesCreatedAndDestroyed() {
        for (int i = 0; i < 100; i++) {
            try (NativeRuntime rt = runtime(NO_HOST)) {
                rt.load("function f(){ return '" + i + "'; }", "plugin.js", 1000);
                assertEquals(String.valueOf(i), rt.call("f", "", 1000).text);
            }
        }
    }
}
