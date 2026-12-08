package org.telegram.veingram.engine;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.util.HashMap;
import java.util.Map;

/**
 * Package integrity and origin.
 *
 * A signed package carries `META-INF/files.sha256` (a line `<sha256 hex>  <path>` for every file outside META-INF, in
 * path order) and `META-INF/veingram.sig` (JSON: key_id, alg "ES256", signature in hex over the bytes of files.sha256).
 * Every file must be listed with its hash and nothing may be extra, so the signature covers the whole package.
 */
public final class SignatureVerifier {

    public static final String HASHES = PluginPackage.META_DIR + "files.sha256";
    public static final String SIGNATURE = PluginPackage.META_DIR + "veingram.sig";

    public enum Status { UNSIGNED, VALID, INVALID }

    public static final class Result {
        public final Status status;
        public final String keyId;
        public final String reason;

        private Result(Status status, String keyId, String reason) {
            this.status = status;
            this.keyId = keyId;
            this.reason = reason;
        }
    }

    private SignatureVerifier() {
    }

    public static Result verify(PluginPackage pkg, TrustStore trust) {
        Map<String, byte[]> files = pkg.files();
        byte[] hashes = files.get(HASHES);
        byte[] signature = files.get(SIGNATURE);
        if (hashes == null && signature == null) {
            return new Result(Status.UNSIGNED, null, "the package is not signed");
        }
        if (hashes == null || signature == null) {
            return invalid(null, "the signature files are incomplete");
        }

        String keyId;
        byte[] sig;
        try {
            JsonElement root = JsonParser.parseString(new String(signature, StandardCharsets.UTF_8));
            JsonObject o = root.getAsJsonObject();
            keyId = o.get("key_id").getAsString();
            if (!"ES256".equals(o.get("alg").getAsString())) {
                return invalid(keyId, "unsupported signature algorithm");
            }
            sig = Hex.decode(o.get("signature").getAsString());
            if (sig == null) {
                return invalid(keyId, "the signature is not hex");
            }
        } catch (JsonParseException | IllegalStateException | NullPointerException | UnsupportedOperationException e) {
            return invalid(null, "veingram.sig is not valid");
        }

        PublicKey key = trust.get(keyId);
        if (key == null) {
            return invalid(keyId, "the signing key '" + keyId + "' is not trusted");
        }

        Map<String, String> listed = parseHashes(hashes);
        if (listed == null) {
            return invalid(keyId, "files.sha256 is malformed");
        }
        int present = 0;
        for (Map.Entry<String, byte[]> file : files.entrySet()) {
            if (file.getKey().startsWith(PluginPackage.META_DIR)) {
                continue;
            }
            present++;
            String expected = listed.get(file.getKey());
            if (expected == null) {
                return invalid(keyId, file.getKey() + " is not covered by the signature");
            }
            if (!expected.equals(sha256Hex(file.getValue()))) {
                return invalid(keyId, file.getKey() + " was changed after signing");
            }
        }
        if (present != listed.size()) {
            return invalid(keyId, "files listed in the signature are missing from the package");
        }

        try {
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(key);
            verifier.update(hashes);
            if (!verifier.verify(sig)) {
                return invalid(keyId, "the signature does not match");
            }
        } catch (Exception e) {
            return invalid(keyId, "the signature could not be checked");
        }
        return new Result(Status.VALID, keyId, null);
    }

    /** Path to hash, or null when a line is malformed or a path repeats. */
    static Map<String, String> parseHashes(byte[] data) {
        Map<String, String> result = new HashMap<>();
        String text = new String(data, StandardCharsets.UTF_8);
        if (text.isEmpty()) {
            return result;
        }
        for (String line : text.split("\n", -1)) {
            if (line.isEmpty()) {
                continue;
            }
            int sep = line.indexOf("  ");
            if (sep != 64) {
                return null;
            }
            String hash = line.substring(0, 64);
            String path = line.substring(66);
            if (Hex.decode(hash) == null || !PackagePaths.isSafe(path) || result.put(path, hash) != null) {
                return null;
            }
        }
        return result;
    }

    public static String sha256Hex(byte[] data) {
        try {
            return Hex.encode(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Result invalid(String keyId, String reason) {
        return new Result(Status.INVALID, keyId, reason);
    }
}
