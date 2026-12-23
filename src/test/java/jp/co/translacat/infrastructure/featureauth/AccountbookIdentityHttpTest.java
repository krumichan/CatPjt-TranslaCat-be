package jp.co.translacat.infrastructure.featureauth;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AccountbookIdentityHttpTest {
    private static final String KEY = "synthetic_accountbook_service_key_01";
    private static final String ACCOUNTS = "/internal/v1/accountbook/accounts";

    /** 비활성 계정은 초대 조회에서 제외하되 장부 승계 상태는 조회할 수 있다. */
    @Test
    void keepsDisplayAndSuccessionVisibilitySeparate() throws Exception {
        // 준비: 활성 계정과 탈퇴 처리 중인 계정을 같은 저장소에서 조회한다.
        var users = mock(UserRepository.class);
        var active = mock(User.class);
        when(active.getId()).thenReturn(7L);
        when(active.getPublicId()).thenReturn("active-member");
        when(active.getUsername()).thenReturn("Active member");
        when(active.isActiveAccount()).thenReturn(true);
        when(users.findByPublicId("active-member")).thenReturn(Optional.of(active));
        var inactive = mock(User.class);
        when(inactive.getId()).thenReturn(9L);
        when(users.findById(9L)).thenReturn(Optional.of(inactive));
        var http = MockMvcBuilders.standaloneSetup(controller(users)).build();

        // 실행 및 검증: 동일한 자격으로 각각의 기존 HTTP 응답과 캐시 정책을 확인한다.
        http.perform(get(ACCOUNTS + "/by-public-id/active-member").header("X-API-KEY", KEY))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("""
                        {"id":7,"publicId":"active-member","username":"Active member"}
                        """, JsonCompareMode.STRICT));
        http.perform(get(ACCOUNTS + "/9").header("X-API-KEY", KEY))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Cache-Control", "no-store"));
        http.perform(get(ACCOUNTS + "/9/status").header("X-API-KEY", KEY))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("""
                        {"userId":9,"active":false}
                        """, JsonCompareMode.STRICT));
    }

    /** 인증이나 식별자 검증을 통과하지 못하면 계정 저장소에 접근하지 않는다. */
    @Test
    void rejectsUnauthorizedAndInvalidLookupsBeforePersistence() throws Exception {
        // 준비: 저장소 호출을 기록하는 테스트 대역으로 HTTP 진입점을 구성한다.
        var users = mock(UserRepository.class);
        var http = MockMvcBuilders.standaloneSetup(controller(users)).build();

        // 실행 및 검증: 인증 없는 요청은 403, 잘못된 숫자 ID는 인증 뒤 404로 처리한다.
        http.perform(get(ACCOUNTS + "/7"))
                .andExpect(status().isForbidden())
                .andExpect(header().string("Cache-Control", "no-store"));
        http.perform(get(ACCOUNTS + "/0/status").header("X-API-KEY", KEY))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Cache-Control", "no-store"));
        verifyNoInteractions(users);
    }

    private static AccountbookIdentityController controller(UserRepository users) {
        var keys = new FeatureServiceKeys(false, "", true, KEY);
        return new AccountbookIdentityController(keys, new AccountbookIdentityDirectory(users));
    }
}
