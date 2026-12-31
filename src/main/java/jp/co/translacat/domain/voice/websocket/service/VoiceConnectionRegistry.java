package jp.co.translacat.domain.voice.websocket.service;

import jp.co.translacat.global.config.LocalDrainState;

import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.socket.CloseStatus;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class VoiceConnectionRegistry implements LocalDrainState {
    private final JdbcTemplate accounts;

    public VoiceConnectionRegistry() {
        this.accounts = null;
    }

    @Autowired
    public VoiceConnectionRegistry(JdbcTemplate accounts) {
        this.accounts = accounts;
    }

    /**
     * 활성 계정 하나임이 확인된 사용자의 현재 스트림 접근을 허용한다. DB 장애로 확인할 수 없으면 거절한다.
     * @param userId 스트림 소유자 ID
     * @return 시작 가능한 활성 계정이면 true. DB 없이 생성한 격리 테스트 대역도 true를 반환한다.
     */
    public boolean isAccountActive(long userId) {
        // 직접 생성한 격리 relay 테스트는 DB 없이 동작한다. 실제 Spring bean은 위 생성자로 DB를 필수 주입한다.
        if (accounts == null)
            return true;

        try {
            return accounts.queryForObject(
                           "SELECT COUNT(*) FROM `user` WHERE id=? AND account_state='ACTIVE'", Long.class, userId)
                    == 1;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /**
     * 이 인스턴스에 남아 있는 음성 연결의 계정 상태를 다시 확인한다. 철회된 소유자의 세션은 연결 등록을 분리하고 종료한다.
     */
    @Scheduled(fixedDelay = 1000)
    public void closeWithdrawnAccounts() {
        // 다른 BE 인스턴스에서 접수된 탈퇴도 조용한 음성 연결에 적용한다. audio frame마다 DB를 조회하지 않는다.
        var active = new java.util.HashMap<Long, Boolean>();
        // 주기 한 번에 사용자별 DB 결과를 재사용하여 다중 채널이 같은 사용자를 반복 조회하지 않게 한다.
        sessions.forEach((sessionId, entries) -> {
            boolean close = entries.values()
                    .stream()
                    .anyMatch(connection -> connection instanceof VoiceRelayConnection relay
                            && !active.computeIfAbsent(relay.context().userId(), this::isAccountActive));
            if (close)
                forceCloseSession(sessionId);
        });
    }

    private final Map<String, Map<String, GracefulConnection>> sessions = new ConcurrentHashMap<>();

    public void register(String sessionId, String connectionId, GracefulConnection connection) {
        sessions.computeIfAbsent(sessionId, ignored -> new ConcurrentHashMap<>()).put(connectionId, connection);
    }

    /**
     * 지정 연결을 등록에서 제거한다. 세션이 등록되지 않았으면 아무 작업도 하지 않고, 마지막 연결을 빼면 세션 항목도 조건부로 지운다.
     * @param sessionId Voice 세션 ID
     * @param connectionId 종료된 공개 연결 ID
     */
    public void remove(String sessionId, String connectionId) {
        Map<String, GracefulConnection> connections = sessions.get(sessionId);
        if (connections == null) {
            return;
        }

        connections.remove(connectionId);
        if (connections.isEmpty()) {
            sessions.remove(sessionId, connections);
        }
    }

    /**
     * 세션에 현재 등록된 연결에 정상 종료를 요청한다.
     * @param sessionId 종료할 Voice 세션
     * @param reason AI에 전달할 종료 식별자
     * @return 모든 연결의 종료 결과를 합친 future. 등록이 없으면 즉시 완료된다.
     */
    public CompletableFuture<Void> closeSession(String sessionId, String reason) {
        Map<String, GracefulConnection> current = sessions.get(sessionId);
        if (current == null || current.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        // 각 연결의 종료 처리를 시작한 다음 전부의 결과를 묶어 HTTP 완료 요청이 채널 하나만 보고 진행하지 않게 한다.
        var futures = new ArrayList<CompletableFuture<Void>>();
        current.values().forEach(connection -> futures.add(connection.closeGracefully(reason)));

        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
    }

    /**
     * 세션과 등록된 채널을 정상 종료 확인 없이 분리하고 각 연결을 서버 오류 상태로 닫는다.
     * @param sessionId 현재 중계 연결을 끊을 Voice 세션
     */
    public void forceCloseSession(String sessionId) {
        // 먼저 registry에서 분리해 늦은 종료 콜백과 반복 요청이 같은 연결을 재사용하지 않게 한다.
        Map<String, GracefulConnection> current = sessions.remove(sessionId);
        if (current == null) {
            return;
        }

        current.values().forEach(connection -> connection.forceClose(CloseStatus.SERVER_ERROR));
    }

    public interface GracefulConnection {
        CompletableFuture<Void> closeGracefully(String reason);

        void forceClose(CloseStatus status);
    }

    @Override
    public LocalDrainState.Kind drainKind() {
        return LocalDrainState.Kind.VOICE;
    }

    @Override
    public boolean hasLocalState() {
        return !sessions.isEmpty();
    }
}
