package org.telegram.veingram.engine;

import org.telegram.veingram.hooks.HookRegistry;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What each owner (a plugin id, or the built-in code) is allowed to do right now. The manifest lists what a plugin asks
 * for; this table holds what the user granted, and it is the only thing the checks consult.
 */
public final class PermissionTable implements HookRegistry.PermissionChecker {

    private final String builtinOwner;
    private final ConcurrentHashMap<String, Set<String>> granted = new ConcurrentHashMap<>();

    /** The built-in owner holds every permission; it runs in the main process under the same checks as the rest. */
    public PermissionTable(String builtinOwner) {
        // A plugin id is [a-z0-9._-] (ManifestParser): an owner with ':' can never be taken by a plugin.
        if (builtinOwner.indexOf(':') < 0) {
            throw new IllegalArgumentException("the built-in owner must contain ':' so that no plugin id can equal it");
        }
        this.builtinOwner = builtinOwner;
    }

    public void set(String ownerId, Set<String> permissions) {
        granted.put(ownerId, Collections.unmodifiableSet(new HashSet<>(permissions)));
    }

    public void clear(String ownerId) {
        granted.remove(ownerId);
    }

    public Set<String> get(String ownerId) {
        Set<String> set = granted.get(ownerId);
        return set == null ? Collections.emptySet() : set;
    }

    @Override
    public boolean has(String ownerId, String permission) {
        if (ownerId.equals(builtinOwner)) {
            return true;
        }
        Set<String> set = granted.get(ownerId);
        return set != null && set.contains(permission);
    }
}
