package org.telegram.veingram.engine;

/** One row of the installed-plugins registry. */
public final class InstalledPlugin {

    public final String id;
    public final String version;
    /** The version an update replaced, kept for rollback; null when there is none. */
    public final String previousVersion;
    public final boolean enabled;
    /** Id of the key the package was signed with; null for an unsigned package installed in developer mode. */
    public final String signedBy;
    public final long installedAt;

    InstalledPlugin(String id, String version, String previousVersion, boolean enabled, String signedBy, long installedAt) {
        this.id = id;
        this.version = version;
        this.previousVersion = previousVersion;
        this.enabled = enabled;
        this.signedBy = signedBy;
        this.installedAt = installedAt;
    }

    InstalledPlugin withEnabled(boolean value) {
        return new InstalledPlugin(id, version, previousVersion, value, signedBy, installedAt);
    }
}
