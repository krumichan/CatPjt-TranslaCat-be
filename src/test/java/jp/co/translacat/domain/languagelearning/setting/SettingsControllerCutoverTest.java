package jp.co.translacat.domain.languagelearning.setting;

import jp.co.translacat.domain.languagelearning.setting.controller.AdminLanguageLearningSettingController;
import jp.co.translacat.domain.languagelearning.setting.controller.LanguageLearningSettingController;
import jp.co.translacat.domain.languagelearning.setting.facade.AdminLanguageLearningSettingFacade;
import jp.co.translacat.domain.languagelearning.setting.facade.LanguageLearningSettingFacade;
import jp.co.translacat.domain.languagelearning.setting.port.AdminSettingsGateway;
import jp.co.translacat.domain.languagelearning.setting.port.UserSettingsGateway;
import jp.co.translacat.global.security.UserPrincipal;
import jp.co.translacat.support.SettingsSnapshotFixtures;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SettingsControllerCutoverTest {
    @Configuration
    @EnableMethodSecurity
    static class ConfigurationForTest {
        @Bean
        AdminSettingsGateway gateway() {
            return mock(AdminSettingsGateway.class);
        }

        @Bean
        AdminLanguageLearningSettingFacade facade(AdminSettingsGateway gateway) {
            return new AdminLanguageLearningSettingFacade(gateway);
        }

        @Bean
        AdminLanguageLearningSettingController controller(AdminLanguageLearningSettingFacade facade) {
            return new AdminLanguageLearningSettingController(facade);
        }
    }

    // 보안 컨텍스트의 역할과 별개로 컨트롤러에서 사용할 테스트 사용자 ID를 고정한 주체를 반환한다.
    private UserPrincipal principal() {
        var principal = mock(UserPrincipal.class);
        when(principal.getId()).thenReturn(987L);
        return principal;
    }

    // 사용자 설정 조회가 로그인 ID로 한 번 실행되고 기존 성공 코드와 응답 DTO를 반환하는지 확인한다.
    @Test
    void userGetPreservesTheExternalEnvelopeAndAuthenticatedId() {
        var gateway = mock(UserSettingsGateway.class);
        var principal = principal();
        when(gateway.get(987L)).thenReturn(SettingsSnapshotFixtures.userDto());

        // 인증 객체를 외부 컨트롤러에 넘긴 뒤 성공 봉투와 게이트웨이가 받은 ID를 각각 검사한다.
        var response = new LanguageLearningSettingController(new LanguageLearningSettingFacade(gateway)).get(principal);
        assertEquals(200, response.getResultCode());
        assertEquals("OK", response.getMessage());
        assertSame(SettingsSnapshotFixtures.userDto().getClass(), response.getBody().getClass());
        verify(gateway).get(987L);
    }

    // 일반 사용자 권한으로 설정 컨트롤러의 Spring 프록시를 호출하면 LL 게이트웨이 전에 거부되는지 확인한다.
    @Test
    void nonAdminCannotInvokeAdminReadEvenThroughTheSpringProxy() {
        try (var context = new AnnotationConfigApplicationContext(ConfigurationForTest.class)) {
            var principal = principal();
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                    principal, "", List.of(new SimpleGrantedAuthority("ROLE_USER"))));

            // 실제 메서드 보안 프록시가 호출을 차단하는지 확인하고 원격 설정 조회가 시작되지 않았음을 검사한다.
            assertThrows(AccessDeniedException.class,
                    () -> context.getBean(AdminLanguageLearningSettingController.class).get(principal));
            verifyNoInteractions(context.getBean(AdminSettingsGateway.class));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    // 관리자가 설정을 읽으면 실제 관리자 ID로 원격 조회하고 설정 본문을 한 응답에 담는지 확인한다.
    @Test
    void adminReadUsesTheRealAuthenticatedIdAndOneEnvelope() {
        try (var context = new AnnotationConfigApplicationContext(ConfigurationForTest.class)) {
            var principal = principal();
            var gateway = context.getBean(AdminSettingsGateway.class);
            when(gateway.getSettings(987L)).thenReturn(SettingsSnapshotFixtures.adminDto());
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                    principal, "", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));

            // 관리자 인증을 구성한 뒤 같은 프록시로 호출해 200 응답과 기존 설정값이 돌아오는지 확인한다.
            var response = context.getBean(AdminLanguageLearningSettingController.class).get(principal);
            assertEquals(200, response.getResultCode());
            assertEquals(5, response.getBody().defaultDailySentenceCount());
            verify(gateway).getSettings(987L);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
