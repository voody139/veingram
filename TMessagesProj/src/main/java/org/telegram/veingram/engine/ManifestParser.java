package org.telegram.veingram.engine;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import org.telegram.veingram.engine.PackageException.Code;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Reads and validates manifest.json. Anything off the schema is an error, nothing is guessed. */
public final class ManifestParser {

    public static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final Pattern ID = Pattern.compile("^[a-z0-9]+(\\.[a-z0-9][a-z0-9_-]*)+$");

    private ManifestParser() {
    }

    /** Ids a third-party plugin may not take (Veingram's and Telegram's own namespaces). */
    public static boolean isReserved(String id) {
        return id.equals("veingram") || id.startsWith("veingram.") || id.startsWith("org.telegram.");
    }

    public static PluginManifest parse(byte[] json) throws PackageException {
        if (json.length > MAX_MANIFEST_BYTES) {
            throw bad("manifest.json is larger than " + MAX_MANIFEST_BYTES + " bytes");
        }
        JsonObject o;
        try {
            JsonElement root = JsonParser.parseString(new String(json, StandardCharsets.UTF_8));
            if (!root.isJsonObject()) {
                throw bad("manifest.json is not an object");
            }
            o = root.getAsJsonObject();
        } catch (JsonParseException e) {
            throw new PackageException(Code.INVALID_MANIFEST, "manifest.json is not valid JSON", e);
        }

        String id = string(o, "id", true, 100);
        if (!ID.matcher(id).matches()) {
            throw bad("id '" + id + "' is not a reverse-domain id in lower case, e.g. com.example.tools");
        }
        if (isReserved(id)) {
            throw bad("id '" + id + "' is reserved for Veingram's own code");
        }
        String name = string(o, "name", true, 60);
        String version = string(o, "version", true, 32);
        if (!SemVer.isValid(version)) {
            throw bad("version '" + version + "' is not major.minor.patch");
        }
        String author = string(o, "author", false, 100);
        String description = string(o, "description", false, 500);
        int apiVersion = integer(o, "api_version");
        String minVersion = o.has("min_version") ? string(o, "min_version", true, 32) : "0.0.0";
        if (!SemVer.isValid(minVersion)) {
            throw bad("min_version '" + minVersion + "' is not major.minor.patch");
        }
        String entry = string(o, "entry", true, PackagePaths.MAX_PATH_LENGTH);
        if (!PackagePaths.isSafe(entry) || !entry.endsWith(".js") || entry.startsWith("META-INF/")) {
            throw bad("entry '" + entry + "' must be a .js file inside the package");
        }

        Set<String> permissions = stringSet(o, "permissions", 64);
        for (String permission : permissions) {
            if (!VeingramPermissions.KNOWN.contains(permission)) {
                throw bad("unknown permission '" + permission + "'");
            }
        }
        Set<String> conflicts = stringSet(o, "conflicts", 64);
        for (String other : conflicts) {
            if (!ID.matcher(other).matches() || other.equals(id)) {
                throw bad("conflicts entry '" + other + "' is not another plugin id");
            }
        }
        Map<String, String> dependencies = new LinkedHashMap<>();
        if (o.has("dependencies")) {
            if (!o.get("dependencies").isJsonObject()) {
                throw bad("dependencies must be an object of id to minimum version");
            }
            JsonObject deps = o.getAsJsonObject("dependencies");
            if (deps.size() > 64) {
                throw bad("too many dependencies");
            }
            for (Map.Entry<String, JsonElement> dep : deps.entrySet()) {
                String depId = dep.getKey();
                if (!ID.matcher(depId).matches() || depId.equals(id)) {
                    throw bad("dependency '" + depId + "' is not another plugin id");
                }
                JsonElement value = dep.getValue();
                if (!isString(value) || !SemVer.isValid(value.getAsString())) {
                    throw bad("dependency '" + depId + "' needs a version major.minor.patch");
                }
                dependencies.put(depId, value.getAsString());
            }
        }
        return new PluginManifest(id, name, version, author, description, apiVersion, minVersion, entry,
                Collections.unmodifiableSet(permissions), Collections.unmodifiableMap(dependencies),
                Collections.unmodifiableSet(conflicts));
    }

    private static boolean isString(JsonElement e) {
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString();
    }

    private static String string(JsonObject o, String key, boolean required, int maxLength) throws PackageException {
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull()) {
            if (required) {
                throw bad("'" + key + "' is required");
            }
            return null;
        }
        if (!isString(e)) {
            throw bad("'" + key + "' must be a string");
        }
        String value = e.getAsString();
        if (required && value.trim().isEmpty()) {
            throw bad("'" + key + "' is empty");
        }
        if (value.length() > maxLength) {
            throw bad("'" + key + "' is longer than " + maxLength);
        }
        return value;
    }

    private static int integer(JsonObject o, String key) throws PackageException {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
            throw bad("'" + key + "' must be an integer");
        }
        JsonPrimitive p = e.getAsJsonPrimitive();
        double d = p.getAsDouble();
        if (d != Math.rint(d) || d < 1 || d > 1000) {
            throw bad("'" + key + "' must be a whole number from 1 to 1000");
        }
        return (int) d;
    }

    private static Set<String> stringSet(JsonObject o, String key, int max) throws PackageException {
        Set<String> result = new LinkedHashSet<>();
        JsonElement e = o.get(key);
        if (e == null) {
            return result;
        }
        if (!e.isJsonArray()) {
            throw bad("'" + key + "' must be an array of strings");
        }
        if (e.getAsJsonArray().size() > max) {
            throw bad("'" + key + "' has more than " + max + " entries");
        }
        for (JsonElement item : e.getAsJsonArray()) {
            if (!isString(item)) {
                throw bad("'" + key + "' must hold strings only");
            }
            result.add(item.getAsString());
        }
        return result;
    }

    private static PackageException bad(String message) {
        return new PackageException(Code.INVALID_MANIFEST, message);
    }
}
