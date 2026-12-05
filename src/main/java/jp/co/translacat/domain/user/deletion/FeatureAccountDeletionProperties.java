package jp.co.translacat.domain.user.deletion;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;

/** 분리된 데이터 소유 서비스마다 업무 주소와 탈퇴 전용 키를 독립적으로 관리한다. */
@ConfigurationProperties(prefix = "account.deletion.features")
record FeatureAccountDeletionProperties(Endpoint document, Endpoint wordbook, Endpoint webtoon, Endpoint accountbook) {
    /** 설정을 넣은 서비스는 private origin과 해당 방향 키를 모두 제공해야 한다. */
    record Endpoint(URI origin, String key) {
        Endpoint {
            if (origin == null || origin.getHost() == null
                    || !("http".equals(origin.getScheme()) || "https".equals(origin.getScheme()))
                    || !(origin.getPath().isEmpty() || "/".equals(origin.getPath()))
                    || origin.getRawUserInfo() != null || origin.getRawQuery() != null
                    || origin.getRawFragment() != null || key == null || !key.matches("[!-~]{32,256}")) {
                throw new IllegalArgumentException("Invalid detached account deletion endpoint");
            }
        }

        @Override
        public String toString() {
            return "Detached account deletion endpoint";
        }
    }
}
