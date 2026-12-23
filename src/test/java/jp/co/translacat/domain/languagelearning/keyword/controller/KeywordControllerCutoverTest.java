package jp.co.translacat.domain.languagelearning.keyword.controller;

import jp.co.translacat.domain.languagelearning.common.enums.KeywordType;
import jp.co.translacat.domain.languagelearning.keyword.dto.request.KeywordCreateRequestDto;
import jp.co.translacat.domain.languagelearning.keyword.facade.LanguageLearningKeywordFacade;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.global.security.UserPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.RequestMapping;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class KeywordControllerCutoverTest {
    // 관리자 키워드의 공개 경로와 관리자 역할 제한이 이관 후에도 유지되는지 리플렉션으로 확인한다.
    @Test
    void externalAdminPathAndSecurityAnnotationRemainStable() {
        var type = AdminLanguageLearningKeywordController.class;
        assertArrayEquals(new String[] {"/api/v1/admin/language-learning/system-keywords"},
                type.getAnnotation(RequestMapping.class).value());
        assertEquals("hasRole('ADMIN')", type.getAnnotation(PreAuthorize.class).value());
    }

    // 관리자 키워드 조회와 추가가 인증 주체의 ID 및 동일한 요청 객체로 파사드에 전달되는지 확인한다.
    @Test
    void adminMethodsForwardAuthenticatedActorWithoutSyntheticRoleOrId() {
        var facade = mock(LanguageLearningKeywordFacade.class);
        var user = mock(User.class);
        when(user.getId()).thenReturn(900L);
        var principal = new UserPrincipal(user);
        var controller = new AdminLanguageLearningKeywordController(facade);
        var request = new KeywordCreateRequestDto("IT", KeywordType.TOPIC, null, null, null);

        // 같은 관리자 주체로 목록을 읽고 키워드를 추가해 두 경로의 행위자 전달을 검사한다.
        controller.getSystemKeywords(principal);
        controller.createSystemKeyword(principal, request);

        // 두 호출이 끝난 뒤 파사드에서 받은 관리자 ID와 추가 요청을 직접 대조한다.
        verify(facade).getSystemKeywordsForAdmin(900L);
        verify(facade).createSystemKeyword(900L, request);
    }
}
