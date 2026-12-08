package org.telegram.veingram.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import org.telegram.veingram.engine.PackageException.Code;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Installed plugins on disk:
 * <pre>
 * root/registry.json            what is installed, which version, enabled or not
 * root/&lt;id&gt;/&lt;version&gt;/...      the unpacked package (kept: the current one and the one before it)
 * root/&lt;id&gt;/data/             the plugin's own data, which updates leave alone
 * </pre>
 * A package is checked completely before anything is written; it is unpacked into a staging directory and moved into
 * place, so a failed install leaves no half-installed plugin. New plugins start disabled: the user reviews the
 * permissions first.
 */
public final class PluginInstaller {

    public static final class Policy {
        public TrustStore trust = new TrustStore();
        /** Developer Mode only: install packages without a signature. A package with a wrong signature never installs. */
        public boolean allowUnsigned;
        /** Manual version management: install an older version over a newer one. */
        public boolean allowDowngrade;
        public int minApiVersion = 1;
        public int maxApiVersion = 1;
        public String hostVersion = "1.0.0";
    }

    private static final String REGISTRY = "registry.json";
    private static final String STAGING = ".staging";

    private final Path root;
    private final Map<String, InstalledPlugin> plugins = new LinkedHashMap<>();

    public PluginInstaller(java.io.File rootDir) throws PackageException {
        this.root = rootDir.toPath();
        try {
            Files.createDirectories(root);
            deleteTree(root.resolve(STAGING));
        } catch (IOException e) {
            throw new PackageException(Code.IO, "cannot use " + rootDir, e);
        }
        load();
    }

    public synchronized List<InstalledPlugin> list() {
        return Collections.unmodifiableList(new ArrayList<>(plugins.values()));
    }

    public synchronized InstalledPlugin get(String id) {
        return plugins.get(id);
    }

    public java.io.File versionDir(String id, String version) {
        return root.resolve(id).resolve(version).toFile();
    }

    public java.io.File dataDir(String id) {
        return root.resolve(id).resolve("data").toFile();
    }

    public synchronized InstalledPlugin install(byte[] packageBytes, Policy policy) throws PackageException {
        PluginPackage pkg = PluginPackage.read(packageBytes);
        PluginManifest m = pkg.manifest;

        if (m.apiVersion < policy.minApiVersion || m.apiVersion > policy.maxApiVersion) {
            throw new PackageException(Code.API_UNSUPPORTED, m.id + " needs plugin API " + m.apiVersion
                    + "; this client supports " + policy.minApiVersion + ".." + policy.maxApiVersion);
        }
        if (SemVer.compare(policy.hostVersion, m.minVersion) < 0) {
            throw new PackageException(Code.HOST_TOO_OLD, m.id + " needs Veingram " + m.minVersion + " or newer");
        }
        SignatureVerifier.Result signature = SignatureVerifier.verify(pkg, policy.trust);
        if (signature.status == SignatureVerifier.Status.INVALID) {
            throw new PackageException(Code.SIGNATURE_INVALID, signature.reason);
        }
        if (signature.status == SignatureVerifier.Status.UNSIGNED && !policy.allowUnsigned) {
            throw new PackageException(Code.UNSIGNED_NOT_ALLOWED, "unsigned packages can only be installed in Developer Mode");
        }

        InstalledPlugin current = plugins.get(m.id);
        if (current != null) {
            int cmp = SemVer.compare(m.version, current.version);
            if (cmp == 0) {
                throw new PackageException(Code.ALREADY_INSTALLED, m.id + " " + m.version + " is already installed");
            }
            if (cmp < 0 && !policy.allowDowngrade) {
                throw new PackageException(Code.DOWNGRADE, m.id + " " + current.version + " is installed; "
                        + m.version + " is older");
            }
        }
        for (Map.Entry<String, String> dep : m.dependencies.entrySet()) {
            InstalledPlugin installed = plugins.get(dep.getKey());
            if (installed == null || SemVer.compare(installed.version, dep.getValue()) < 0) {
                throw new PackageException(Code.DEPENDENCY_MISSING, m.id + " needs " + dep.getKey() + " " + dep.getValue()
                        + " or newer");
            }
        }
        for (InstalledPlugin other : plugins.values()) {
            if (other.id.equals(m.id) || !other.enabled) {
                continue;
            }
            PluginManifest otherManifest = readManifest(other);
            if (m.conflicts.contains(other.id) || (otherManifest != null && otherManifest.conflicts.contains(m.id))) {
                throw new PackageException(Code.CONFLICT, m.id + " conflicts with the enabled plugin " + other.id);
            }
        }

        Path staging = root.resolve(STAGING).resolve(m.id + "-" + System.nanoTime());
        Path target = root.resolve(m.id).resolve(m.version);
        boolean placed = false;
        try {
            Files.createDirectories(staging);
            for (Map.Entry<String, byte[]> file : pkg.files().entrySet()) {
                Path dest = staging.resolve(file.getKey()).normalize();
                if (!dest.startsWith(staging)) {
                    throw new PackageException(Code.UNSAFE_PATH, "unsafe path in the package: " + file.getKey());
                }
                Files.createDirectories(dest.getParent());
                Files.write(dest, file.getValue());
            }
            Files.createDirectories(root.resolve(m.id));
            Files.createDirectories(dataDir(m.id).toPath());
            deleteTree(target);
            move(staging, target);
            placed = true;

            String previous = current != null ? current.version : null;
            if (current != null && current.previousVersion != null && !current.previousVersion.equals(m.version)) {
                deleteTree(root.resolve(m.id).resolve(current.previousVersion));
            }
            InstalledPlugin entry = new InstalledPlugin(m.id, m.version, previous, current != null && current.enabled,
                    signature.keyId, System.currentTimeMillis());
            Map<String, InstalledPlugin> updated = new LinkedHashMap<>(plugins);
            updated.put(m.id, entry);
            save(updated);
            plugins.put(m.id, entry);
            return entry;
        } catch (IOException e) {
            if (placed) {
                deleteQuietly(target);
            }
            throw new PackageException(Code.IO, "installing " + m.id + " failed", e);
        } catch (PackageException e) {
            if (placed) {
                deleteQuietly(target);
            }
            throw e;
        } finally {
            deleteQuietly(staging);
        }
    }

    /** Back to the version an update replaced; the version rolled back from becomes the one to go forward to. */
    public synchronized InstalledPlugin rollback(String id) throws PackageException {
        InstalledPlugin current = require(id);
        if (current.previousVersion == null || !Files.isDirectory(root.resolve(id).resolve(current.previousVersion))) {
            throw new PackageException(Code.NO_PREVIOUS_VERSION, id + " has no earlier version to go back to");
        }
        InstalledPlugin entry = new InstalledPlugin(id, current.previousVersion, current.version, current.enabled,
                current.signedBy, System.currentTimeMillis());
        Map<String, InstalledPlugin> updated = new LinkedHashMap<>(plugins);
        updated.put(id, entry);
        save(updated);
        plugins.put(id, entry);
        return entry;
    }

    public synchronized void setEnabled(String id, boolean enabled) throws PackageException {
        InstalledPlugin current = require(id);
        Map<String, InstalledPlugin> updated = new LinkedHashMap<>(plugins);
        updated.put(id, current.withEnabled(enabled));
        save(updated);
        plugins.put(id, updated.get(id));
    }

    /** Removes the plugin, its versions and its data. Refused while another installed plugin depends on it. */
    public synchronized void uninstall(String id) throws PackageException {
        require(id);
        for (InstalledPlugin other : plugins.values()) {
            PluginManifest otherManifest = other.id.equals(id) ? null : readManifest(other);
            if (otherManifest != null && otherManifest.dependencies.containsKey(id)) {
                throw new PackageException(Code.HAS_DEPENDENTS, other.id + " depends on " + id);
            }
        }
        Map<String, InstalledPlugin> updated = new LinkedHashMap<>(plugins);
        updated.remove(id);
        save(updated);
        plugins.remove(id);
        deleteQuietly(root.resolve(id));
    }

    public synchronized PluginManifest manifestOf(String id) throws PackageException {
        PluginManifest manifest = readManifest(require(id));
        if (manifest == null) {
            throw new PackageException(Code.IO, "the manifest of " + id + " cannot be read");
        }
        return manifest;
    }

    private InstalledPlugin require(String id) throws PackageException {
        InstalledPlugin plugin = plugins.get(id);
        if (plugin == null) {
            throw new PackageException(Code.NOT_INSTALLED, id + " is not installed");
        }
        return plugin;
    }

    private PluginManifest readManifest(InstalledPlugin plugin) {
        try {
            return ManifestParser.parse(Files.readAllBytes(root.resolve(plugin.id).resolve(plugin.version)
                    .resolve(PluginPackage.MANIFEST)));
        } catch (IOException | PackageException e) {
            return null;
        }
    }

    // --- registry file -------------------------------------------------------------------------------------------

    private void load() {
        Path file = root.resolve(REGISTRY);
        if (!Files.exists(file)) {
            return;
        }
        try {
            JsonObject o = JsonParser.parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8))
                    .getAsJsonObject();
            for (JsonElement item : o.getAsJsonArray("plugins")) {
                JsonObject p = item.getAsJsonObject();
                String id = p.get("id").getAsString();
                String version = p.get("version").getAsString();
                // an entry whose files are gone is dropped rather than left pointing at nothing
                if (!PackagePaths.isSafe(id) || !SemVer.isValid(version) || !Files.isDirectory(root.resolve(id).resolve(version))) {
                    continue;
                }
                String previous = p.has("previous") && !p.get("previous").isJsonNull() ? p.get("previous").getAsString() : null;
                if (previous != null && (!SemVer.isValid(previous) || !Files.isDirectory(root.resolve(id).resolve(previous)))) {
                    previous = null;
                }
                String signedBy = p.has("signed_by") && !p.get("signed_by").isJsonNull() ? p.get("signed_by").getAsString() : null;
                plugins.put(id, new InstalledPlugin(id, version, previous, p.get("enabled").getAsBoolean(), signedBy,
                        p.get("installed_at").getAsLong()));
            }
        } catch (IOException | JsonParseException | IllegalStateException | NullPointerException | UnsupportedOperationException e) {
            // a damaged registry is set aside and the client starts with no plugins instead of failing to start
            plugins.clear();
            try {
                Files.move(file, root.resolve(REGISTRY + ".corrupt"), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
                // nothing more to do
            }
        }
    }

    private void save(Map<String, InstalledPlugin> state) throws PackageException {
        JsonArray array = new JsonArray();
        for (InstalledPlugin p : state.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("id", p.id);
            o.addProperty("version", p.version);
            if (p.previousVersion != null) {
                o.addProperty("previous", p.previousVersion);
            }
            o.addProperty("enabled", p.enabled);
            if (p.signedBy != null) {
                o.addProperty("signed_by", p.signedBy);
            }
            o.addProperty("installed_at", p.installedAt);
            array.add(o);
        }
        JsonObject file = new JsonObject();
        file.addProperty("format", 1);
        file.add("plugins", array);
        Path tmp = root.resolve(REGISTRY + ".tmp");
        try {
            Files.write(tmp, file.toString().getBytes(StandardCharsets.UTF_8));
            move(tmp, root.resolve(REGISTRY));
        } catch (IOException e) {
            throw new PackageException(Code.IO, "cannot save the plugin registry", e);
        }
    }

    // --- files ---------------------------------------------------------------------------------------------------

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            deleteTree(path);
        } catch (IOException ignored) {
            // leftovers in staging are removed at the next start
        }
    }

    /** Deletes a directory tree without following symbolic links. */
    private static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
