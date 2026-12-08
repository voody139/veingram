package org.telegram.veingram.engine;

import java.util.Map;
import java.util.Set;

public final class PluginManifest {

    public final String id;
    public final String name;
    public final String version;
    public final String author;
    public final String description;
    public final int apiVersion;
    public final String minVersion;
    public final String entry;
    public final Set<String> permissions;
    /** Plugin id to the lowest version of it this plugin works with. */
    public final Map<String, String> dependencies;
    /** Ids of plugins this one cannot run next to. */
    public final Set<String> conflicts;

    PluginManifest(String id, String name, String version, String author, String description, int apiVersion,
            String minVersion, String entry, Set<String> permissions, Map<String, String> dependencies,
            Set<String> conflicts) {
        this.id = id;
        this.name = name;
        this.version = version;
        this.author = author;
        this.description = description;
        this.apiVersion = apiVersion;
        this.minVersion = minVersion;
        this.entry = entry;
        this.permissions = permissions;
        this.dependencies = dependencies;
        this.conflicts = conflicts;
    }
}
