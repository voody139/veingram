package org.telegram.veingram.engine;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** A plugin's own key/value store, in its data directory. Limits keep one plugin from filling the device. */
public final class PluginStorage {

    public static final int MAX_KEY_BYTES = 128;
    public static final int MAX_VALUE_BYTES = 64 * 1024;
    public static final int MAX_TOTAL_BYTES = 1024 * 1024;
    public static final int MAX_KEYS = 512;

    private final File file;
    private final Map<String, String> values = new TreeMap<>();
    private long totalBytes;

    public PluginStorage(File dataDir) {
        this.file = new File(dataDir, "storage.json");
        load();
    }

    public synchronized String get(String key) {
        return values.get(key);
    }

    public synchronized List<String> keys() {
        return new ArrayList<>(values.keySet());
    }

    public synchronized void set(String key, String value) throws IOException {
        int keyBytes = key.getBytes(StandardCharsets.UTF_8).length;
        int valueBytes = value.getBytes(StandardCharsets.UTF_8).length;
        if (key.isEmpty() || keyBytes > MAX_KEY_BYTES) {
            throw new IllegalArgumentException("a storage key is 1 to " + MAX_KEY_BYTES + " bytes");
        }
        if (valueBytes > MAX_VALUE_BYTES) {
            throw new IllegalArgumentException("a storage value is at most " + MAX_VALUE_BYTES + " bytes");
        }
        String old = values.get(key);
        long newTotal = totalBytes - (old == null ? 0 : sizeOf(key, old)) + keyBytes + valueBytes;
        if (newTotal > MAX_TOTAL_BYTES) {
            throw new IllegalArgumentException("the plugin's storage is full (" + MAX_TOTAL_BYTES + " bytes)");
        }
        if (old == null && values.size() >= MAX_KEYS) {
            throw new IllegalArgumentException("a plugin can keep at most " + MAX_KEYS + " keys");
        }
        values.put(key, value);
        totalBytes = newTotal;
        save();
    }

    public synchronized void remove(String key) throws IOException {
        String old = values.remove(key);
        if (old != null) {
            totalBytes -= sizeOf(key, old);
            save();
        }
    }

    private static long sizeOf(String key, String value) {
        return key.getBytes(StandardCharsets.UTF_8).length + value.getBytes(StandardCharsets.UTF_8).length;
    }

    private void load() {
        if (!file.isFile()) {
            return;
        }
        try {
            JsonObject o = JsonParser.parseString(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8))
                    .getAsJsonObject();
            for (Map.Entry<String, JsonElement> e : o.entrySet()) {
                String value = e.getValue().getAsString();
                values.put(e.getKey(), value);
                totalBytes += sizeOf(e.getKey(), value);
            }
        } catch (Exception e) {
            // a damaged file is set aside and the plugin starts with an empty store
            values.clear();
            totalBytes = 0;
            file.renameTo(new File(file.getParentFile(), "storage.json.corrupt"));
        }
    }

    private void save() throws IOException {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, String> e : values.entrySet()) {
            o.addProperty(e.getKey(), e.getValue());
        }
        File parent = file.getParentFile();
        if (parent != null) {
            Files.createDirectories(parent.toPath());
        }
        File tmp = new File(parent, "storage.json.tmp");
        Files.write(tmp.toPath(), o.toString().getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }
}
