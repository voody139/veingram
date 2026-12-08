package org.telegram.veingram.engine;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Builds and signs .veingram packages for tests, the way the SDK's package builder will. */
final class TestPackages {

    private TestPackages() {
    }

    static KeyPair newKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    static String manifest(String id, String version, String extra) {
        return "{\"id\":\"" + id + "\",\"name\":\"Test\",\"version\":\"" + version + "\",\"api_version\":1,"
                + "\"entry\":\"plugin.js\",\"permissions\":[\"ui.menu\"]" + (extra == null ? "" : "," + extra) + "}";
    }

    static Map<String, byte[]> files(String id, String version, String extra) {
        Map<String, byte[]> files = new TreeMap<>();
        files.put("manifest.json", manifest(id, version, extra).getBytes(StandardCharsets.UTF_8));
        files.put("plugin.js", "// plugin".getBytes(StandardCharsets.UTF_8));
        return files;
    }

    static byte[] zip(Map<String, byte[]> files) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                out.putNextEntry(new ZipEntry(file.getKey()));
                out.write(file.getValue());
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    /** Adds META-INF/files.sha256 and META-INF/veingram.sig. */
    static Map<String, byte[]> sign(Map<String, byte[]> files, String keyId, PrivateKey key) throws Exception {
        StringBuilder list = new StringBuilder();
        for (Map.Entry<String, byte[]> file : new TreeMap<>(files).entrySet()) {
            if (!file.getKey().startsWith("META-INF/")) {
                list.append(SignatureVerifier.sha256Hex(file.getValue())).append("  ").append(file.getKey()).append('\n');
            }
        }
        byte[] hashes = list.toString().getBytes(StandardCharsets.UTF_8);
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(key);
        signer.update(hashes);
        String sig = "{\"key_id\":\"" + keyId + "\",\"alg\":\"ES256\",\"signature\":\"" + Hex.encode(signer.sign()) + "\"}";
        Map<String, byte[]> signed = new TreeMap<>(files);
        signed.put(SignatureVerifier.HASHES, hashes);
        signed.put(SignatureVerifier.SIGNATURE, sig.getBytes(StandardCharsets.UTF_8));
        return signed;
    }
}
