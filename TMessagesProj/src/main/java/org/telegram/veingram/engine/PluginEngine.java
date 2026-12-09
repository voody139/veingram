package org.telegram.veingram.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.telegram.veingram.engine.runtime.PluginSession;
import org.telegram.veingram.engine.runtime.RuntimeFactory;
import org.telegram.veingram.hooks.HookRegistry;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * The plugin lifecycle, end to end: installed packages (PluginInstaller), what the user granted (PermissionTable,
 * persisted here), running sessions (PluginSession, each with its own sandboxed runtime from the RuntimeFactory), and
 * what failed. There is one engine per app process; the client reaches it through VeingramCore.
 *
 * Rules it keeps:
 * - A newly installed plugin is disabled; enabling it takes an explicit grant, which can only be a subset of what the
 *   manifest asks for. An update that asks for more starts with the old grant, and the rest waits for the user.
 * - A plugin whose sandbox crashes or hangs during its calls is restarted, at most MAX_RESTARTS times in
 *   RESTART_WINDOW_MS; a sandbox that went away between calls (usually the system reclaiming memory) at most
 *   MAX_IDLE_RESTARTS times. After that it
 *   is disabled with the reason kept as its last error.
 * - A plugin that was starting when the app itself died is counted; after MAX_BOOT_FAILURES such starts in a row it
 *   is left disabled.
 * - Everything a stopped or failed session registered (hooks, menu entries) is removed with it.
 *
 * All methods may block (disk, sandbox start): call them off the UI thread.
 */
public final class PluginEngine {

    public static final int MAX_RESTARTS = 3;
    public static final int MAX_IDLE_RESTARTS = 10;
    public static final long RESTART_WINDOW_MS = 10 * 60 * 1000;
    public static final int MAX_BOOT_FAILURES = 2;

    public interface Listener {
        /** Something about the plugin changed (enabled, failed, restarted...). Called on an engine thread. */
        void onPluginChanged(String pluginId);
    }

    /** What the Plugin Manager shows for one plugin. */
    public static final class Status {
        public final InstalledPlugin installed;
        public final PluginManifest manifest;
        public final Set<String> granted;
        /** Asked for by the manifest and not granted. */
        public final Set<String> notGranted;
        public final boolean running;
        public final String lastError;
        public final List<String> log;

        Status(InstalledPlugin installed, PluginManifest manifest, Set<String> granted, Set<String> notGranted,
                boolean running, String lastError, List<String> log) {
            this.installed = installed;
            this.manifest = manifest;
            this.granted = granted;
            this.notGranted = notGranted;
            this.running = running;
            this.lastError = lastError;
            this.log = log;
        }
    }

    private final File root;
    private final PluginInstaller installer;
    private final PluginInstaller.Policy policy;
    private final PermissionTable permissions;
    private final HookRegistry hooks;
    private final UiRegistry ui;
    private final RuntimeFactory runtimes;
    private final int apiVersion;
    private final File grantsFile;
    private final File bootDir;
    private final Map<String, Set<String>> grants = new HashMap<>();
    private final Map<String, PluginSession> sessions = new HashMap<>();
    private final Map<String, String> lastErrors = new HashMap<>();
    private final Map<String, List<Long>> crashes = new HashMap<>();
    private final Map<String, List<Long>> idleDeaths = new HashMap<>();
    private volatile Listener listener;
    private volatile boolean started;

    /** @param root the engine's own directory (packages, data, grants). */
    public PluginEngine(File root, PluginInstaller.Policy policy, PermissionTable permissions, HookRegistry hooks,
            UiRegistry ui, RuntimeFactory runtimes, int apiVersion) throws PackageException {
        this.root = root;
        this.installer = new PluginInstaller(new File(root, "plugins"));
        this.policy = policy;
        this.permissions = permissions;
        this.hooks = hooks;
        this.ui = ui;
        this.runtimes = runtimes;
        this.apiVersion = apiVersion;
        this.grantsFile = new File(root, "grants.json");
        this.bootDir = new File(root, "boot");
        loadGrants();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public PluginInstaller installer() {
        return installer;
    }

    /** Starts every enabled plugin. Once per process. */
    public synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        for (InstalledPlugin p : installer.list()) {
            if (!p.enabled) {
                continue;
            }
            int bootFailures = readBootMarker(p.id);
            if (bootFailures >= MAX_BOOT_FAILURES) {
                disableQuietly(p.id, "the app stopped while starting this plugin " + bootFailures + " times in a row");
                continue;
            }
            startSession(p.id);
        }
    }

    /** Stops every session (app shutdown). Plugins stay enabled for the next start. */
    public synchronized void stopAll() {
        for (PluginSession s : new ArrayList<>(sessions.values())) {
            if (s.isRunning()) {
                s.lifecycle("onUnload", null);
            }
            s.stop();
            permissions.clear(s.pluginId());
        }
        sessions.clear();
        started = false;
    }

    // ---- install, update, remove ---------------------------------------------------------------------------------

    /**
     * Installs or updates. A new plugin is installed disabled. Updating a running plugin restarts it on the new
     * version; if the new version does not start, the previous one is restored and restarted.
     */
    public synchronized InstalledPlugin install(byte[] packageBytes) throws PackageException {
        InstalledPlugin result = installer.install(packageBytes, policy);
        lastErrors.remove(result.id);
        if (result.enabled) {
            stopSession(result.id, true);
            String error = startSession(result.id);
            if (error != null && result.previousVersion != null) {
                installer.rollback(result.id);
                lastErrors.put(result.id, "update to " + result.version + " failed (" + error + "); rolled back");
                startSession(result.id);
                result = installer.get(result.id);
            }
        }
        changed(result.id);
        return result;
    }

    /** Back to the version an update replaced. */
    public synchronized InstalledPlugin rollback(String id) throws PackageException {
        boolean wasRunning = sessions.containsKey(id);
        stopSession(id, true);
        InstalledPlugin result = installer.rollback(id);
        if (wasRunning) {
            startSession(id);
        }
        changed(id);
        return result;
    }

    public synchronized void uninstall(String id) throws PackageException {
        if (installer.get(id) == null) {
            throw new PackageException(PackageException.Code.NOT_INSTALLED, id + " is not installed");
        }
        stopSession(id, true);
        installer.uninstall(id);
        grants.remove(id);
        lastErrors.remove(id);
        crashes.remove(id);
        idleDeaths.remove(id);
        clearBootMarker(id);
        saveGrants();
        changed(id);
    }

    // ---- enable, disable, permissions ----------------------------------------------------------------------------

    /**
     * Grants `grant` and enables the plugin. Enabled dependencies are required; conflicts with enabled plugins refuse.
     * @return null when the plugin is running, otherwise why not (it is left disabled).
     */
    public synchronized String enable(String id, Set<String> grant) throws PackageException {
        InstalledPlugin p = require(id);
        PluginManifest m = installer.manifestOf(id);
        for (String permission : grant) {
            if (!m.permissions.contains(permission)) {
                throw new SecurityException(id + " did not ask for '" + permission + "'");
            }
        }
        String compat = compatibility(m);
        if (compat != null) {
            return compat;
        }
        for (String dep : m.dependencies.keySet()) {
            InstalledPlugin d = installer.get(dep);
            if (d == null || !d.enabled) {
                return "needs " + dep + " to be enabled first";
            }
        }
        for (InstalledPlugin other : installer.list()) {
            if (other.enabled && !other.id.equals(id)) {
                PluginManifest om = installer.manifestOf(other.id);
                if (m.conflicts.contains(other.id) || om.conflicts.contains(id)) {
                    return "conflicts with the enabled plugin " + other.id;
                }
            }
        }
        grants.put(id, new LinkedHashSet<>(grant));
        saveGrants();
        crashes.remove(id);
        idleDeaths.remove(id);
        lastErrors.remove(id);
        clearBootMarker(id);
        if (!p.enabled) {
            installer.setEnabled(id, true);
        }
        stopSession(id, false);
        String error = startSession(id);
        if (error != null) {
            installer.setEnabled(id, false);
            permissions.clear(id);
        }
        changed(id);
        return error;
    }

    /** Stops the plugin and removes all it registered. Refused while an enabled plugin depends on it. */
    public synchronized void disable(String id) throws PackageException {
        require(id);
        for (InstalledPlugin other : installer.list()) {
            if (other.enabled && !other.id.equals(id) && installer.manifestOf(other.id).dependencies.containsKey(id)) {
                throw new PackageException(PackageException.Code.HAS_DEPENDENTS, other.id + " depends on " + id);
            }
        }
        stopSession(id, true);
        installer.setEnabled(id, false);
        changed(id);
    }

    /** Changes the grant of a plugin; a running plugin is restarted so that nothing it registered outlives a revoke. */
    public synchronized String setGrant(String id, Set<String> grant) throws PackageException {
        InstalledPlugin p = require(id);
        if (p.enabled) {
            return enable(id, grant);
        }
        PluginManifest m = installer.manifestOf(id);
        for (String permission : grant) {
            if (!m.permissions.contains(permission)) {
                throw new SecurityException(id + " did not ask for '" + permission + "'");
            }
        }
        grants.put(id, new LinkedHashSet<>(grant));
        saveGrants();
        changed(id);
        return null;
    }

    // ---- what the UI reads ---------------------------------------------------------------------------------------

    public synchronized List<Status> list() {
        List<Status> all = new ArrayList<>();
        for (InstalledPlugin p : installer.list()) {
            all.add(statusOf(p));
        }
        return all;
    }

    public synchronized Status status(String id) {
        InstalledPlugin p = installer.get(id);
        return p == null ? null : statusOf(p);
    }

    public synchronized PluginSession session(String id) {
        return sessions.get(id);
    }

    public long storageBytes(String id) {
        File f = new File(installer.dataDir(id), "storage.json");
        return f.isFile() ? f.length() : 0;
    }

    private Status statusOf(InstalledPlugin p) {
        PluginManifest m;
        try {
            m = installer.manifestOf(p.id);
        } catch (PackageException e) {
            m = null;
        }
        Set<String> granted = grants.containsKey(p.id) ? grants.get(p.id) : Collections.emptySet();
        Set<String> missing = new LinkedHashSet<>();
        if (m != null) {
            missing.addAll(m.permissions);
            missing.removeAll(granted);
        }
        PluginSession s = sessions.get(p.id);
        String error = lastErrors.get(p.id);
        return new Status(p, m, Collections.unmodifiableSet(new LinkedHashSet<>(granted)),
                Collections.unmodifiableSet(missing), s != null && s.isRunning(), error,
                s == null ? Collections.emptyList() : s.logLines());
    }

    // ---- sessions ------------------------------------------------------------------------------------------------

    /** @return null when the session runs, otherwise why it does not (kept as the plugin's last error). */
    private String startSession(String id) {
        InstalledPlugin p = installer.get(id);
        PluginManifest m;
        String source;
        try {
            m = installer.manifestOf(id);
            String compat = compatibility(m);
            if (compat != null) {
                lastErrors.put(id, compat);
                return compat;
            }
            source = new String(FileOps.read(new File(installer.versionDir(id, p.version), m.entry)), StandardCharsets.UTF_8);
        } catch (IOException | PackageException e) {
            String error = "cannot read the plugin: " + e.getMessage();
            lastErrors.put(id, error);
            return error;
        }
        // Only what the manifest of this version still asks for is held, whatever was granted before.
        Set<String> held = new HashSet<>(grants.containsKey(id) ? grants.get(id) : Collections.emptySet());
        held.retainAll(m.permissions);
        permissions.set(id, held);

        PluginSession.Config c = new PluginSession.Config();
        c.pluginId = id;
        c.entrySource = source;
        c.apiVersion = apiVersion;
        PluginSession session = new PluginSession(c, runtimes, permissions, hooks, ui,
                new PluginStorage(installer.dataDir(id)), this::onSessionFailed);
        writeBootMarker(id, readBootMarker(id) + 1);
        String error = session.start();
        if (error == null) {
            error = session.lifecycle("onEnable", null);
        }
        clearBootMarker(id);
        if (error != null) {
            session.stop();
            permissions.clear(id);
            lastErrors.put(id, error);
            return error;
        }
        sessions.put(id, session);
        return null;
    }

    private void stopSession(String id, boolean revoke) {
        PluginSession s = sessions.remove(id);
        if (s != null) {
            if (s.isRunning()) {
                s.lifecycle("onDisable", null);
            }
            s.stop();
        }
        // also covers a session that already failed: its registrations are gone with it, the grant goes here
        hooks.unregisterOwner(id);
        ui.unregisterOwner(id);
        if (revoke) {
            permissions.clear(id);
        }
    }

    /** A sandbox crashed, hung or ran out of memory. The session already removed what it registered. */
    private void onSessionFailed(String id, String reason, boolean whileIdle) {
        // The failing call may be on any thread, possibly inside a hook dispatch: hand off before taking the lock.
        Thread t = new Thread(() -> handleFailure(id, reason, whileIdle), "veingram-recovery");
        t.setDaemon(true);
        t.start();
    }

    private synchronized void handleFailure(String id, String reason, boolean whileIdle) {
        PluginSession s = sessions.get(id);
        if (s == null || s.isRunning()) {
            return; // stopped meanwhile, or already replaced
        }
        sessions.remove(id);
        permissions.clear(id);
        lastErrors.put(id, reason);
        long now = System.currentTimeMillis();
        Map<String, List<Long>> counts = whileIdle ? idleDeaths : crashes;
        int max = whileIdle ? MAX_IDLE_RESTARTS : MAX_RESTARTS;
        List<Long> list = counts.get(id);
        if (list == null) {
            list = new ArrayList<>();
            counts.put(id, list);
        }
        for (java.util.Iterator<Long> it = list.iterator(); it.hasNext(); ) {
            if (now - it.next() > RESTART_WINDOW_MS) {
                it.remove();
            }
        }
        list.add(now);
        InstalledPlugin p = installer.get(id);
        if (p == null || !p.enabled) {
            changed(id);
            return;
        }
        if (list.size() > max) {
            disableQuietly(id, "stopped after " + list.size() + " failures in "
                    + TimeUnit.MILLISECONDS.toMinutes(RESTART_WINDOW_MS) + " minutes; last: " + reason);
        } else {
            String error = startSession(id);
            if (error != null) {
                disableQuietly(id, "restart failed: " + error);
            } else {
                lastErrors.put(id, "restarted after: " + reason);
            }
        }
        changed(id);
    }

    private void disableQuietly(String id, String reason) {
        stopSession(id, true);
        lastErrors.put(id, reason);
        clearBootMarker(id);
        try {
            installer.setEnabled(id, false);
        } catch (PackageException e) {
            lastErrors.put(id, reason + "; and it could not be marked disabled: " + e.getMessage());
        }
    }

    private String compatibility(PluginManifest m) {
        if (m.apiVersion < policy.minApiVersion || m.apiVersion > policy.maxApiVersion || m.apiVersion > apiVersion) {
            return "needs plugin API " + m.apiVersion + "; this client supports " + policy.minApiVersion + ".."
                    + Math.min(policy.maxApiVersion, apiVersion);
        }
        if (SemVer.compare(policy.hostVersion, m.minVersion) < 0) {
            return "needs Veingram " + m.minVersion + " or newer";
        }
        return null;
    }

    private InstalledPlugin require(String id) throws PackageException {
        InstalledPlugin p = installer.get(id);
        if (p == null) {
            throw new PackageException(PackageException.Code.NOT_INSTALLED, id + " is not installed");
        }
        return p;
    }

    private void changed(String id) {
        Listener l = listener;
        if (l != null) {
            l.onPluginChanged(id);
        }
    }

    // ---- persistence ---------------------------------------------------------------------------------------------

    private void loadGrants() {
        if (!grantsFile.isFile()) {
            return;
        }
        try {
            JsonObject o = JsonParser.parseString(new String(FileOps.read(grantsFile), StandardCharsets.UTF_8)).getAsJsonObject();
            for (Map.Entry<String, JsonElement> e : o.entrySet()) {
                Set<String> set = new LinkedHashSet<>();
                for (JsonElement p : e.getValue().getAsJsonArray()) {
                    if (VeingramPermissions.KNOWN.contains(p.getAsString())) {
                        set.add(p.getAsString());
                    }
                }
                grants.put(e.getKey(), set);
            }
        } catch (Exception e) {
            // A damaged grants file grants nothing: every plugin waits for the user again.
            grants.clear();
            grantsFile.renameTo(new File(root, "grants.json.corrupt"));
        }
    }

    private void saveGrants() {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, Set<String>> e : grants.entrySet()) {
            JsonArray a = new JsonArray();
            for (String p : e.getValue()) {
                a.add(p);
            }
            o.add(e.getKey(), a);
        }
        try {
            FileOps.writeAtomically(grantsFile, o.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("the grants could not be saved", e);
        }
    }

    private File bootMarker(String id) {
        return new File(bootDir, id);
    }

    private int readBootMarker(String id) {
        File f = bootMarker(id);
        if (!f.isFile()) {
            return 0;
        }
        try {
            return Integer.parseInt(new String(FileOps.read(f), StandardCharsets.UTF_8).trim());
        } catch (IOException | NumberFormatException e) {
            return MAX_BOOT_FAILURES; // unreadable: treat as a start that never finished
        }
    }

    private void writeBootMarker(String id, int count) {
        try {
            FileOps.writeAtomically(bootMarker(id), Integer.toString(count).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            // Without the marker a start that kills the app is not counted; the start itself still goes ahead.
            lastErrors.put(id, "boot marker not written: " + e.getMessage());
        }
    }

    private void clearBootMarker(String id) {
        File f = bootMarker(id);
        if (f.exists() && !f.delete()) {
            lastErrors.put(id, "boot marker not removed");
        }
    }
}
