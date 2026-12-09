package org.telegram.veingram.sandbox;

import org.telegram.veingram.sandbox.IVeingramHost;

/**
 * A plugin sandbox process (VeingramSandboxService), called by the app. One-way, so a hung sandbox never blocks the
 * caller. `connect` once, first; then frames; `kill` ends the process at once.
 */
oneway interface IVeingramSandbox {
    void connect(IVeingramHost host);
    void frame(in byte[] data);
    void kill();
}
