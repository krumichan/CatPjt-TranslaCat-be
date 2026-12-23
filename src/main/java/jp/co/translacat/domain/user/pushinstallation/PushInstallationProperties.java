package jp.co.translacat.domain.user.pushinstallation;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@ConfigurationProperties("push.installations")
public class PushInstallationProperties {
    private boolean enabled;
    private int maximumActivePerUser = 10;
    private Map<String, List<String>> allowedProjects = new LinkedHashMap<>();

    public boolean isEnabled() {
        return enabled;
    }
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }
    public int getMaximumActivePerUser() {
        return maximumActivePerUser;
    }
    public void setMaximumActivePerUser(int value) {
        maximumActivePerUser = value;
    }
    public Map<String, List<String>> getAllowedProjects() {
        return allowedProjects;
    }
    public void setAllowedProjects(Map<String, List<String>> value) {
        allowedProjects = value;
    }

    /**
     * 푸시 등록 스위치, 사용자별 기기 한도와 환경별 프로젝트 목록을 검사한다.
     * @throws PushInstallationException 기능이 꺼졌거나 설정이 잘못된 경우
     */
    public void requireConfigured() {
        // 기본값은 닫혀 있다. 실제 환경/프로젝트를 추정해 허용하지 않는다.
        if (!enabled
                || maximumActivePerUser < 1
                || maximumActivePerUser > 10
                || allowedProjects == null
                || allowedProjects.isEmpty())
            throw notConfigured();

        // 스위치와 한도 검사를 통과한 다음 목록 전체가 지원 환경과 프로젝트 UUID로 구성됐는지 검사한다.
        for (var entry : allowedProjects.entrySet()) {
            if (entry.getKey() == null || !Set.of("development", "preview", "production").contains(entry.getKey())
                    || entry.getValue() == null || entry.getValue().isEmpty()
                    || entry.getValue().stream().anyMatch(value -> !PushInstallationValidation.isUuid(value))) {
                throw notConfigured();
            }
        }
    }

    public void requireAllowed(String environment, String projectId) {
        requireConfigured();
        if (!allowedProjects.getOrDefault(environment, List.of()).contains(projectId)) {
            throw new PushInstallationException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "PUSH_TARGET_NOT_ALLOWED");
        }
    }

    private PushInstallationException notConfigured() {
        return new PushInstallationException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "PUSH_NOT_CONFIGURED");
    }
}
