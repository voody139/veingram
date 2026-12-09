package org.telegram.veingram.engine.ipc;

import java.io.IOException;

/** A message pipe to the other side of the sandbox connection: Binder on Android, process pipes in the JVM tests. */
public interface Transport {

    interface Listener {
        /** One whole frame as received; delivered on the transport's own thread, in order. */
        void onFrame(byte[] frame);

        /** The connection ended (the other side exited, crashed, or was killed). Called once. */
        void onClosed(String reason);
    }

    void setListener(Listener listener);

    /** @throws IOException the connection is closed, or the frame is larger than Frame.MAX_FRAME_BYTES. */
    void send(byte[] frame) throws IOException;

    /** Ends the connection and terminates the sandbox process as hard as the platform allows. */
    void kill();

    boolean isOpen();
}
