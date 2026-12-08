package org.telegram.veingram.engine;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.HashMap;
import java.util.Map;

/** The public keys a package may be signed with, by key id. Keys of the project and of repositories the user added. */
public final class TrustStore {

    private final Map<String, PublicKey> keys = new HashMap<>();

    public synchronized void add(String keyId, PublicKey key) {
        keys.put(keyId, key);
    }

    /** @param x509Hex the key as X.509 SubjectPublicKeyInfo in hex, EC P-256. */
    public void addHex(String keyId, String x509Hex) throws Exception {
        byte[] der = Hex.decode(x509Hex);
        if (der == null) {
            throw new IllegalArgumentException("key is not hex");
        }
        add(keyId, KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(der)));
    }

    public synchronized PublicKey get(String keyId) {
        return keys.get(keyId);
    }

    public synchronized void remove(String keyId) {
        keys.remove(keyId);
    }
}
