package jp.co.translacat.infrastructure.featureauth;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.stream.IntStream;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AccountbookIdentityControllerBatchTest {
    private final FeatureServiceKeys keys = mock(FeatureServiceKeys.class);
    private final UserRepository users = mock(UserRepository.class);
    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(
                new AccountbookIdentityController(keys, new AccountbookIdentityDirectory(users)),
                new AccountbookIdentityController.Batch(keys, users)).build();
        when(keys.isAccountbook("accountbook")).thenReturn(true);
    }

    /** 표시할 계정만 반환하고 유효한 한 요청에 계정 저장소를 한 번 호출한다. */
    @Test
    void batchesDistinctIdsAndReturnsOnlyActiveDisplayFields() throws Exception {
        // 준비: 중복 ID와 미존재 계정, 삭제 중인 계정을 같은 요청에 포함한다.
        var active = mock(User.class);
        when(active.isActiveAccount()).thenReturn(true);
        when(active.getId()).thenReturn(9L);
        when(active.getPublicId()).thenReturn("TC-ACTIVE");
        when(active.getUsername()).thenReturn("active");
        var inactive = mock(User.class);
        when(users.findAllById(List.of(9L, 8L, 7L))).thenReturn(List.of(active, inactive));

        // 실행과 검증: 이메일 등 계정의 내부 필드와 삭제 중인 계정은 내보내지 않는다.
        mockMvc.perform(get("/internal/v1/accountbook/accounts/0")
                        .param("ids", "9", "8", "9", "7").header("X-API-KEY", "accountbook"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("""
                        [{"id":9,"publicId":"TC-ACTIVE","username":"active"}]
                        """, org.springframework.test.json.JsonCompareMode.STRICT));
        verify(users).findAllById(List.of(9L, 8L, 7L));
        verifyNoMoreInteractions(users);
    }

    /** 키 검사와 입력 한도가 실패하면 저장소 접근 없이 종료한다. */
    @Test
    void rejectsForeignKeyAndInvalidIdsWithoutRepositoryAccess() throws Exception {
        var path = "/internal/v1/accountbook/accounts/0";
        mockMvc.perform(get(path).param("ids", "broken").header("X-API-KEY", "other"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get(path).param("ids", "1", "0").header("X-API-KEY", "accountbook"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get(path).param("ids", IntStream.rangeClosed(1, 101)
                                .mapToObj(Integer::toString).toArray(String[]::new))
                        .header("X-API-KEY", "accountbook"))
                .andExpect(status().isBadRequest());

        // 검증: 매개변수가 없는 ID 0의 기존 단건 동작도 그대로다.
        mockMvc.perform(get(path).header("X-API-KEY", "accountbook"))
                .andExpect(status().isNotFound());
        verifyNoInteractions(users);
    }
}
