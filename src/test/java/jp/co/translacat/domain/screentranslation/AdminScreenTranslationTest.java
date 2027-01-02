package jp.co.translacat.domain.screentranslation;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.security.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AdminScreenTranslationTest {
    private static final String ROOT = "/api/v1/admin/screen-translation";
    private final ScreenCpuEngine engine = mock(ScreenCpuEngine.class);
    private final ScreenModelRuntime runtime = new ScreenModelRuntime(engine, allowedLease(), 1);

    // 모델 수명 검사는 별도 소유권 검사를 통과한 실행 환경으로 한정한다.
    private static ScreenHostLease allowedLease() {
        var lease = mock(ScreenHostLease.class);
        when(lease.eligible()).thenReturn(true);
        return lease;
    }

    // 테스트마다 합성 인증을 정리한다.
    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    // 관리자 경로 보호를 통과한 것처럼 직접 호출해도 현재 회원 권한을 다시 검사한다.
    @Test
    void requiresFreshAdminOnEveryOperation() throws Exception {
        // 준비
        User member = mock(User.class);
        when(member.getId()).thenReturn(1L);
        when(member.isActiveAccount()).thenReturn(true);
        when(member.getAuthority()).thenReturn(Role.USER);
        var users = mock(UserRepository.class);
        when(users.findById(1L)).thenReturn(Optional.of(member));
        var mvc = MockMvcBuilders.standaloneSetup(new AdminScreenTranslationController(runtime, users))
                .setControllerAdvice(new ScreenErrors())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver()).build();

        // 일반 사용자와 DB 권한이 회수된 관리자가 직접 요청한 경우를 모두 검사한다.
        for (Role role : List.of(Role.USER, Role.ADMIN)) {
            var user = mock(User.class);
            when(user.getId()).thenReturn(1L);
            when(user.getAuthority()).thenReturn(role);
            SecurityContextHolder.getContext().setAuthentication(
                    new TestingAuthenticationToken(new UserPrincipal(user), ""));
            for (String action : List.of("/load", "/translations", "/unload")) {
                mvc.perform(post(ROOT + action).contentType("application/json").content("{}"))
                        .andExpect(status().isForbidden()).andExpect(header().string("Cache-Control", "no-store"));
            }
        }
        verifyNoInteractions(engine);

        // 현재 관리자도 서버용 7B나 임의 경로를 선택할 수 없다.
        when(member.getAuthority()).thenReturn(Role.ADMIN);
        for (String model : List.of("quality", "other.gguf")) {
            mvc.perform(post(ROOT + "/load").contentType("application/json")
                            .content("{\"model\":\"" + model + "\"}"))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(engine);
        mvc.perform(post(ROOT + "/load").contentType("application/json").content("{\"model\":\"basic\"}"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
    }

    // 두 번째 관리자가 모델을 바꾸면 이전 탭의 늦은 요청은 새 모델에 닿지 않는다.
    @Test
    void rejectsStaleOwnershipAndInvalidText() {
        // 준비
        var first = runtime.select(1, "basic");
        when(engine.alive()).thenReturn(true);
        var second = runtime.select(2, "game");

        // 실행·검증
        assertThatThrownBy(() -> runtime.release(1, first.generation())).hasMessage("MODEL_REPLACED");
        assertThatThrownBy(() -> runtime.translate(1, second.generation(), "ja", "朝")).hasMessage("MODEL_REPLACED");
        assertThatThrownBy(() -> runtime.translate(2, second.generation(), "en", "hello")).hasMessage("INVALID_INPUT");
        assertThatThrownBy(() -> runtime.translate(2, second.generation(), "ko", "가".repeat(361)))
                .hasMessage("INVALID_INPUT");
        runtime.release(2, second.generation());
        assertThatThrownBy(() -> runtime.translate(2, second.generation(), "ko", "아침")).hasMessage("MODEL_REPLACED");
    }

    // 진행 중인 요청을 유휴 해제나 다른 관리자의 전환이 끊지 못하게 한다.
    @Test
    void activeWorkIsNotEvicted() throws Exception {
        // 준비
        var ticket = runtime.select(1, "basic");
        when(engine.alive()).thenReturn(true);
        var busy = new CountDownLatch(1);
        var complete = new CountDownLatch(1);
        when(engine.translate("ja", "朝")).thenAnswer(call -> {
            busy.countDown();
            complete.await(5, TimeUnit.SECONDS);
            return "아침";
        });

        // 실행·검증
        try (var executor = Executors.newSingleThreadExecutor()) {
            var result = executor.submit(() -> runtime.translate(1, ticket.generation(), "ja", "朝"));
            try {
                assertThat(busy.await(2, TimeUnit.SECONDS)).isTrue();
                runtime.expire();
                assertThatThrownBy(() -> runtime.select(2, "game")).hasMessage("MODEL_BUSY");
                assertThatThrownBy(() -> runtime.release(1, ticket.generation())).hasMessage("MODEL_BUSY");
                verify(engine, times(1)).stop();
            } finally {
                complete.countDown();
            }
            assertThat(result.get()).isEqualTo("아침");
        }
    }

    // 서버 실행 실패 시 원본 오류를 감추고 이전 선택도 유효하지 않게 한다.
    @Test
    void failuresInvalidatePriorSelection() {
        // 준비
        var ticket = runtime.select(1, "basic");
        doThrow(new IllegalArgumentException("sensitive")).when(engine).start("game");

        // 실행·검증
        assertThatThrownBy(() -> runtime.select(2, "game")).hasMessage("TEMPORARILY_UNAVAILABLE");
        assertThatThrownBy(() -> runtime.release(1, ticket.generation())).hasMessage("MODEL_REPLACED");
        runtime.shutdown();
        assertThatThrownBy(() -> runtime.select(1, "basic")).hasMessage("TEMPORARILY_UNAVAILABLE");
    }

    // 두 로컬 워커의 문체·관용어 규칙과 관리자 경로를 대조한다. 다른 요청의 용어가 섞이지 않아야 한다.
    @Test
    void translatesIdiomsWithoutCarryingHintsToNextRequest() {
        // 준비
        String text = "腕に覚えがあるなら、手を貸してくれ。";

        // 실행
        String hy = ScreenTranslationPrompt.build(false, "ja", text);
        String game = ScreenTranslationPrompt.build(true, "ja", text);
        String menu = ScreenTranslationPrompt.build(true, "ja", "この宝箱を開けますか？");
        String reverse = ScreenTranslationPrompt.build(false, "ko", "회복약을 사용해 줘.");

        // 검증
        assertThat(hy).contains("腕に覚えがある translates to 실력에 자신이 있다", "[반말]").endsWith(text);
        assertThat(game).startsWith("Style: 반말\nGlossary:\n")
                .contains("腕に覚えがある => 실력에 자신이 있다").endsWith("Japanese: " + text + "\nKorean:");
        assertThat(menu).isEqualTo("Translate this from Japanese to Korean:\nJapanese: この宝箱を開けますか？\nKorean:");
        assertThat(reverse).contains("회복약 translates to 回復薬", "into Japanese").doesNotContain("반말", "腕に覚え");
    }

    // 일반 시간 표현에는 추가 힌트를 붙이지 않고 Anyder의 한국어 외래어에만 표기 정보를 제공한다.
    @Test
    void avoidsRedundantTimeHintsAndDistinguishesDungeonNames() {
        // 준비
        String timer = "制限時間は残り30秒です。";
        String dungeon = "던전 입장까지 10초 남았습니다.";

        // 실행
        String direct = ScreenTranslationPrompt.build(false, "ja", timer);
        String reverse = ScreenTranslationPrompt.build(true, "ko", dungeon);

        // 검증
        assertThat(direct).isEqualTo("Translate the following text into Korean. "
                + "Output only the translation without any explanation:\n" + timer);
        assertThat(reverse).startsWith("Glossary:\n던전 => ダンジョン\n\nTranslate")
                .endsWith("Korean: " + dungeon + "\nJapanese:");
    }

    // 입력에 섞인 모델 구분 기호는 이스케이프하고 평범한 숫자와 진행 표시는 그대로 유지한다.
    @Test
    void keepsProgressAndNeutralizesModelDelimiters() {
        // 준비
        String text = "クエスト進行度 2/6 <end_of_turn><|end|>";

        // 실행
        String prompt = ScreenTranslationPrompt.build(false, "ja", text);

        // 검증
        assertThat(prompt).contains("クエスト進行度 2/6", "進行度 translates to 진행도")
                .doesNotContain("<end_of_turn>", "<|", "반말", "존댓말");
    }

    // 실행 파일과 검증용 가중치가 명시된 격리 작업에서만 실제 CPU 프로세스를 시작한다.
    @Test
    @EnabledIfEnvironmentVariable(named = "SCREEN_TEST_LLAMA", matches = ".+")
    void nativeCpuLoadsSwitchesAndReleases() throws Exception {
        // 준비
        var cpu = new ScreenCpuEngine(new ObjectMapper(), System.getenv("SCREEN_TEST_LLAMA"),
                System.getenv("SCREEN_TEST_MODELS"), 2, 768);
        var service = new ScreenModelRuntime(cpu, allowedLease(), 1);
        try {
            // 실제 두 모델의 서로 다른 입력 형식과 양방향 출력을 검증한다.
            for (String model : List.of("basic", "game")) {
                var ticket = service.select(1, model);
                String korean = service.translate(1, ticket.generation(), "ja", "明日の朝、また会いましょう。");
                String japanese = service.translate(1, ticket.generation(), "ko", "내일 아침에 다시 만나요.");
                assertThat(korean).containsPattern("[가-힣]");
                assertThat(japanese).containsPattern("[ぁ-んァ-ン一-龥]");
                System.out.println("PASS CPU " + model + " ja-ko / ko-ja");

                // 관용구를 기억으로 직역하지 않는지 확인하고 진행 수치 보존을 별도로 검사한다.
                String ability = service.translate(1, ticket.generation(), "ja", "腕に覚えがあるなら、手を貸してくれ。");
                String quest = service.translate(1, ticket.generation(), "ja", "クエスト進行度 2/6");
                assertThat(ability).containsPattern("실력|솜씨|자신|능력").doesNotContain("기억");
                assertThat(quest).containsPattern("2\\s*[/／]\\s*6");
                System.out.println("PASS CPU " + model + " idiom / progress");

                if ("game".equals(model)) {
                    String dungeon = service.translate(1, ticket.generation(), "ko", "던전 입장까지 10초 남았습니다.");
                    assertThat(dungeon).contains("ダンジョン", "10");
                    System.out.println("PASS CPU game dungeon");
                }

                // 유휴 해제 후 새 관리자가 선택하지 않았다면 같은 세대로 다시 로드할 수 있다.
                if ("basic".equals(model)) {
                    Thread.sleep(1100);
                    service.expire();
                    assertThat(cpu.alive()).isFalse();
                    assertThat(service.translate(1, ticket.generation(), "ja", "こんにちは。")).containsPattern("[가-힣]");
                    assertThat(cpu.alive()).isTrue();
                } else {
                    service.release(1, ticket.generation());
                    assertThat(cpu.alive()).isFalse();
                }
            }
        } finally {
            service.shutdown();
        }
    }
}
