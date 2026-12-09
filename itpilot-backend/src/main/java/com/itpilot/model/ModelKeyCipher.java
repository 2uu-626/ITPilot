package com.itpilot.model;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
final class ModelKeyCipher {
    private static final int NONCE_SIZE = 12;
    private final SecureRandom random = new SecureRandom();
    private final byte[] masterKey;

    ModelKeyCipher(Environment environment) {
        byte[] configured;
        try {
            configured = Base64.getDecoder().decode(environment.getProperty("ITPILOT_AI_ENCRYPTION_KEY", "").strip());
        } catch (IllegalArgumentException error) {
            configured = new byte[0];
        }
        masterKey = configured.length == 32 ? configured : new byte[0];
    }

    boolean available() {
        return masterKey.length == 32;
    }

    String encrypt(String plaintext, String baseUrl) {
        byte[] nonce = new byte[NONCE_SIZE];
        random.nextBytes(nonce);
        try {
            byte[] data = cipher(Cipher.ENCRYPT_MODE, nonce, baseUrl).doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + data.length).put(nonce).put(data).array());
        } catch (GeneralSecurityException error) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法安全保存模型密钥");
        }
    }

    String decrypt(String encrypted, String baseUrl) {
        try {
            var data = ByteBuffer.wrap(Base64.getDecoder().decode(encrypted));
            byte[] nonce = new byte[NONCE_SIZE];
            data.get(nonce);
            byte[] ciphertext = new byte[data.remaining()];
            data.get(ciphertext);
            return new String(cipher(Cipher.DECRYPT_MODE, nonce, baseUrl).doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException | java.nio.BufferUnderflowException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "模型密钥无法解密，请检查服务端加密密钥或重新保存API Key");
        }
    }

    private Cipher cipher(int mode, byte[] nonce, String baseUrl) throws GeneralSecurityException {
        if (!available()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "保存页面密钥需要配置ITPILOT_AI_ENCRYPTION_KEY");
        }
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(masterKey, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(baseUrl.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
