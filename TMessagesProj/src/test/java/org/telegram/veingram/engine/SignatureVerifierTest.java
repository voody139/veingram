package org.telegram.veingram.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;
import org.telegram.veingram.engine.SignatureVerifier.Status;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.Map;

public class SignatureVerifierTest {

    private static SignatureVerifier.Result verify(Map<String, byte[]> files, TrustStore trust) throws Exception {
        return SignatureVerifier.verify(PluginPackage.read(TestPackages.zip(files)), trust);
    }

    private static TrustStore trusting(String id, KeyPair pair) {
        TrustStore trust = new TrustStore();
        trust.add(id, pair.getPublic());
        return trust;
    }

    @Test
    public void validSignatureIsAccepted() throws Exception {
        KeyPair pair = TestPackages.newKeyPair();
        Map<String, byte[]> signed = TestPackages.sign(TestPackages.files("com.a.b", "1.0.0", null), "k1", pair.getPrivate());
        SignatureVerifier.Result r = verify(signed, trusting("k1", pair));
        assertEquals(r.reason, Status.VALID, r.status);
        assertEquals("k1", r.keyId);
    }

    @Test
    public void unsignedIsReportedAsUnsigned() throws Exception {
        assertEquals(Status.UNSIGNED, verify(TestPackages.files("com.a.b", "1.0.0", null), new TrustStore()).status);
    }

    @Test
    public void changedFileIsInvalid() throws Exception {
        KeyPair pair = TestPackages.newKeyPair();
        Map<String, byte[]> signed = TestPackages.sign(TestPackages.files("com.a.b", "1.0.0", null), "k1", pair.getPrivate());
        signed.put("plugin.js", "evil()".getBytes(StandardCharsets.UTF_8));
        assertEquals(Status.INVALID, verify(signed, trusting("k1", pair)).status);
    }

    @Test
    public void extraFileIsInvalid() throws Exception {
        KeyPair pair = TestPackages.newKeyPair();
        Map<String, byte[]> signed = TestPackages.sign(TestPackages.files("com.a.b", "1.0.0", null), "k1", pair.getPrivate());
        signed.put("assets/extra.js", new byte[]{1});
        assertEquals(Status.INVALID, verify(signed, trusting("k1", pair)).status);
    }

    @Test
    public void missingListedFileIsInvalid() throws Exception {
        KeyPair pair = TestPackages.newKeyPair();
        Map<String, byte[]> files = TestPackages.files("com.a.b", "1.0.0", null);
        files.put("assets/a.png", new byte[]{1});
        Map<String, byte[]> signed = TestPackages.sign(files, "k1", pair.getPrivate());
        signed.remove("assets/a.png");
        assertEquals(Status.INVALID, verify(signed, trusting("k1", pair)).status);
    }

    @Test
    public void untrustedOrWrongKeyIsInvalid() throws Exception {
        KeyPair signer = TestPackages.newKeyPair();
        KeyPair other = TestPackages.newKeyPair();
        Map<String, byte[]> signed = TestPackages.sign(TestPackages.files("com.a.b", "1.0.0", null), "k1", signer.getPrivate());
        assertEquals(Status.INVALID, verify(signed, new TrustStore()).status);
        assertEquals(Status.INVALID, verify(signed, trusting("k1", other)).status);
    }

    @Test
    public void tamperedHashListOrSignatureFileIsInvalid() throws Exception {
        KeyPair pair = TestPackages.newKeyPair();
        Map<String, byte[]> signed = TestPackages.sign(TestPackages.files("com.a.b", "1.0.0", null), "k1", pair.getPrivate());

        Map<String, byte[]> noSig = new java.util.TreeMap<>(signed);
        noSig.remove(SignatureVerifier.SIGNATURE);
        assertEquals(Status.INVALID, verify(noSig, trusting("k1", pair)).status);

        Map<String, byte[]> garbage = new java.util.TreeMap<>(signed);
        garbage.put(SignatureVerifier.SIGNATURE, "{}".getBytes(StandardCharsets.UTF_8));
        assertEquals(Status.INVALID, verify(garbage, trusting("k1", pair)).status);

        Map<String, byte[]> badHashes = new java.util.TreeMap<>(signed);
        badHashes.put(SignatureVerifier.HASHES, "not a hash list\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(Status.INVALID, verify(badHashes, trusting("k1", pair)).status);
    }

    @Test
    public void hexRoundTrip() {
        assertEquals("00ff10", Hex.encode(Hex.decode("00ff10")));
        assertNull(Hex.decode("abc"));
        assertNull(Hex.decode("zz"));
    }
}
