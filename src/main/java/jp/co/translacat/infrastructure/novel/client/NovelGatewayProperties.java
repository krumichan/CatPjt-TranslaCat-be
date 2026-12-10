package jp.co.translacat.infrastructure.novel.client;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;

/** 공개 Core 소설 입구의 선택적 원격 연결과 별도 탈퇴 자격을 구성한다. */
@Getter
@Setter
@ConfigurationProperties(prefix = "novel.gateway")
@Component
public class NovelGatewayProperties {
    private String baseUrl;
    private String secretBase64;
    private int timeoutSeconds = 40;
    private boolean nativeEnabled;
    private String accountDeletionToken;

    /**
     * 탈퇴 단계가 사용하는 private origin을 반환한다. 접수한 단계의 처리 중에는 입구 복구 후에도 설정을 유지한다.
     * 원격 쓰기를 켜려면 탈퇴 자격이 필요하며 두 자격을 같은 값으로 설정하면 기동을 거부한다.
     *
     * @return 검증한 원격 주소. 탈퇴 설정이 없고 원격 쓰기도 꺼져 있으면 null
     * @throws IllegalStateException 원격 쓰기에 필요한 자격이 없거나 자격·대상 주소 설정이 유효하지 않을 때
     */
    public URI deletionOrigin() {
        if (accountDeletionToken == null || accountDeletionToken.isEmpty()) {
            if (nativeEnabled) {
                throw new IllegalStateException("Novel native routing requires account deletion credentials.");
            }
            return null;
        }

        // 원격 탈퇴가 구성된 경우 별도 자격을 확인한다. 검증에 성공한 경우에만 원격 주소를 반환한다.
        if (!accountDeletionToken.matches("[!-~]{32,256}") || accountDeletionToken.equals(secretBase64)) {
            throw new IllegalStateException("Invalid Novel account deletion credentials.");
        }
        return NovelServiceClient.validateBase(baseUrl);
    }
}
