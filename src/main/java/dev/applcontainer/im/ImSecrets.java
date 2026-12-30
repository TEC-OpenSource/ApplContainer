package dev.applcontainer.im;

import dev.applcontainer.web.Problem;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.*;
import java.security.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Component
class ImSecrets {
    private final Environment env;
    ImSecrets(Environment env) { this.env = env; }

    private Cipher cipher(int mode, byte[] iv) throws GeneralSecurityException {
        String encoded = env.getProperty("IM_SETTINGS_KEY");
        if (encoded == null || encoded.isBlank()) {
            var path = java.nio.file.Path.of("/run/secrets/IM_SETTINGS_KEY");
            try {
                encoded = java.nio.file.Files.isReadable(path) ? java.nio.file.Files.readString(path).strip() : "";
            } catch (java.io.IOException unavailable) {
                throw Problem.invalid("WAS가 IM 암호화 키 파일을 읽을 수 없습니다.");
            }
        }
        byte[] key = Base64.getDecoder().decode(encoded);
        if (key.length != 32) throw Problem.invalid("WAS에 32바이트 Base64 IM_SETTINGS_KEY를 설정하세요.");
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key,"AES"), new GCMParameterSpec(128,iv));
        return cipher;
    }

    String seal(String password) {
        try {
            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            var base64 = Base64.getEncoder();
            return base64.encodeToString(iv) + "." + base64.encodeToString(cipher(Cipher.ENCRYPT_MODE,iv)
                    .doFinal(password.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw Problem.invalid("IM 비밀번호 암호화 키를 확인하세요.");
        }
    }

    boolean configured(String sealed) {
        return sealed != null || !env.getProperty("IM_DB_PASSWORD","").isBlank();
    }

    String password(String sealed) {
        if (sealed == null) {
            String configured = env.getProperty("IM_DB_PASSWORD");
            if (configured == null || configured.isBlank()) throw Problem.invalid("Oracle 계정의 비밀번호를 설정하세요.");
            return configured;
        }
        try {
            var parts = sealed.split("\\.",2);
            if (parts.length != 2) throw new IllegalArgumentException();
            var base64 = Base64.getDecoder();
            return new String(cipher(Cipher.DECRYPT_MODE,base64.decode(parts[0])).doFinal(base64.decode(parts[1])), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw Problem.invalid("IM 비밀번호를 복호화할 수 없습니다. 키를 확인하거나 비밀번호를 다시 저장하세요.");
        }
    }
}
