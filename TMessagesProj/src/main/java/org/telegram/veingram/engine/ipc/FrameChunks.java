package org.telegram.veingram.engine.ipc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Frames over Binder in pieces of at most CHUNK_BYTES. A one-way transaction takes room in the receiving process's
 * asynchronous Binder buffer (half of its 1 MB, shared with everything else calling it), so no single transaction
 * carries a whole 256 KB frame. Each piece is one flag byte (1 = the frame's last piece) and the payload; pieces
 * arrive in order (one-way calls to one binder are delivered one at a time, in order).
 */
public final class FrameChunks {

    public static final int CHUNK_BYTES = 32 * 1024;

    private FrameChunks() {
    }

    public static List<byte[]> split(byte[] frame) {
        List<byte[]> pieces = new ArrayList<>();
        int offset = 0;
        do {
            int length = Math.min(CHUNK_BYTES - 1, frame.length - offset);
            byte[] piece = new byte[length + 1];
            piece[0] = (byte) (offset + length == frame.length ? 1 : 0);
            System.arraycopy(frame, offset, piece, 1, length);
            pieces.add(piece);
            offset += length;
        } while (offset < frame.length);
        return pieces;
    }

    /** Puts pieces back together, refusing anything over Frame.MAX_FRAME_BYTES. Not thread-safe: one per direction. */
    public static final class Assembler {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        /** @return the whole frame when `piece` was its last, else null. @throws IOException a malformed piece. */
        public byte[] add(byte[] piece) throws IOException {
            if (piece == null || piece.length == 0 || piece.length > CHUNK_BYTES || (piece[0] & ~1) != 0) {
                throw new IOException("malformed frame piece");
            }
            if (buffer.size() + piece.length - 1 > Frame.MAX_FRAME_BYTES) {
                throw new IOException("frame too large");
            }
            buffer.write(piece, 1, piece.length - 1);
            if (piece[0] == 0) {
                return null;
            }
            byte[] frame = buffer.toByteArray();
            buffer.reset();
            return frame;
        }
    }
}
