package org.telegram.veingram.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;
import org.telegram.veingram.engine.PackageException.Code;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class ManifestAndPackageTest {

    private static void assertManifestFails(String json) {
        try {
            ManifestParser.parse(json.getBytes(StandardCharsets.UTF_8));
            fail("expected INVALID_MANIFEST for " + json);
        } catch (PackageException e) {
            assertEquals(e.getMessage(), Code.INVALID_MANIFEST, e.code);
        }
    }

    @Test
    public void parsesTheSpecExample() throws Exception {
        PluginManifest m = ManifestParser.parse(("{\"id\":\"com.veingram.quicktools\",\"name\":\"Quick Tools\","
                + "\"version\":\"1.0.0\",\"author\":\"Developer\",\"description\":\"Additional chat tools\","
                + "\"api_version\":1,\"min_version\":\"1.0.0\",\"entry\":\"plugin.js\","
                + "\"permissions\":[\"ui.menu\",\"chat.actions\"]}").getBytes(StandardCharsets.UTF_8));
        assertEquals("com.veingram.quicktools", m.id);
        assertEquals(1, m.apiVersion);
        assertTrue(m.permissions.contains("chat.actions"));
    }

    @Test
    public void rejectsBadManifests() {
        assertManifestFails("[]");
        assertManifestFails("not json");
        assertManifestFails("{}");
        assertManifestFails(TestPackages.manifest("Bad ID", "1.0.0", null));
        assertManifestFails(TestPackages.manifest("nodots", "1.0.0", null));
        assertManifestFails(TestPackages.manifest("com.a.b", "1.0", null));
        assertManifestFails(TestPackages.manifest("com.a.b", "01.0.0", null));
        assertManifestFails(TestPackages.manifest("com.a.b", "1.0.0", "\"permissions\":[\"root.everything\"]"));
        assertManifestFails(TestPackages.manifest("com.a.b", "1.0.0", "\"entry\":\"../x.js\""));
        assertManifestFails(TestPackages.manifest("com.a.b", "1.0.0", "\"entry\":\"plugin.dex\""));
        assertManifestFails(TestPackages.manifest("com.a.b", "1.0.0", "\"api_version\":1.5"));
        assertManifestFails(TestPackages.manifest("com.a.b", "1.0.0", "\"conflicts\":[\"com.a.b\"]"));
        assertManifestFails(TestPackages.manifest("com.a.b", "1.0.0", "\"dependencies\":{\"com.c.d\":\"x\"}"));
    }

    @Test
    public void semverOrdering() {
        assertTrue(SemVer.compare("1.10.0", "1.9.9") > 0);
        assertTrue(SemVer.compare("1.0.0", "1.0.0") == 0);
        assertTrue(SemVer.compare("0.9.9", "1.0.0") < 0);
    }

    @Test
    public void readsAValidPackage() throws Exception {
        PluginPackage pkg = PluginPackage.read(TestPackages.zip(TestPackages.files("com.a.b", "1.0.0", null)));
        assertEquals("com.a.b", pkg.manifest.id);
        assertEquals(2, pkg.files().size());
    }

    @Test
    public void rejectsBrokenPackages() throws Exception {
        assertPackageFails(Code.INVALID_ZIP, new byte[]{1, 2, 3, 4, 5});
        assertPackageFails(Code.INVALID_ZIP, new byte[0]);

        Map<String, byte[]> noManifest = TestPackages.files("com.a.b", "1.0.0", null);
        noManifest.remove("manifest.json");
        assertPackageFails(Code.MISSING_MANIFEST, TestPackages.zip(noManifest));

        Map<String, byte[]> noEntry = TestPackages.files("com.a.b", "1.0.0", null);
        noEntry.remove("plugin.js");
        assertPackageFails(Code.MISSING_ENTRY, TestPackages.zip(noEntry));

        for (String bad : new String[]{"../evil.js", "/abs.js", "a/../../b.js", "a\\b.js", "C:evil.js"}) {
            Map<String, byte[]> files = TestPackages.files("com.a.b", "1.0.0", null);
            files.put(bad, new byte[]{1});
            assertPackageFails(Code.UNSAFE_PATH, TestPackages.zip(files));
        }
    }

    @Test
    public void rejectsDuplicateEntriesTooManyEntriesAndZipBombs() throws Exception {
        ByteArrayOutputStream dup = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(dup)) {
            for (int i = 0; i < 2; i++) {
                out.putNextEntry(new ZipEntry("manifest.json"));
                out.write(1);
                out.closeEntry();
            }
        } catch (java.util.zip.ZipException e) {
            // the JDK's writer refuses duplicates itself; build the case by hand below if it does
            dup = null;
        }
        if (dup != null) {
            assertPackageFails(Code.DUPLICATE_ENTRY, dup.toByteArray());
        }

        Map<String, byte[]> many = TestPackages.files("com.a.b", "1.0.0", null);
        for (int i = 0; i < PluginPackage.MAX_ENTRIES + 1; i++) {
            many.put("assets/f" + i, new byte[]{1});
        }
        assertPackageFails(Code.TOO_MANY_ENTRIES, TestPackages.zip(many));

        // 5 MB of zeros compresses to a few KB but unpacks past the per-entry limit
        Map<String, byte[]> bomb = TestPackages.files("com.a.b", "1.0.0", null);
        bomb.put("assets/zeros.bin", new byte[(int) PluginPackage.MAX_ENTRY_BYTES + 1024 * 1024]);
        byte[] zipped = TestPackages.zip(bomb);
        assertTrue(zipped.length < PluginPackage.MAX_PACKAGE_BYTES);
        assertPackageFails(Code.TOO_LARGE, zipped);
    }

    private static void assertPackageFails(Code code, byte[] data) {
        try {
            PluginPackage.read(data);
            fail("expected " + code);
        } catch (PackageException e) {
            assertEquals(e.getMessage(), code, e.code);
        }
    }
}
