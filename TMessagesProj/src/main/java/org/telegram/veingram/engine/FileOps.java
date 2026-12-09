package org.telegram.veingram.engine;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * File work for the engine with java.io only: java.nio.file is Android 8+ (API 26), and Veingram runs from Android 6.
 */
public final class FileOps {

    private FileOps() {
    }

    public static byte[] read(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(0, Math.min(file.length(), 1 << 20)));
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    public static void write(File file, byte[] data) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
            out.getFD().sync();
        }
    }

    /** Writes next to the target, then renames over it (rename(2) replaces atomically on one file system). */
    public static void writeAtomically(File file, byte[] data) throws IOException {
        mkdirs(file.getParentFile());
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        write(tmp, data);
        rename(tmp, file);
    }

    public static void mkdirs(File dir) throws IOException {
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("cannot create " + dir);
        }
    }

    /** Replaces a file; a directory target must not exist (delete it first). */
    public static void rename(File from, File to) throws IOException {
        if (!from.renameTo(to)) {
            throw new IOException("cannot move " + from + " to " + to);
        }
    }

    /** Deletes a tree. A symbolic link is removed itself, never followed. */
    public static void deleteTree(File file) throws IOException {
        if (!exists(file)) {
            return;
        }
        if (file.isDirectory() && !isSymlink(file)) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteTree(child);
                }
            }
        }
        if (!file.delete() && exists(file)) {
            throw new IOException("cannot delete " + file);
        }
    }

    public static void deleteQuietly(File file) {
        try {
            deleteTree(file);
        } catch (IOException ignored) {
            // leftovers (staging) are removed at the next start
        }
    }

    /** Exists, a dangling symbolic link included. */
    static boolean exists(File file) {
        return file.exists() || isSymlink(file);
    }

    static boolean isSymlink(File file) {
        try {
            File parent = file.getParentFile();
            File inCanonicalParent = parent == null ? file : new File(parent.getCanonicalFile(), file.getName());
            return !inCanonicalParent.getCanonicalFile().equals(inCanonicalParent.getAbsoluteFile());
        } catch (IOException e) {
            return true; // cannot tell: treat as a link, so it is not descended into
        }
    }
}
