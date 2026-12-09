package org.telegram.veingram.engine.ipc;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Frames over a pair of byte streams: the JVM tests' stand-in for Binder, between real processes. Frames travel in
 * FrameChunks pieces, as over Binder; each piece is length-prefixed on the stream.
 */
public final class StreamTransport implements Transport {

    private final DataInputStream in;
    private final DataOutputStream out;
    private final Runnable killAction;
    private final Object lock = new Object();
    private volatile Listener listener;
    private boolean readerStarted;
    private volatile boolean open = true;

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
        FrameChunks.Assembler assembler = new FrameChunks.Assembler();
        try {
            while (true) {
                int length = in.readInt();
                if (length < 0 || length > FrameChunks.CHUNK_BYTES) {
                    reason = "piece length " + length;
                    kill();
                    break;
                }
                byte[] piece = new byte[length];
                in.readFully(piece);
                byte[] whole = assembler.add(piece);
                if (whole != null) {
                    listener.onFrame(whole);
                }
            }
        } catch (EOFException e) {
            // normal end
        } catch (IOException e) {
            reason = String.valueOf(e);
            kill();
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
                for (byte[] piece : FrameChunks.split(frame)) {
                    out.writeInt(piece.length);
                    out.write(piece);
                }
                out.flush();
            } catch (IOException e) {
                open = false;
                throw e;
            }
        }
    }

    /** Raw bytes, for tests of a sandbox that breaks the protocol. */
    void sendRawPiece(byte[] piece) throws IOException {
        synchronized (out) {
            out.writeInt(piece.length);
            out.write(piece);
            out.flush();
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
