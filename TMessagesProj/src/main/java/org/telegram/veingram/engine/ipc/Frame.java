package org.telegram.veingram.engine.ipc;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * One message of the sandbox protocol. Both sides of the connection are decoded strictly: a frame that is too large,
 * truncated, has trailing bytes or an unknown type is a protocol violation, and the side that receives it ends the
 * connection. (The sandbox process is not trusted, so the app's side never assumes a frame is well-formed.)
 */
public final class Frame {

    /** App to sandbox. */
    public static final byte CREATE = 1;   // a = memory limit, b = stack limit
    public static final byte LOAD = 2;     // a = timeout ms; fields: name, source
    public static final byte CALL = 3;     // a = timeout ms; fields: function, argument
    public static final byte HOST_REPLY = 4; // id = the host call; a = 1 ok / 0 error; fields: answer (null = none) or message
    public static final byte CLOSE = 5;
    /** Sandbox to app. */
    public static final byte RESULT = 11;  // id = the request; a = status; fields: text (null = none), message (null = none)
    public static final byte HOST_CALL = 12; // id = the host call; fields: method, args
    public static final byte READY = 13;

    /** The largest frame either side accepts (a Binder transaction buffer is 1 MB and shared by the whole process). */
    public static final int MAX_FRAME_BYTES = 256 * 1024;
    private static final int MAX_FIELDS = 4;

    public final byte type;
    public final int id;
    public final long a;
    public final long b;
    private final byte[][] fields;

    public Frame(byte type, int id, long a, long b, byte[]... fields) {
        this.type = type;
        this.id = id;
        this.a = a;
        this.b = b;
        this.fields = fields;
    }

    public byte[] field(int index) {
        return index < fields.length ? fields[index] : null;
    }

    public int fieldCount() {
        return fields.length;
    }

    /** @throws IOException the frame is larger than MAX_FRAME_BYTES. */
    public byte[] encode() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(type);
        out.writeInt(id);
        out.writeLong(a);
        out.writeLong(b);
        out.writeByte(fields.length);
        for (byte[] f : fields) {
            if (f == null) {
                out.writeInt(-1);
            } else {
                out.writeInt(f.length);
                out.write(f);
            }
            if (bytes.size() > MAX_FRAME_BYTES) {
                throw new IOException("message too large (limit " + MAX_FRAME_BYTES + " bytes)");
            }
        }
        if (bytes.size() > MAX_FRAME_BYTES) {
            throw new IOException("message too large (limit " + MAX_FRAME_BYTES + " bytes)");
        }
        return bytes.toByteArray();
    }

    /** @throws IOException the bytes are not exactly one valid frame. */
    public static Frame decode(byte[] data) throws IOException {
        if (data.length > MAX_FRAME_BYTES) {
            throw new IOException("frame too large");
        }
        ByteBuffer in = ByteBuffer.wrap(data);
        try {
            byte type = in.get();
            if (!(type >= CREATE && type <= CLOSE) && !(type >= RESULT && type <= READY)) {
                throw new IOException("unknown frame type " + type);
            }
            int id = in.getInt();
            long a = in.getLong();
            long b = in.getLong();
            int count = in.get() & 0xff;
            if (count > MAX_FIELDS) {
                throw new IOException("too many fields");
            }
            byte[][] fields = new byte[count][];
            for (int i = 0; i < count; i++) {
                int length = in.getInt();
                if (length == -1) {
                    continue;
                }
                if (length < 0 || length > in.remaining()) {
                    throw new IOException("bad field length");
                }
                fields[i] = new byte[length];
                in.get(fields[i]);
            }
            if (in.hasRemaining()) {
                throw new IOException("trailing bytes");
            }
            return new Frame(type, id, a, b, fields);
        } catch (java.nio.BufferUnderflowException e) {
            throw new IOException("truncated frame");
        }
    }
}
