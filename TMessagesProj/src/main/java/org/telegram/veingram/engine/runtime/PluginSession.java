package org.telegram.veingram.engine.runtime;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.telegram.veingram.engine.PermissionTable;
import org.telegram.veingram.engine.PluginStorage;
import org.telegram.veingram.engine.UiRegistry;
import org.telegram.veingram.hooks.HookEvent;
import org.telegram.veingram.hooks.HookFilter;
import org.telegram.veingram.hooks.HookKind;
import org.telegram.veingram.hooks.HookRegistry;
import org.telegram.veingram.hooks.HookType;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One running plugin: its JavaScript runtime, the hooks and menu entries it registered, and the host bridge it talks
 * through. Every call into the script has a hard deadline; a script that overruns it, runs out of memory or whose
 * runtime dies is stopped for good and everything it registered is removed. A script that merely throws costs its
 * handler a failure (the registry disables a handler after repeated failures) and nothing else.
 */
public final class PluginSession implements NativeRuntime.Host {

    public interface FailureListener {
        /**
         * The session ended without being stopped. `whileIdle`: its sandbox went away between calls (the system often
         * kills a background process for memory), as opposed to failing during one of the plugin's calls.
         */
        void onSessionFailed(String pluginId, String reason, boolean whileIdle);
    }

    public static final int MAX_HOOKS = 64;
    private static final java.util.Set<String> LOG_LEVELS = new java.util.HashSet<>(
            java.util.Arrays.asList("debug", "info", "warn", "error"));

    public static final class Config {
        public String pluginId;
        public String entrySource;
        public int apiVersion = 1;
        public long memoryLimitBytes = 16L * 1024 * 1024;
        public long stackLimitBytes = 512L * 1024;
        public int loadTimeoutMs = 1000;
        public int callTimeoutMs = 200;
        /** Soft limit per handler run; the sandbox round trip is part of it. */
        public long handlerBudgetMs = 150;
        public JsonObject settings = new JsonObject();
    }

    /** The sandbox protocol carries a script in one frame (Frame.MAX_FRAME_BYTES); UTF-8 may take 3 bytes a char. */
    public static final int MAX_ENTRY_CHARS = 80_000;

    private static final Gson GSON = new Gson();

    private final Config config;
    private final PermissionTable permissions;
    private final HookRegistry hooks;
    private final UiRegistry ui;
    private final PluginStorage storage;
    private final FailureListener listener;
    private final AtomicBoolean failed = new AtomicBoolean();
    /** Guarded by itself, with `closed`: nothing is registered once the session is stopped or failed. */
    private final Map<Integer, HookRegistry.Registration> registrations = new HashMap<>();
    private boolean closed;
    private final List<String> logLines = new ArrayList<>();
    private final RuntimeFactory factory;
    private volatile JsRuntime runtime;
    private volatile String failureReason;

    public PluginSession(Config config, RuntimeFactory factory, PermissionTable permissions, HookRegistry hooks,
            UiRegistry ui, PluginStorage storage, FailureListener listener) {
        this.config = config;
        this.factory = factory;
        this.permissions = permissions;
        this.hooks = hooks;
        this.ui = ui;
        this.storage = storage;
        this.listener = listener;
    }

    public String pluginId() {
        return config.pluginId;
    }

    public boolean isRunning() {
        return runtime != null && !failed.get();
    }

    public String failureReason() {
        return failureReason;
    }

    public synchronized List<String> logLines() {
        return new ArrayList<>(logLines);
    }

    /** Loads the prelude and the plugin's script. @return null on success, otherwise why it could not start. */
    public String start() {
        if (runtime != null) {
            return "already started";
        }
        JsRuntime rt;
        try {
            rt = factory.create(config.pluginId, config.memoryLimitBytes, config.stackLimitBytes, this);
        } catch (Exception e) {
            failed.set(true);
            failureReason = "runtime: " + e.getMessage();
            return failureReason;
        }
        runtime = rt;
        rt.setDeathListener(() -> fail("the sandbox process ended", true));
        NativeRuntime.Result r = rt.load(Prelude.source(config.apiVersion), "veingram:prelude", config.loadTimeoutMs);
        if (!r.ok()) {
            return fail("prelude: " + r.message);
        }
        r = rt.call("__vg_set_settings", config.settings.toString(), config.callTimeoutMs);
        if (!r.ok()) {
            return fail("settings: " + r.message);
        }
        if (config.entrySource.length() > MAX_ENTRY_CHARS) {
            return fail("entry: the script is larger than " + MAX_ENTRY_CHARS + " characters");
        }
        r = rt.load(config.entrySource, config.pluginId + ":entry", config.loadTimeoutMs);
        if (!r.ok()) {
            return fail("entry: " + r.message);
        }
        return null;
    }

    /** Runs the plugin's lifecycle function (onEnable, onDisable...). Errors are the plugin's, not the host's. */
    public String lifecycle(String name, Object arg) {
        JsonObject req = new JsonObject();
        req.addProperty("name", name);
        req.add("arg", GSON.toJsonTree(arg));
        invoke("__vg_lifecycle", req.toString());
        return lastError;
    }

    /** A click on a menu entry the plugin declared. */
    public void action(String actionId, Map<String, Object> context) {
        JsonObject req = new JsonObject();
        req.addProperty("id", actionId);
        req.add("context", GSON.toJsonTree(context));
        invoke("__vg_action", req.toString());
    }

    /** Removes everything the plugin registered and frees its runtime. */
    public void stop() {
        failed.set(true); // a stopped session never reports a failure, and refuses what its script still asks
        removeRegistrations();
        JsRuntime rt = runtime;
        runtime = null;
        if (rt != null) {
            rt.close();
        }
    }

    // ---- script -> host ----

    @Override
    public byte[] call(byte[] methodBytes, byte[] argBytes) throws Exception {
        String method = new String(methodBytes, StandardCharsets.UTF_8);
        String text = new String(argBytes, StandardCharsets.UTF_8);
        JsonObject args = text.isEmpty() ? new JsonObject() : JsonParser.parseString(text).getAsJsonObject();
        JsonElement answer = route(method, args);
        return answer == null ? null : answer.toString().getBytes(StandardCharsets.UTF_8);
    }

    private JsonElement route(String method, JsonObject args) throws Exception {
        switch (method) {
            case "log": {
                String level = str(args, "level");
                if (!LOG_LEVELS.contains(level)) {
                    throw new IllegalArgumentException("log level is debug, info, warn or error");
                }
                String message = str(args, "message");
                if (message.length() > 2000) {
                    message = message.substring(0, 2000);
                }
                synchronized (this) {
                    if (logLines.size() >= 200) {
                        logLines.remove(0);
                    }
                    logLines.add(level + ": " + message);
                }
                return null;
            }
            case "hook.register": {
                HookType type = HookType.byJsName(str(args, "hook"));
                if (type == null) {
                    throw new IllegalArgumentException("unknown hook '" + str(args, "hook") + "'");
                }
                int id = args.get("id").getAsInt();
                HookFilter filter = JsonFilter.parse(args.get("filter"));
                synchronized (registrations) {
                    if (closed) {
                        throw new IllegalStateException("the plugin is stopping");
                    }
                    if (registrations.containsKey(id)) {
                        throw new IllegalArgumentException("handler " + id + " is already registered");
                    }
                    if (registrations.size() >= MAX_HOOKS) {
                        throw new IllegalArgumentException("a plugin can register at most " + MAX_HOOKS + " handlers");
                    }
                    HookRegistry.Registration reg = hooks.register(type, config.pluginId,
                            args.get("priority").getAsInt(), filter, event -> dispatch(id, event), config.handlerBudgetMs);
                    registrations.put(id, reg);
                }
                return null;
            }
            case "hook.unregister": {
                HookRegistry.Registration reg;
                synchronized (registrations) {
                    reg = registrations.remove(args.get("id").getAsInt());
                }
                if (reg != null) {
                    reg.unregister();
                }
                return null;
            }
            case "ui.menu.register":
                require(UiRegistry.permissionFor(str(args, "target")));
                synchronized (registrations) {
                    if (closed) {
                        throw new IllegalStateException("the plugin is stopping");
                    }
                    ui.register(config.pluginId, this, args);
                }
                return null;
            case "ui.menu.unregister":
                ui.unregister(config.pluginId, this, str(args, "id"));
                return null;
            case "storage.get": {
                require("storage.local");
                String value = storage.get(str(args, "key"));
                JsonObject o = new JsonObject();
                o.addProperty("found", value != null);
                if (value != null) {
                    o.addProperty("value", value);
                }
                return o;
            }
            case "storage.set":
                require("storage.local");
                storage.set(str(args, "key"), str(args, "value"));
                return null;
            case "storage.remove":
                require("storage.local");
                storage.remove(str(args, "key"));
                return null;
            case "storage.keys":
                require("storage.local");
                return GSON.toJsonTree(storage.keys());
            default:
                throw new IllegalArgumentException("unknown host method '" + method + "'");
        }
    }

    private void require(String permission) {
        if (failed.get()) {
            throw new IllegalStateException("the plugin is stopping");
        }
        if (!permissions.has(config.pluginId, permission)) {
            throw new SecurityException(config.pluginId + " does not hold '" + permission + "'");
        }
    }

    private static String str(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive()) {
            throw new IllegalArgumentException("'" + key + "' is required");
        }
        return e.getAsString();
    }

    // ---- host -> script ----

    private volatile String lastError;

    /** @return the answer text, or null when the call failed (lastError says why; a fatal failure ends the session). */
    private String invoke(String function, String argument) {
        JsRuntime rt = runtime;
        if (rt == null || failed.get()) {
            lastError = "the plugin is not running";
            return null;
        }
        NativeRuntime.Result r = rt.call(function, argument, config.callTimeoutMs);
        if (r.ok()) {
            lastError = null;
            return r.text == null ? "" : r.text;
        }
        lastError = r.message;
        switch (r.status) {
            case NativeRuntime.TIMEOUT:
                fail("timed out (" + config.callTimeoutMs + " ms)");
                break;
            case NativeRuntime.OUT_OF_MEMORY:
                fail("out of memory");
                break;
            case NativeRuntime.DEAD:
                fail("runtime is dead");
                break;
            default:
                break;
        }
        return null;
    }

    private void dispatch(int handlerId, HookEvent event) throws Exception {
        JsonObject req = new JsonObject();
        req.addProperty("id", handlerId);
        req.addProperty("type", event.type.jsName);
        req.add("data", GSON.toJsonTree(event.snapshot()));
        String answer = invoke("__vg_event", req.toString());
        if (answer == null) {
            throw new Exception(lastError == null ? "handler failed" : lastError);
        }
        JsonObject out = JsonParser.parseString(answer).getAsJsonObject();
        HookKind kind = event.type.kind;
        if (out.get("cancelled").getAsBoolean()) {
            event.cancel();
        }
        if (kind == HookKind.TRANSFORM) {
            for (Map.Entry<String, JsonElement> e : out.getAsJsonObject("puts").entrySet()) {
                event.put(e.getKey(), plain(e.getValue()));
            }
        } else if (out.getAsJsonObject("puts").size() > 0) {
            throw new IllegalStateException(event.type.jsName + " cannot change values");
        }
        if (kind == HookKind.UI_EXTENSION) {
            for (JsonElement item : out.getAsJsonArray("items")) {
                event.contribute(GSON.fromJson(item, Object.class));
            }
        } else if (out.getAsJsonArray("items").size() > 0) {
            throw new IllegalStateException(event.type.jsName + " takes no UI items");
        }
    }

    private static Object plain(JsonElement e) {
        if (!e.isJsonPrimitive()) {
            throw new IllegalArgumentException("only strings, numbers and booleans can be put");
        }
        if (e.getAsJsonPrimitive().isBoolean()) {
            return e.getAsBoolean();
        }
        if (e.getAsJsonPrimitive().isNumber()) {
            return e.getAsNumber();
        }
        return e.getAsString();
    }

    private String fail(String reason) {
        return fail(reason, false);
    }

    private String fail(String reason, boolean whileIdle) {
        if (failed.compareAndSet(false, true)) {
            failureReason = reason;
            removeRegistrations();
            JsRuntime rt = runtime;
            if (rt != null) {
                rt.close();
            }
            if (listener != null) {
                listener.onSessionFailed(config.pluginId, reason, whileIdle);
            }
        }
        return reason;
    }

    /** Only this session's own registrations: a newer session of the same plugin may already be running. */
    private void removeRegistrations() {
        synchronized (registrations) {
            closed = true;
            for (HookRegistry.Registration reg : registrations.values()) {
                reg.unregister();
            }
            registrations.clear();
            ui.unregisterSession(this);
        }
    }
}
