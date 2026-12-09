package org.telegram.veingram.engine;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.telegram.veingram.hooks.HookFilter;
import org.telegram.veingram.engine.runtime.JsonFilter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * Menu entries plugins declared. They are data: the client builds the views and decides whether to show an entry, and a
 * click reaches the plugin as an event. Nothing here runs plugin code, so building a menu never waits for a plugin.
 */
public final class UiRegistry {

    public static final Set<String> TARGETS = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("message", "chat", "profile", "main", "settings", "toolbar")));
    public static final int MAX_ACTIONS_PER_PLUGIN = 32;

    /** The permission an entry in `target` needs. @throws IllegalArgumentException unknown target. */
    public static String permissionFor(String target) {
        if (!TARGETS.contains(target)) {
            throw new IllegalArgumentException("unknown menu target '" + target + "'");
        }
        switch (target) {
            case "toolbar":
                return "ui.toolbar";
            case "settings":
                return "ui.settings";
            default:
                return "ui.menu";
        }
    }
    private static final Pattern ID = Pattern.compile("^[a-zA-Z0-9_.-]{1,64}$");

    public static final class MenuAction {
        public final String pluginId;
        public final String id;
        public final String title;
        public final String icon;
        public final String target;
        public final HookFilter filter;
        /** The session that registered it (any object), so that a stopped session removes its own entries only. */
        final Object session;

        MenuAction(String pluginId, Object session, String id, String title, String icon, String target, HookFilter filter) {
            this.pluginId = pluginId;
            this.session = session;
            this.id = id;
            this.title = title;
            this.icon = icon;
            this.target = target;
            this.filter = filter;
        }
    }

    private final CopyOnWriteArrayList<MenuAction> actions = new CopyOnWriteArrayList<>();

    /** @throws IllegalArgumentException the declaration is not valid. */
    public synchronized void register(String pluginId, Object session, JsonObject spec) {
        String id = text(spec, "id", true, 64);
        if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("a menu action id is letters, digits, '_', '.' and '-' (1 to 64)");
        }
        String title = text(spec, "title", true, 60);
        String icon = text(spec, "icon", false, 40);
        String target = text(spec, "target", true, 20);
        if (!TARGETS.contains(target)) {
            throw new IllegalArgumentException("unknown menu target '" + target + "'");
        }
        JsonElement filter = spec.get("filter");
        HookFilter parsed = JsonFilter.parse(filter);
        int own = 0;
        for (MenuAction a : actions) {
            if (a.pluginId.equals(pluginId) && a.session == session) {
                own++;
                if (a.id.equals(id)) {
                    throw new IllegalArgumentException("menu action '" + id + "' is already registered");
                }
            }
        }
        if (own >= MAX_ACTIONS_PER_PLUGIN) {
            throw new IllegalArgumentException("a plugin can register at most " + MAX_ACTIONS_PER_PLUGIN + " menu actions");
        }
        actions.add(new MenuAction(pluginId, session, id, title, icon, target, parsed));
    }

    public synchronized boolean unregister(String pluginId, Object session, String id) {
        for (MenuAction a : actions) {
            if (a.pluginId.equals(pluginId) && a.session == session && a.id.equals(id)) {
                return actions.remove(a);
            }
        }
        return false;
    }

    public synchronized int unregisterSession(Object session) {
        int removed = 0;
        for (MenuAction a : actions) {
            if (a.session == session && actions.remove(a)) {
                removed++;
            }
        }
        return removed;
    }

    public synchronized int unregisterOwner(String pluginId) {
        int removed = 0;
        for (Iterator<MenuAction> it = actions.iterator(); it.hasNext(); ) {
            MenuAction a = it.next();
            if (a.pluginId.equals(pluginId) && actions.remove(a)) {
                removed++;
            }
        }
        return removed;
    }

    public List<MenuAction> list(String target) {
        List<MenuAction> result = new ArrayList<>();
        for (MenuAction a : actions) {
            if (a.target.equals(target)) {
                result.add(a);
            }
        }
        return result;
    }

    private static String text(JsonObject o, String key, boolean required, int max) {
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull()) {
            if (required) {
                throw new IllegalArgumentException("'" + key + "' is required");
            }
            return null;
        }
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("'" + key + "' must be a string");
        }
        String value = e.getAsString();
        if (value.isEmpty() && required || value.length() > max) {
            throw new IllegalArgumentException("'" + key + "' must be 1 to " + max + " characters");
        }
        return value;
    }
}
