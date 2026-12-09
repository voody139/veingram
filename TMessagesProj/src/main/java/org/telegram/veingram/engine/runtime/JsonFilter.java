package org.telegram.veingram.engine.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import org.telegram.veingram.hooks.HookEvent;
import org.telegram.veingram.hooks.HookFilter;

import java.util.Map;

/**
 * A plugin's filter, evaluated by the host (no script runs to decide whether a handler is called). The filter is an
 * object of key to value, or key to a list of accepted values; every key must match the event's data.
 */
public final class JsonFilter {

    public static final int MAX_KEYS = 8;
    public static final int MAX_VALUES = 64;

    private JsonFilter() {
    }

    /** @return null for no filter. @throws IllegalArgumentException the filter is malformed. */
    public static HookFilter parse(JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return null;
        }
        if (!element.isJsonObject()) {
            throw new IllegalArgumentException("a filter is an object of key to value");
        }
        JsonObject filter = element.getAsJsonObject();
        if (filter.size() > MAX_KEYS) {
            throw new IllegalArgumentException("a filter has at most " + MAX_KEYS + " keys");
        }
        for (Map.Entry<String, JsonElement> e : filter.entrySet()) {
            JsonElement v = e.getValue();
            if (v.isJsonArray()) {
                if (v.getAsJsonArray().size() > MAX_VALUES) {
                    throw new IllegalArgumentException("a filter lists at most " + MAX_VALUES + " values per key");
                }
                for (JsonElement item : v.getAsJsonArray()) {
                    requirePrimitive(item);
                }
            } else {
                requirePrimitive(v);
            }
        }
        return event -> matches(filter, event.snapshot());
    }

    public static boolean matches(JsonObject filter, Map<String, Object> data) {
        for (Map.Entry<String, JsonElement> e : filter.entrySet()) {
            Object actual = data.get(e.getKey());
            if (actual == null) {
                return false;
            }
            JsonElement wanted = e.getValue();
            if (wanted.isJsonArray()) {
                boolean any = false;
                JsonArray list = wanted.getAsJsonArray();
                for (JsonElement item : list) {
                    if (same(item.getAsJsonPrimitive(), actual)) {
                        any = true;
                        break;
                    }
                }
                if (!any) {
                    return false;
                }
            } else if (!same(wanted.getAsJsonPrimitive(), actual)) {
                return false;
            }
        }
        return true;
    }

    private static void requirePrimitive(JsonElement e) {
        if (!e.isJsonPrimitive()) {
            throw new IllegalArgumentException("filter values are strings, numbers or booleans");
        }
    }

    private static boolean same(JsonPrimitive wanted, Object actual) {
        if (wanted.isBoolean()) {
            return actual instanceof Boolean && wanted.getAsBoolean() == (Boolean) actual;
        }
        if (wanted.isNumber()) {
            return actual instanceof Number && wanted.getAsBigDecimal().compareTo(
                    new java.math.BigDecimal(actual.toString())) == 0;
        }
        return actual instanceof String && wanted.getAsString().equals(actual);
    }
}
