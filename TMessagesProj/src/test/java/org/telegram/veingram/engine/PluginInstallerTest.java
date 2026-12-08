package org.telegram.veingram.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.telegram.veingram.engine.PackageException.Code;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.util.Map;

public class PluginInstallerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File root;
    private KeyPair pair;
    private PluginInstaller.Policy policy;

    @Before
    public void setUp() throws Exception {
        root = tmp.newFolder("plugins");
        pair = TestPackages.newKeyPair();
        policy = new PluginInstaller.Policy();
        policy.trust.add("k1", pair.getPublic());
    }

    private byte[] signed(String id, String version, String extra) throws Exception {
        return TestPackages.zip(TestPackages.sign(TestPackages.files(id, version, extra), "k1", pair.getPrivate()));
    }

    private void assertInstallFails(PluginInstaller installer, Code code, byte[] pkg) {
        try {
            installer.install(pkg, policy);
            fail("expected " + code);
        } catch (PackageException e) {
            assertEquals(e.getMessage(), code, e.code);
        }
    }

    @Test
    public void installsDisabledAndPersists() throws Exception {
        PluginInstaller installer = new PluginInstaller(root);
        InstalledPlugin p = installer.install(signed("com.a.b", "1.0.0", null), policy);
        assertEquals("k1", p.signedBy);
        assertFalse("new plugins start disabled", p.enabled);
        assertTrue(new File(installer.versionDir("com.a.b", "1.0.0"), "plugin.js").isFile());
        assertTrue(installer.dataDir("com.a.b").isDirectory());

        installer.setEnabled("com.a.b", true);
        PluginInstaller again = new PluginInstaller(root);
        assertTrue(again.get("com.a.b").enabled);
        assertEquals("1.0.0", again.get("com.a.b").version);
    }

    @Test
    public void unsignedOnlyWhenAllowed() throws Exception {
        PluginInstaller installer = new PluginInstaller(root);
        byte[] unsigned = TestPackages.zip(TestPackages.files("com.a.b", "1.0.0", null));
        assertInstallFails(installer, Code.UNSIGNED_NOT_ALLOWED, unsigned);
        policy.allowUnsigned = true;
        InstalledPlugin p = installer.install(unsigned, policy);
        assertNull(p.signedBy);
    }

    @Test
    public void wrongSignatureNeverInstallsEvenWhenUnsignedIsAllowed() throws Exception {
        PluginInstaller installer = new PluginInstaller(root);
        policy.allowUnsigned = true;
        Map<String, byte[]> files = TestPackages.sign(TestPackages.files("com.a.b", "1.0.0", null), "k1", pair.getPrivate());
        files.put("plugin.js", "evil()".getBytes(StandardCharsets.UTF_8));
        assertInstallFails(installer, Code.SIGNATURE_INVALID, TestPackages.zip(files));
        assertTrue(installer.list().isEmpty());
    }

    @Test
    public void apiAndHostVersionAreChecked() throws Exception {
        PluginInstaller installer = new PluginInstaller(root);
        assertInstallFails(installer, Code.API_UNSUPPORTED, signed("com.a.b", "1.0.0", "\"api_version\":2"));
        assertInstallFails(installer, Code.HOST_TOO_OLD, signed("com.a.b", "1.0.0", "\"min_version\":\"2.0.0\""));
    }

    @Test
    public void updateKeepsStateAndPreviousVersionAndRollsBack() throws Exception {
        PluginInstaller installer = new PluginInstaller(root);
        installer.install(signed("com.a.b", "1.0.0", null), policy);
        installer.setEnabled("com.a.b", true);
        Files.write(new File(installer.dataDir("com.a.b"), "state.txt").toPath(), new byte[]{7});

        InstalledPlugin updated = installer.install(signed("com.a.b", "1.1.0", null), policy);
        assertEquals("1.1.0", updated.version);
        assertEquals("1.0.0", updated.previousVersion);
        assertTrue("an update keeps the enabled state", updated.enabled);
        assertTrue("an update leaves the plugin's data", new File(installer.dataDir("com.a.b"), "state.txt").isFile());

        InstalledPlugin back = installer.rollback("com.a.b");
        assertEquals("1.0.0", back.version);
        assertEquals("1.1.0", back.previousVersion);
        assertEquals("1.0.0", new PluginInstaller(root).get("com.a.b").version);

        // a third version drops the version two steps back
        installer.install(signed("com.a.b", "1.2.0", null), policy);
        assertFalse("the version two steps back is deleted", installer.versionDir("com.a.b", "1.1.0").exists());
        assertEquals("1.0.0", installer.get("com.a.b").previousVersion);
        assertTrue(installer.versionDir("com.a.b", "1.0.0").isDirectory());
    }

    @Test
    public void rollbackWithoutPreviousFails() throws Exception {
        PluginInstaller installer = new PluginInstaller(root);
        installer.install(signed("com.a.b", "1.0.0", null), policy);
        try {
            installer.rollback("com.a.b");
            fail();
        } catch (PackageException e) {
            assertEquals(Code.NO_PREVIOUS_VERSION, e.code);
        }
    }

    @Test
    public void sameVersionAndDowngradeAreRefusedUnlessAllowed() throws Exception {
        PluginInstaller installer = new PluginInstaller(root);
        installer.install(signed("com.a.b", "1.1.0", null), policy);
        assertInstallFails(installer, Code.ALREADY_INSTALLED, signed("com.a.b", "1.1.0", null));
        assertInstallFails(installer, Code.DOWNGRADE, signed("com.a.b", "1.0.0", null));
        policy.allowDowngrade = true;
        assertEquals("1.0.0", installer.install(signed("com.a.b", "1.0.0", null), policy).version);
    }

    @Test
    public void dependenciesAreChecked() throws Exception {
        PluginInstaller installer = new PluginInstaller(root);
        byte[] needs = signed("com.a.app", "1.0.0", "\"dependencies\":{\"com.a.lib\":\"1.2.0\"}");
        assertInstallFails(installer, Code.DEPENDENCY_MISSING, needs);
        installer.install(signed("com.a.lib", "1.1.0", null), policy);
        assertInstallFails(installer, Code.DEPENDENCY_MISSING, needs);
        installer.install(signed("com.a.lib", "1.2.0", null), policy);
        installer.install(needs, policy);

        try {
            installer.uninstall("com.a.lib");
            fail("a plugin another one depends on cannot be removed");
        } catch (PackageException e) {
            assertEquals(Code.HAS_DEPENDENTS, e.code);
        }
        installer.uninstall("com.a.app");
        installer.uninstall("com.a.lib");
        assertTrue(installer.list().isEmpty());
    }

    @Test
    public void conflictsWithEnabledPluginsAreRefused() throws Exception {
        PluginInstaller installer = new PluginInstaller(root);
        installer.install(signed("com.a.one", "1.0.0", null), policy);
        // disabled: no conflict yet
        installer.install(signed("com.a.two", "1.0.0", "\"conflicts\":[\"com.a.one\"]"), policy);
        installer.uninstall("com.a.two");
        installer.setEnabled("com.a.one", true);
        assertInstallFails(installer, Code.CONFLICT, signed("com.a.two", "1.0.0", "\"conflicts\":[\"com.a.one\"]"));
    }

    @Test
    public void uninstallRemovesFilesAndData() throws Exception {
        PluginInstaller installer = new PluginInstaller(root);
        installer.install(signed("com.a.b", "1.0.0", null), policy);
        installer.uninstall("com.a.b");
        assertFalse(new File(root, "com.a.b").exists());
        assertNull(new PluginInstaller(root).get("com.a.b"));
        try {
            installer.uninstall("com.a.b");
            fail();
        } catch (PackageException e) {
            assertEquals(Code.NOT_INSTALLED, e.code);
        }
    }

    @Test
    public void failedInstallLeavesNothingBehind() throws Exception {
        PluginInstaller installer = new PluginInstaller(root);
        assertInstallFails(installer, Code.INVALID_ZIP, new byte[]{9, 9, 9});
        assertTrue(installer.list().isEmpty());
        File[] left = root.listFiles();
        for (File f : left) {
            assertFalse("unexpected leftover " + f, f.getName().equals("com.a.b"));
        }
    }

    @Test
    public void damagedRegistryIsSetAsideAndStartsEmpty() throws Exception {
        PluginInstaller installer = new PluginInstaller(root);
        installer.install(signed("com.a.b", "1.0.0", null), policy);
        Files.write(new File(root, "registry.json").toPath(), "{ broken".getBytes(StandardCharsets.UTF_8));
        PluginInstaller restarted = new PluginInstaller(root);
        assertTrue(restarted.list().isEmpty());
        assertTrue(new File(root, "registry.json.corrupt").isFile());
        // and it works again
        restarted.install(signed("com.a.b", "1.0.0", null), policy);
        assertNotNull(restarted.get("com.a.b"));
    }

    @Test
    public void registryEntryWithMissingFilesIsDropped() throws Exception {
        PluginInstaller installer = new PluginInstaller(root);
        installer.install(signed("com.a.b", "1.0.0", null), policy);
        try (java.util.stream.Stream<java.nio.file.Path> walk = Files.walk(installer.versionDir("com.a.b", "1.0.0").toPath())) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
        assertNull(new PluginInstaller(root).get("com.a.b"));
    }
}
