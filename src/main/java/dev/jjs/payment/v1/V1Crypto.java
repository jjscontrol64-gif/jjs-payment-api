package dev.jjs.payment.v1;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Standard HMAC-SHA-256 lookups and AES-256-GCM sealing. Each purpose has its own configured 32-byte key. */
final class V1Crypto {
    private static final SecureRandom RANDOM = new SecureRandom();

    private V1Crypto() {}

    static SecretKeySpec key(String encoded, String algorithm) {
        byte[] bytes = Base64.getDecoder().decode(encoded);
        if (bytes.length!=32) throw new IllegalStateException("Invalid digest configuration");
        return new SecretKeySpec(bytes,algorithm);
    }

    static byte[] digest(SecretKeySpec key, String value) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    // The binding is authenticated, so a ciphertext copied to another payment cannot be opened.
    static byte[] seal(SecretKeySpec key, String value, String binding) {
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        byte[] sealed = apply(Cipher.ENCRYPT_MODE,key,nonce,value.getBytes(StandardCharsets.UTF_8),binding);
        return ByteBuffer.allocate(12+sealed.length).put(nonce).put(sealed).array();
    }

    static String open(SecretKeySpec key, byte[] sealed, String binding) {
        var buffer = ByteBuffer.wrap(sealed);
        byte[] nonce = new byte[12];
        buffer.get(nonce);
        byte[] text = new byte[buffer.remaining()];
        buffer.get(text);
        return new String(apply(Cipher.DECRYPT_MODE,key,nonce,text,binding),StandardCharsets.UTF_8);
    }

    private static byte[] apply(int mode, SecretKeySpec key, byte[] nonce, byte[] input, String binding) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode,key,new GCMParameterSpec(128,nonce));
            cipher.updateAAD(binding.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(input);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Protected value unavailable");
        }
    }
}
