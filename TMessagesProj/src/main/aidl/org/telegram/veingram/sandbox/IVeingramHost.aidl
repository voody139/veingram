package org.telegram.veingram.sandbox;

/**
 * The app's side of a plugin sandbox, called by the sandbox process. One-way: the sandbox never blocks the app's binder
 * threads, and nothing but a byte array crosses (no Bundle, no Parcelable, so no class is unparcelled from the untrusted
 * process). The bytes are one frame of the sandbox protocol (org.telegram.veingram.engine.ipc.Frame).
 */
oneway interface IVeingramHost {
    void frame(in byte[] data);
}
