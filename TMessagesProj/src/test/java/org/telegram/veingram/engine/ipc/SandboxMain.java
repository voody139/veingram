package org.telegram.veingram.engine.ipc;

import java.io.IOException;
import java.io.PrintStream;
import java.util.Random;

/**
 * A sandbox process for the JVM tests: the same SandboxServer the Android service runs, reading frames from stdin and
 * answering on stdout. Modes other than "normal" are deliberately broken sandboxes, to test how the app treats them.
 */
public final class SandboxMain {

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "normal";
        PrintStream realOut = System.out;
        System.setOut(System.err); // nothing but frames may go to the real stdout
        Runnable halt = () -> Runtime.getRuntime().halt(0);
        StreamTransport t = new StreamTransport(System.in, realOut, halt);
        switch (mode) {
            case "normal":
                new SandboxServer(t, halt).start();
                break;
            case "stall": { // works until the first CALL, then never answers: hangs mid-request
                SandboxServer server = new SandboxServer(t, halt);
                server.start();
                t.setListener(new Transport.Listener() {
                    public void onFrame(byte[] f) {
                        try {
                            Frame frame = Frame.decode(f);
                            boolean event = frame.type == Frame.CALL && "__vg_event".equals(new String(frame.field(0)));
                            if (!event) {
                                server.onFrame(f);
                            }
                        } catch (IOException e) {
                            halt.run();
                        }
                    }

                    public void onClosed(String r) {
                        halt.run();
                    }
                });
                break;
            }
            case "silent": // reads, never answers: a hung sandbox
                t.setListener(new Transport.Listener() {
                    public void onFrame(byte[] f) {
                    }

                    public void onClosed(String r) {
                        halt.run();
                    }
                });
                t.send(new Frame(Frame.READY, 0, 0, 0).encode());
                break;
            case "garbage": // answers every frame with bytes that are no frame
                t.setListener(new Transport.Listener() {
                    public void onFrame(byte[] f) {
                        byte[] junk = new byte[40];
                        new Random(1).nextBytes(junk);
                        junk[0] = 99;
                        try {
                            t.send(junk);
                        } catch (IOException e) {
                            halt.run();
                        }
                    }

                    public void onClosed(String r) {
                        halt.run();
                    }
                });
                t.send(new Frame(Frame.READY, 0, 0, 0).encode());
                break;
            case "flood": // answers the first request with a thousand host calls
                t.setListener(new Transport.Listener() {
                    public void onFrame(byte[] f) {
                        try {
                            for (int i = 1; i <= 1000; i++) {
                                t.send(new Frame(Frame.HOST_CALL, i, 0, 0, "log".getBytes(), "{}".getBytes()).encode());
                            }
                        } catch (IOException e) {
                            halt.run();
                        }
                    }

                    public void onClosed(String r) {
                        halt.run();
                    }
                });
                t.send(new Frame(Frame.READY, 0, 0, 0).encode());
                break;
            default:
                throw new IllegalArgumentException(mode);
        }
        Thread.currentThread().join();
    }
}
