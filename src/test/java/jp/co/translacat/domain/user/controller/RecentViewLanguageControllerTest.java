package jp.co.translacat.domain.user.controller;

import jp.co.translacat.domain.user.dto.RecentViewSaveRequestDto;
import jp.co.translacat.domain.user.service.RecentViewService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RecentViewLanguageControllerTest {
    // 대상 언어가 없는 기존 JSON과 영어 지정 JSON을 둘 다 받되 서비스 입력의 언어와 제목은 각각 유지하는지 검증한다.
    @Test
    void recentSaveAcceptsLegacyKoreanAndExplicitEnglishWithOptionalTitle() throws Exception {
        // 준비
        var service = mock(RecentViewService.class);
        when(service.save(any(RecentViewSaveRequestDto.class))).thenReturn(true);
        var mvc = MockMvcBuilders.standaloneSetup(new RecentViewController(service)).build();
        String base = "\"platformCode\":\"SYOSETU\",\"type\":\"NOVEL\",\"novelId\":\"n123aa\","
                + "\"title\":\"原題\",\"titleJa\":\"原題\"";

        // 실행
        mvc.perform(post("/api/v1/recent/save").contentType("application/json").content("{" + base + "}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/recent/save")
                            .contentType("application/json")
                            .content("{" + base + ",\"targetLanguage\":\"en\",\"titleEn\":\"English title\"}"))
                .andExpect(status().isOk());

        // 검증
        // 두 요청이 성공한 뒤 전달 순서대로 DTO를 잡아 언어 기본값과 영어 제목을 각각 확인한다.
        var requests = ArgumentCaptor.forClass(RecentViewSaveRequestDto.class);
        verify(service, times(2)).save(requests.capture());
        assertThat(requests.getAllValues().getFirst().getTargetLanguage()).isEqualTo("ko");
        assertThat(requests.getAllValues().getLast().getTargetLanguage()).isEqualTo("en");
        assertThat(requests.getAllValues().getLast().getTitleEn()).isEqualTo("English title");
    }

    // 지원하지 않는 대상 언어가 HTTP 400으로 종료되며 저장 서비스를 호출하지 않는지 검증한다.
    @Test
    void recentSaveRejectsUnsupportedTargetsBeforeAnyWrite() throws Exception {
        // 준비
        var service = mock(RecentViewService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new RecentViewController(service)).build();

        // 실행
        mvc.perform(post("/api/v1/recent/save")
                            .contentType("application/json")
                            .content("{\"platformCode\":\"SYOSETU\",\"type\":\"NOVEL\",\"novelId\":\"n123aa\","
                                    + "\"title\":\"原題\",\"titleJa\":\"原題\",\"targetLanguage\":\"ja\"}"))
                .andExpect(status().isBadRequest());

        // 검증
        verifyNoInteractions(service);
    }
}
