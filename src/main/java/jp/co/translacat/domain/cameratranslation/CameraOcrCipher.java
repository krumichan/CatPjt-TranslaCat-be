package jp.co.translacat.domain.cameratranslation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

/** OCR 입력과 결과를 전용 AES-GCM 키로 보호한다. */
@Component
class CameraOcrCipher {
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    /** 전용 256비트 키가 비어 있으면 OCR 접수만 비활성화한다. */
    CameraOcrCipher(@Value("${camera-translation.ocr-key:}") String configuredKey) {
        if (configuredKey.isBlank()) {
            this.key = null;
            return;
        }

        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(configuredKey.trim());
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Camera OCR key must be a base64 256-bit key");
        }
        if (decoded.length != 32) {
            throw new IllegalArgumentException("Camera OCR key must be a base64 256-bit key");
        }
        this.key = new SecretKeySpec(decoded, "AES");
    }

    boolean available() {
        return key != null;
    }

    /** 주어진 작업·용도의 평문을 암호화하고 저장용 nonce·인증 태그 포함 봉투를 만든다. 키가 없으면 장애로 처리한다. */
    byte[] seal(UUID jobId, String purpose, byte[] plaintext) {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        byte[] ciphertext = apply(Cipher.ENCRYPT_MODE, jobId, purpose, nonce, plaintext);

        // 복호화가 저장된 봉투에서 nonce를 꺼낼 수 있도록 암호문 앞에 고정 길이로 붙인다.
        return ByteBuffer.allocate(nonce.length + ciphertext.length).put(nonce).put(ciphertext).array();
    }

    /** 같은 작업 ID와 용도로 봉인한 데이터만 복호화한다. 빈 봉투나 인증 불일치는 조회 불가로 반환한다. */
    byte[] open(UUID jobId, String purpose, byte[] envelope) {
        if (envelope == null || envelope.length < NONCE_BYTES + TAG_BITS / 8) {
            throw CameraTranslationProblem.unavailable();
        }

        // 길이를 확인한 뒤 nonce를 분리하고 남은 암호문과 태그를 한 번에 인증한다.
        var input = ByteBuffer.wrap(envelope);
        byte[] nonce = new byte[NONCE_BYTES];
        input.get(nonce);
        byte[] ciphertext = new byte[input.remaining()];
        input.get(ciphertext);
        return apply(Cipher.DECRYPT_MODE, jobId, purpose, nonce, ciphertext);
    }

    // 암복호화 모드에서 작업 ID와 용도를 인증에 묶는다. 키·암호문 오류는 원문이 없는 공통 오류로 변환한다.
    private byte[] apply(int operation, UUID jobId, String purpose, byte[] nonce, byte[] input) {
        if (key == null) {
            throw CameraTranslationProblem.unavailable();
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(operation, key, new GCMParameterSpec(TAG_BITS, nonce));
            // 변환을 시작하기 전에 작업 ID와 입력/결과 용도를 AAD로 전달한다.
            cipher.updateAAD((jobId + ":" + purpose).getBytes(StandardCharsets.US_ASCII));
            return cipher.doFinal(input);
        } catch (GeneralSecurityException failure) {
            throw CameraTranslationProblem.unavailable();
        }
    }
}
