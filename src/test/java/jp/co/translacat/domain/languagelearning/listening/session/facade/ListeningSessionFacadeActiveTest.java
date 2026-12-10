package jp.co.translacat.domain.languagelearning.listening.session.facade;

import jp.co.translacat.domain.languagelearning.listening.common.enums.ListeningSessionStatus;
import jp.co.translacat.domain.languagelearning.listening.common.enums.ListeningTaskType;
import jp.co.translacat.domain.languagelearning.listening.dto.ListeningApiContract;
import jp.co.translacat.domain.languagelearning.listening.port.ListeningGateway;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ListeningSessionFacadeActiveTest {
    @Mock private ListeningGateway gateway;

    private ListeningSessionFacade facade;

    @BeforeEach
    void setUp() {
        facade = new ListeningSessionFacade(gateway);
    }

    // LL이 활성 세션 없음으로 응답하면 빈 세션을 담은 비활성 상태가 유지되는지 확인한다.
    @Test
    void returnsInactiveViewWhenNoServerSessionExists() {
        // 준비: 활성 여부 판정과 동기화는 LL이 처리한 동일 응답을 전달한다.
        when(gateway.get(7L, "/sessions/active", ListeningApiContract.ActiveSessionView.class))
                .thenReturn(new ListeningApiContract.ActiveSessionView(false, null));

        // 실행
        ListeningApiContract.ActiveSessionView result = facade.active(7L);

        // 검증
        assertThat(result.active()).isFalse();
        assertThat(result.session()).isNull();
    }

    // LL이 생성 중인 듣기 세션을 활성 상태로 반환하면 상태와 세션 객체가 그대로 전달되는지 확인한다.
    @Test
    void returnsServerSessionWhenActiveSessionExists() {
        // 생성 완료 전의 세션을 활성으로 설정해 Core가 LL의 활성 여부를 다시 계산하는지 확인한다.
        LocalDateTime now = LocalDateTime.now();
        ListeningApiContract.SessionView session = new ListeningApiContract.SessionView(-99L, -11L,
                ListeningSessionStatus.IN_PROGRESS, List.of(ListeningTaskType.DICTATION), 0, 0, 0L, now, now,
                now.plusHours(2), List.of(),
                jp.co.translacat.domain.languagelearning.listening.common.enums.ListeningDailySetStatus.GENERATING, 5,
                0, null, 0, true);
        when(gateway.get(7L, "/sessions/active", ListeningApiContract.ActiveSessionView.class))
                .thenReturn(new ListeningApiContract.ActiveSessionView(true, session));

        // 실행
        ListeningApiContract.ActiveSessionView result = facade.active(7L);

        // 응답의 활성 플래그와 세션 객체 동일성을 확인한다. 객체를 다시 만들면 상위 서비스의 상태 정보가 빠질 수 있다.
        assertThat(result.active()).isTrue();
        assertThat(result.session()).isSameAs(session);
    }
}
