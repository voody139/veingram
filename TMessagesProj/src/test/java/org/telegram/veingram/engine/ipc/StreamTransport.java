package org.telegram.veingram.engine.ipc;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/** Frames over a pair of byte streams (length-prefixed): the JVM tests' stand-in for Binder, between real processes. */
public final class StreamTransport implements Transport {

    private final DataInputStream in;
    private final DataOutputStream out;
    private final Runnable killAction;
    private final Object lock = new Object();
    private Listener listener;
    private boolean readerStarted;
    private volatile boolean open = true;
    private final List<byte[]> early = new ArrayList<>();

    public StreamTransport(InputStream in, OutputStream out, Runnable killAction) {
        this.in = new DataInputStream(in);
        this.out = new DataOutputStream(out);
        this.killAction = killAction;
    }

    @Override
    public void setListener(Listener l) {
        synchronized (lock) {
            listener = l;
            if (!readerStarted) {
                readerStarted = true;
                Thread t = new Thread(this::readLoop, "vg-stream-reader");
                t.setDaemon(true);
                t.start();
            }
        }
    }

    private void readLoop() {
        String reason = "the other side exited";
        try {
            while (true) {
                int length = in.readInt();
                if (length < 0 || length > Frame.MAX_FRAME_BYTES) {
                    reason = "frame length " + length;
                    kill();
                    break;
                }
                byte[] data = new byte[length];
                in.readFully(data);
                listener.onFrame(data);
            }
        } catch (EOFException e) {
            // normal end
        } catch (IOException e) {
            reason = String.valueOf(e);
        }
        open = false;
        listener.onClosed(reason);
    }

    @Override
    public void send(byte[] frame) throws IOException {
        if (frame.length > Frame.MAX_FRAME_BYTES) {
            throw new IOException("message too large (limit " + Frame.MAX_FRAME_BYTES + " bytes)");
        }
        synchronized (out) {
            if (!open) {
                throw new IOException("connection closed");
            }
            try {
                out.writeInt(frame.length);
                out.write(frame);
                out.flush();
            } catch (IOException e) {
                open = false;
                throw e;
            }
        }
    }

    @Override
    public void kill() {
        open = false;
        killAction.run();
    }

    @Override
    public boolean isOpen() {
        return open;
    }
}
