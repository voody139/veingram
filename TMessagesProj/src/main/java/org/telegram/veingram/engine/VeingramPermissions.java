package org.telegram.veingram.engine;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** The permissions a manifest may ask for. A name outside this set makes the manifest invalid. */
public final class VeingramPermissions {

    public static final Set<String> KNOWN = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            // what the hooks require (HookType#permission)
            "app.lifecycle", "chat.events", "message.read", "message.send.intercept",
            "media.events", "media.download.intercept", "notification.events",
            // UI
            "ui.menu", "ui.toolbar", "ui.settings", "ui.theme",
            // actions on the user's behalf, always through the client's own checks
            "chat.actions",
            // plugin-private storage and the clipboard
            "storage.local", "clipboard.read", "clipboard.write",
            // network: only to the hosts the manifest lists, through the client
            "network.fetch")));

    private VeingramPermissions() {
    }
}
