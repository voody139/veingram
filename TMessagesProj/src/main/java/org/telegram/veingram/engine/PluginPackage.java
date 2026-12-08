package org.telegram.veingram.engine;

import org.telegram.veingram.engine.PackageException.Code;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * A `.veingram` file read into memory and checked for structure: sizes, paths, duplicates, manifest, entry file. Nothing
 * is written to disk and nothing runs. Signatures are checked separately (SignatureVerifier).
 */
public final class PluginPackage {

    public static final int MAX_PACKAGE_BYTES = 8 * 1024 * 1024;
    public static final int MAX_ENTRIES = 512;
    public static final long MAX_ENTRY_BYTES = 4L * 1024 * 1024;
    public static final long MAX_TOTAL_BYTES = 16L * 1024 * 1024;
    public static final String MANIFEST = "manifest.json";
    public static final String META_DIR = "META-INF/";

    public final PluginManifest manifest;
    private final Map<String, byte[]> files;

    private PluginPackage(PluginManifest manifest, Map<String, byte[]> files) {
        this.manifest = manifest;
        this.files = files;
    }

    /** Every file in the package (META-INF included), by path. */
    public Map<String, byte[]> files() {
        return Collections.unmodifiableMap(files);
    }

    public static PluginPackage read(byte[] zip) throws PackageException {
        if (zip == null || zip.length == 0) {
            throw new PackageException(Code.INVALID_ZIP, "the package is empty");
        }
        if (zip.length > MAX_PACKAGE_BYTES) {
            throw new PackageException(Code.TOO_LARGE, "the package is larger than " + MAX_PACKAGE_BYTES + " bytes");
        }
        Map<String, byte[]> files = new LinkedHashMap<>();
        long total = 0;
        int count = 0;
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            byte[] buffer = new byte[8192];
            while ((entry = in.getNextEntry()) != null) {
                if (++count > MAX_ENTRIES) {
                    throw new PackageException(Code.TOO_MANY_ENTRIES, "more than " + MAX_ENTRIES + " entries");
                }
                String name = entry.getName();
                String checked = entry.isDirectory() ? name.substring(0, name.length() - 1) : name;
                if (!PackagePaths.isSafe(checked)) {
                    throw new PackageException(Code.UNSAFE_PATH, "unsafe path in the package: " + name);
                }
                if (entry.isDirectory()) {
                    continue;
                }
                if (files.containsKey(name)) {
                    throw new PackageException(Code.DUPLICATE_ENTRY, "the package lists " + name + " twice");
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                int n;
                while ((n = in.read(buffer)) > 0) {
                    total += n;
                    if (out.size() + n > MAX_ENTRY_BYTES || total > MAX_TOTAL_BYTES) {
                        throw new PackageException(Code.TOO_LARGE, "the package unpacks to more than the limit");
                    }
                    out.write(buffer, 0, n);
                }
                files.put(name, out.toByteArray());
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new PackageException(Code.INVALID_ZIP, "the package is not a valid zip file", e);
        }
        if (count == 0) {
            // ZipInputStream reads data that is not a zip as a zip with no entries
            throw new PackageException(Code.INVALID_ZIP, "the data is not a zip file");
        }
        byte[] manifestBytes = files.get(MANIFEST);
        if (manifestBytes == null) {
            throw new PackageException(Code.MISSING_MANIFEST, "manifest.json is missing");
        }
        PluginManifest manifest = ManifestParser.parse(manifestBytes);
        if (!files.containsKey(manifest.entry)) {
            throw new PackageException(Code.MISSING_ENTRY, "the entry file " + manifest.entry + " is not in the package");
        }
        return new PluginPackage(manifest, files);
    }
}
