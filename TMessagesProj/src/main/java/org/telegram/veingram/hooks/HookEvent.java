package org.telegram.veingram.hooks;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a handler receives. The data is plain values (ids, strings, numbers), never client objects: the Telegram session,
 * the network and the account's keys are not reachable from here. What a handler may change depends on the hook's kind.
 */
public final class HookEvent {

    public final HookType type;
    private final Map<String, Object> data;
    private final Set<String> mutableKeys;
    private boolean cancelled;
    private final List<Object> contributions = new ArrayList<>();

    public HookEvent(HookType type, Map<String, Object> data) {
        this(type, data, Collections.emptySet());
    }

    /** `mutableKeys`: the keys a TRANSFORM handler may replace; other keys are read-only. */
    public HookEvent(HookType type, Map<String, Object> data, Set<String> mutableKeys) {
        this.type = type;
        this.data = data == null ? new HashMap<>() : new HashMap<>(data);
        this.mutableKeys = mutableKeys;
    }

    public Object get(String key) {
        return data.get(key);
    }

    public long getLong(String key, long fallback) {
        Object value = data.get(key);
        return value instanceof Number ? ((Number) value).longValue() : fallback;
    }

    public String getString(String key) {
        Object value = data.get(key);
        return value instanceof String ? (String) value : null;
    }

    public Map<String, Object> snapshot() {
        return Collections.unmodifiableMap(new HashMap<>(data));
    }

    /** TRANSFORM hooks only, and only keys the event declared mutable. */
    public void put(String key, Object value) {
        if (type.kind != HookKind.TRANSFORM) {
            throw new IllegalStateException(type.jsName + " is " + type.kind + ": values cannot be changed");
        }
        if (!mutableKeys.contains(key)) {
            throw new IllegalArgumentException(type.jsName + ": key '" + key + "' is read-only");
        }
        data.put(key, value);
    }

    /** CANCELLABLE hooks only. */
    public void cancel() {
        if (type.kind != HookKind.CANCELLABLE) {
            throw new IllegalStateException(type.jsName + " is " + type.kind + ": it cannot be cancelled");
        }
        cancelled = true;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    /** UI_EXTENSION hooks only: a description of an item (the client builds the view itself). */
    public void contribute(Object item) {
        if (type.kind != HookKind.UI_EXTENSION) {
            throw new IllegalStateException(type.jsName + " is " + type.kind + ": it takes no UI items");
        }
        contributions.add(item);
    }

    public List<Object> getContributions() {
        return Collections.unmodifiableList(contributions);
    }
}
