package org.telegram.veingram.engine.ipc;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.IOException;
import java.util.List;
import java.util.Random;

public class FrameChunksTest {

    private static byte[] roundTrip(byte[] frame) throws IOException {
        FrameChunks.Assembler a = new FrameChunks.Assembler();
        List<byte[]> pieces = FrameChunks.split(frame);
        byte[] out = null;
        for (int i = 0; i < pieces.size(); i++) {
            byte[] piece = pieces.get(i);
            if (piece.length > FrameChunks.CHUNK_BYTES) {
                fail("piece too large");
            }
            out = a.add(piece);
            if (i < pieces.size() - 1) {
                assertNull(out);
            }
        }
        return out;
    }

    @Test
    public void splitsAndJoinsAtEverySize() throws IOException {
        Random r = new Random(7);
        int c = FrameChunks.CHUNK_BYTES - 1;
        for (int size : new int[] {0, 1, c - 1, c, c + 1, 2 * c, Frame.MAX_FRAME_BYTES}) {
            byte[] frame = new byte[size];
            r.nextBytes(frame);
            assertArrayEquals("size " + size, frame, roundTrip(frame));
        }
        assertEquals(1, FrameChunks.split(new byte[0]).size());
    }

    @Test
    public void refusesOversizedAndMalformedPieces() {
        FrameChunks.Assembler a = new FrameChunks.Assembler();
        byte[] notLast = new byte[FrameChunks.CHUNK_BYTES];
        try {
            for (int i = 0; i < 20; i++) {
                a.add(notLast);
            }
            fail("a frame over the limit was accepted");
        } catch (IOException expected) {
        }
        for (byte[] bad : new byte[][] {null, new byte[0], {2, 1}, new byte[FrameChunks.CHUNK_BYTES + 1]}) {
            try {
                new FrameChunks.Assembler().add(bad);
                fail();
            } catch (IOException expected) {
            }
        }
    }
}
