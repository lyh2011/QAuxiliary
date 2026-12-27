// QAuxiliary - An Xposed module for QQ/TIM
// See LICENSE.md in the project root.

package io.github.lyh2011.messages;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** A client must not send the long-lived key to whichever app happens to own the loopback port. */
final class RequestAuth {
    private static final String HEX = "0123456789abcdef";
    private final SecretKeySpec key;
    private final Map<String, Long> used = new HashMap<>();

    RequestAuth(String secret) {
        if (!secret.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException();
        }
        key = new SecretKeySpec(secret.getBytes(US_ASCII), "HmacSHA256");
    }

    static String generateKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return hex(bytes);
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(HEX.charAt((b & 255) >> 4)).append(HEX.charAt(b & 15));
        }
        return out.toString();
    }

    String sign(String prefix, byte[] body) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(key);
        mac.update(prefix.getBytes(US_ASCII));
        return hex(mac.doFinal(body));
    }

    String verify(String target, String header, long now) throws GeneralSecurityException, MessageApi.Failure {
        if (header == null || !header.matches("QAUX [0-9]{10}:[0-9a-f]{32}:[0-9a-f]{64}")) {
            throw new MessageApi.Failure(401, "unauthorized");
        }
        String[] fields = header.substring(5).split(":");
        long timestamp = Long.parseLong(fields[0]);
        String nonce = fields[1];
        String expected = sign("GET\n" + target + "\n" + timestamp + "\n" + nonce, new byte[0]);
        if (Math.abs(now - timestamp) > 30 || !MessageDigest.isEqual(expected.getBytes(US_ASCII), fields[2].getBytes(US_ASCII))) {
            throw new MessageApi.Failure(401, "unauthorized");
        }
        synchronized (used) {
            used.values().removeIf(expiry -> expiry < now);
            if (used.size() >= 4096 || used.putIfAbsent(nonce, timestamp + 30) != null) {
                throw new MessageApi.Failure(401, "unauthorized");
            }
        }
        return nonce;
    }
}
