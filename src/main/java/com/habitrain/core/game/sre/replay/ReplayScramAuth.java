package com.habitrain.core.game.sre.replay;

import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

/**
 * RFC 5802 SCRAM-SHA-256 mutual challenge-response authentication helper for cold replay transfers.
 *
 * <p>The server persists only {@code (salt, iterations, storedKey, serverKey)} and never stores
 * or transmits the plaintext password. Both Java (server) and Python (Docker archiver) implement
 * this identical byte-level specification using standard-library primitives only.</p>
 */
public final class ReplayScramAuth {
    public static final int DEFAULT_ITERATIONS = 100_000;
    public static final int MIN_ITERATIONS = 10_000;
    public static final int MAX_ITERATIONS = 600_000;
    public static final int SALT_BYTES = 16;
    public static final int KEY_BYTES = 32;
    public static final int NONCE_BYTES = 24;

    private static final byte[] CLIENT_KEY_LABEL = "Client Key".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SERVER_KEY_LABEL = "Server Key".getBytes(StandardCharsets.UTF_8);
    private static final SecureRandom RNG = new SecureRandom();

    private ReplayScramAuth() {}

    public record Verifier(String saltBase64, int iterations, String storedKeyBase64, String serverKeyBase64) {
        public boolean isValid() {
            if (saltBase64 == null || saltBase64.isEmpty()
                    || storedKeyBase64 == null || storedKeyBase64.isEmpty()
                    || serverKeyBase64 == null || serverKeyBase64.isEmpty()) {
                return false;
            }
            if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
                return false;
            }
            try {
                byte[] salt = Base64.getDecoder().decode(saltBase64);
                byte[] stored = Base64.getDecoder().decode(storedKeyBase64);
                byte[] server = Base64.getDecoder().decode(serverKeyBase64);
                return salt.length >= 8 && stored.length == KEY_BYTES && server.length == KEY_BYTES;
            } catch (IllegalArgumentException ignored) {
                return false;
            }
        }
    }

    public static Verifier createVerifier(String password) {
        return createVerifier(password, generateSalt(), DEFAULT_ITERATIONS);
    }

    public static Verifier createVerifier(String password, byte[] salt, int iterations) {
        Objects.requireNonNull(password, "password");
        if (password.isEmpty()) {
            throw new IllegalArgumentException("Password must not be empty");
        }
        if (salt == null || salt.length < 8) {
            throw new IllegalArgumentException("Salt must be at least 8 bytes");
        }
        if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
            throw new IllegalArgumentException("Invalid SCRAM iteration count: " + iterations);
        }
        byte[] saltedPassword = deriveSaltedPassword(password, salt, iterations);
        try {
            byte[] clientKey = hmacSha256(saltedPassword, CLIENT_KEY_LABEL);
            byte[] storedKey = sha256(clientKey);
            byte[] serverKey = hmacSha256(saltedPassword, SERVER_KEY_LABEL);
            Arrays.fill(clientKey, (byte) 0);
            Base64.Encoder enc = Base64.getEncoder();
            return new Verifier(
                    enc.encodeToString(salt),
                    iterations,
                    enc.encodeToString(storedKey),
                    enc.encodeToString(serverKey)
            );
        } finally {
            Arrays.fill(saltedPassword, (byte) 0);
        }
    }

    public static byte[] generateSalt() {
        byte[] salt = new byte[SALT_BYTES];
        RNG.nextBytes(salt);
        return salt;
    }

    public static String generateNonce() {
        byte[] raw = new byte[NONCE_BYTES];
        RNG.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    /**
     * Canonical auth message shared by server and Python Docker client.
     */
    public static String buildAuthMessage(String clientId, String clientNonce, String saltBase64,
                                          int iterations, String serverNonce) {
        String safeClient = clientId == null ? "" : clientId;
        return "n=" + safeClient
                + ",r=" + clientNonce
                + ",s=" + saltBase64
                + ",i=" + iterations
                + ",sr=" + serverNonce;
    }

    /**
     * Client-side proof derivation (used by Java tests; mirrored in Python archiver).
     */
    public static String computeClientProofBase64(String password, String saltBase64, int iterations, String authMessage) {
        byte[] salt = Base64.getDecoder().decode(saltBase64);
        byte[] saltedPassword = deriveSaltedPassword(password, salt, iterations);
        try {
            byte[] clientKey = hmacSha256(saltedPassword, CLIENT_KEY_LABEL);
            byte[] storedKey = sha256(clientKey);
            byte[] clientSignature = hmacSha256(storedKey, authMessage.getBytes(StandardCharsets.UTF_8));
            byte[] proof = xor(clientKey, clientSignature);
            Arrays.fill(clientKey, (byte) 0);
            Arrays.fill(storedKey, (byte) 0);
            Arrays.fill(clientSignature, (byte) 0);
            return Base64.getEncoder().encodeToString(proof);
        } finally {
            Arrays.fill(saltedPassword, (byte) 0);
        }
    }

    /**
     * Client-side expected server signature (used to verify server identity).
     */
    public static String computeExpectedServerSignatureBase64(String password, String saltBase64,
                                                              int iterations, String authMessage) {
        byte[] salt = Base64.getDecoder().decode(saltBase64);
        byte[] saltedPassword = deriveSaltedPassword(password, salt, iterations);
        try {
            byte[] serverKey = hmacSha256(saltedPassword, SERVER_KEY_LABEL);
            byte[] serverSig = hmacSha256(serverKey, authMessage.getBytes(StandardCharsets.UTF_8));
            Arrays.fill(serverKey, (byte) 0);
            return Base64.getEncoder().encodeToString(serverSig);
        } finally {
            Arrays.fill(saltedPassword, (byte) 0);
        }
    }

    /**
     * Verifies a client proof in constant time and returns the Base64 server signature on success,
     * or {@code null} if verification fails.
     */
    public static String verifyClientProofAndSign(Verifier verifier, String authMessage, String clientProofBase64) {
        if (verifier == null || !verifier.isValid() || authMessage == null || clientProofBase64 == null) {
            return null;
        }
        byte[] clientProof;
        byte[] storedKey;
        byte[] serverKey;
        try {
            clientProof = Base64.getDecoder().decode(clientProofBase64);
            storedKey = Base64.getDecoder().decode(verifier.storedKeyBase64());
            serverKey = Base64.getDecoder().decode(verifier.serverKeyBase64());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        if (clientProof.length != KEY_BYTES) {
            return null;
        }
        byte[] msgBytes = authMessage.getBytes(StandardCharsets.UTF_8);
        byte[] clientSignature = hmacSha256(storedKey, msgBytes);
        byte[] recoveredClientKey = xor(clientProof, clientSignature);
        byte[] recoveredStoredKey = sha256(recoveredClientKey);
        boolean ok = MessageDigest.isEqual(recoveredStoredKey, storedKey);
        Arrays.fill(recoveredClientKey, (byte) 0);
        Arrays.fill(recoveredStoredKey, (byte) 0);
        Arrays.fill(clientSignature, (byte) 0);
        if (!ok) {
            return null;
        }
        byte[] serverSignature = hmacSha256(serverKey, msgBytes);
        return Base64.getEncoder().encodeToString(serverSignature);
    }

    /**
     * PBKDF2-HMAC-SHA256 using UTF-8 bytes directly (matching Python {@code hashlib.pbkdf2_hmac}
     * even for non-ASCII passwords such as Chinese characters).
     */
    static byte[] deriveSaltedPassword(String password, byte[] salt, int iterations) {
        // Java's PBEKeySpec encodes char[] as UTF-8 in PBKDF2WithHmacSHA256 on JDK 21;
        // verify consistency by feeding the exact char[] of the UTF-8 string.
        char[] chars = password.toCharArray();
        PBEKeySpec spec = new PBEKeySpec(chars, salt, iterations, KEY_BYTES * 8);
        try {
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return skf.generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2WithHmacSHA256 unavailable", e);
        } finally {
            spec.clearPassword();
            Arrays.fill(chars, '\0');
        }
    }

    static byte[] hmacSha256(byte[] key, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(message);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static byte[] xor(byte[] a, byte[] b) {
        byte[] out = new byte[a.length];
        for (int i = 0; i < a.length; i++) {
            out[i] = (byte) (a[i] ^ b[i]);
        }
        return out;
    }
}
