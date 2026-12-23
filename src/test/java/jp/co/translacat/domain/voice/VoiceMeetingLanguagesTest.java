package jp.co.translacat.domain.voice;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.voice.config.VoicePolicyProperties;
import jp.co.translacat.domain.voice.dto.request.VoiceSessionCreateRequestDto;
import jp.co.translacat.domain.voice.entity.VoiceSegment;
import jp.co.translacat.domain.voice.entity.VoiceSession;
import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.enums.VoiceMode;
import jp.co.translacat.domain.voice.enums.VoiceProcessingMode;
import jp.co.translacat.domain.voice.enums.VoiceSegmentStatus;
import jp.co.translacat.domain.voice.enums.VoiceSourceLanguageMode;
import jp.co.translacat.domain.voice.mapper.VoiceResponseMapper;
import jp.co.translacat.domain.voice.model.VoiceStreamContext;
import jp.co.translacat.domain.voice.repository.VoiceSegmentRepository;
import jp.co.translacat.domain.voice.repository.VoiceSessionChannelRepository;
import jp.co.translacat.domain.voice.repository.VoiceSessionRepository;
import jp.co.translacat.domain.voice.repository.VoiceUsageLedgerRepository;
import jp.co.translacat.domain.voice.service.VoiceFinalResultCommandService;
import jp.co.translacat.domain.voice.service.VoiceSessionCommandService;
import jp.co.translacat.domain.voice.service.VoiceSourceReadingService;
import jp.co.translacat.domain.voice.service.VoiceStreamCommandService;
import jp.co.translacat.domain.voice.service.VoiceTranslationRetryQueryService;
import jp.co.translacat.domain.voice.service.VoiceUsageQueryService;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.domain.voice.websocket.service.VoiceAiEventProcessor;
import jp.co.translacat.domain.voice.websocket.service.VoiceAiStreamClient;
import jp.co.translacat.domain.voice.websocket.service.VoiceRelayConnection;
import jp.co.translacat.global.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.WebSocketSession;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 회의 언어의 선택 순서가 공개 요청, 재연결, 발화와 이력에 동일하게 반영되는지 확인한다. */
class VoiceMeetingLanguagesTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final VoiceResponseMapper responses = new VoiceResponseMapper(mapper);
    private final EntityManager entityManager = mock(EntityManager.class);
    private final VoiceSessionRepository sessions = mock(VoiceSessionRepository.class);
    private final VoiceSegmentRepository segments = mock(VoiceSegmentRepository.class);
    private final VoiceUsageLedgerRepository usage = mock(VoiceUsageLedgerRepository.class);
    private final VoicePolicyProperties policy = new VoicePolicyProperties(
            3_600_000, 7_200_000, 6_400, 3_000, 100, 30, 3_000, 10, 3, 25_000, 90, 300, 250, 10_000, 0.8, 0.85, 3);
    private final VoiceSessionCommandService commands = new VoiceSessionCommandService(
            entityManager, sessions, mock(VoiceSessionChannelRepository.class), segments, usage, policy, mapper);
    private final VoiceFinalResultCommandService finals = new VoiceFinalResultCommandService(
            sessions, segments, usage, mock(VoiceStreamCommandService.class), mapper,
            mock(VoiceSourceReadingService.class));

    // 잘못된 목록은 사용자 잠금과 새 세션 생성 전에 거절한다.
    @ParameterizedTest
    @ValueSource(strings = {"[]", "[\"ko\"]", "[\"ko\",\"KO\"]", "[\"ja\",\"ko\"]",
            "[\"ko\",\"fr\"]", "[\"ko\",null]", "[\"ko\",\"ja\",\"en\",\"de\",\"fr\",\"es\",\"pt\"]"})
    void invalidSelectionFailsBeforeAccountLock(String json) throws Exception {
        // 준비
        String body = "{\"mode\":\"MIC\",\"targetLanguage\":\"ko\",\"meetingLanguages\":" + json + "}";
        var request = mapper.readValue(body, VoiceSessionCreateRequestDto.class);

        // 실행 및 검증
        assertThatThrownBy(() -> commands.create(1L, request)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(entityManager, sessions);
    }

    // 수동 감지와 양방향 언어 선택은 동시에 지정할 수 없다.
    @Test
    void manualInputCannotEnableMeetingLanguages() {
        // 준비
        var request = new VoiceSessionCreateRequestDto(VoiceMode.MIC, VoiceSourceLanguageMode.MANUAL, "ko",
                true, Map.of(VoiceChannel.SELF, "ja"), VoiceProcessingMode.LIVE, List.of("ko", "ja"));

        // 실행 및 검증
        assertThatThrownBy(() -> commands.create(1L, request)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(entityManager, sessions);
    }

    // 기존 단방향과 마이크 다국어 세션의 저장 정책, 이력 조회와 다시 열기 프레임을 대조한다.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void historyAndReconnectKeepTheSameOrder(boolean enabled) throws Exception {
        // 준비: 기존 요청과 대문자가 섞인 새 요청을 같은 서비스로 처리한다.
        var session = create(enabled ? List.of("KO", "ja", "EN") : null);
        var client = new VoiceAiStreamClient(mapper, policy, "http://localhost", "unused");

        // 실행
        String frame = ReflectionTestUtils.invokeMethod(client, "buildStreamOpen", context(session));
        var history = mapper.valueToTree(responses.toSessionResponse(session, List.of()));
        var open = mapper.readTree(frame);

        // 검증: 생략한 설정은 두 응답에 모두 나오지 않는다.
        assertThat(open.path("sourceLanguageMode").asText()).isEqualTo("AUTO");
        assertThat(open.has("meetingLanguages")).isEqualTo(enabled);
        assertThat(history.has("meetingLanguages")).isEqualTo(enabled);
        if (enabled) {
            assertThat(open.path("meetingLanguages")).isEqualTo(mapper.readTree("[\"ko\",\"ja\",\"en\"]"));
            assertThat(history.path("meetingLanguages")).isEqualTo(open.path("meetingLanguages"));
        }
    }

    // 일반, 역방향, 제삼 언어와 미감지 발화 모두 현재 발화 기준으로 저장하고 재시도한다.
    @ParameterizedTest
    @CsvSource({"ko,ja", "ja,ko", "en,ko", ",ko"})
    void failedUtteranceRetainsItsOwnTargetForRetry(String detected, String expected) {
        // 준비
        var session = create(List.of("ko", "ja", "en"));
        var stream = context(session);
        var event = event(stream, detected, expected);

        // 실행: 원문을 먼저 저장한 후 번역 실패를 시뮬레이션한다.
        var stored = finals.persistTranscriptFinal(stream, event, 1L);
        stored.markTranslationFailed("TRANSLATION_TIMEOUT");
        when(segments.findByIdAndSession_IdAndSession_User_Id(7L, session.getId(), 1L))
                .thenReturn(Optional.of(stored));
        var retry = new VoiceTranslationRetryQueryService(segments).prepare(1L, session.getId(), 7L);

        // 검증: 혼용 발화의 자동 감지를 유지하고 원래 방향으로 재번역한다.
        assertThat(responses.toSegmentResponse(stored).targetLanguage()).isEqualTo(expected);
        assertThat(retry.targetLanguage()).isEqualTo(expected);
        assertThat(retry.sourceLanguage()).isEqualTo("auto");
        assertThat(session.getTargetLanguage()).isEqualTo("ko");
    }

    // 원문을 놓쳐 완료 이벤트로 복원할 때도 역방향이 유지되며 다른 방향의 재전송을 거절한다.
    @Test
    void completedOnlyRecoveryAndDuplicatesRespectTheStoredTarget() {
        // 준비
        var stream = context(create(List.of("ko", "ja")));
        var event = event(stream, "ko", "ja");

        // 실행
        VoiceSegment stored = finals.persistCompleted(stream, event, 1, 1);
        when(segments.findByPipelineCompletedEventId("event")).thenReturn(Optional.of(stored));
        var mismatch = event.deepCopy().put("targetLanguage", "ko");

        // 검증: 올바른 중복은 사용량을 한 번만 기록한다.
        assertThat(stored.getStatus()).isEqualTo(VoiceSegmentStatus.COMPLETED);
        assertThat(stored.getTargetLanguage()).isEqualTo("ja");
        assertThat(finals.persistCompleted(stream, event, 1, 1)).isSameAs(stored);
        assertThatThrownBy(() -> finals.persistCompleted(stream, mismatch, 1, 1))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo(VoiceErrorCode.TARGET_LANGUAGE_CONFLICT));
        verify(usage).save(any());
    }

    // 미리보기는 현재 발화에서 허용한 방향만 중계하며 저장이나 과금을 하지 않는다.
    @Test
    void partialPreviewValidatesCurrentDirection() throws Exception {
        // 준비
        var stream = context(create(List.of("ko", "ja", "en")));
        var relay = new VoiceRelayConnection(stream, mock(WebSocketSession.class), policy, error -> {
            throw new AssertionError(error);
        });
        var processor = new VoiceAiEventProcessor(mapper, finals, mock(VoiceStreamCommandService.class),
                mock(VoiceUsageQueryService.class), mock(VoiceSourceReadingService.class));
        var preview = event(stream, "ko", "ja").put("type", "TRANSCRIPT_PARTIAL").put("revision", 1);

        // 실행
        var result = mapper.readTree(processor.process(relay, preview.toString()).publicJson());

        // 검증: 선택했던 세 번째 언어도 역방향 대상이 아니다.
        assertThat(result.path("targetLanguage").asText()).isEqualTo("ja");
        var invalid = preview.put("revision", 2).put("targetLanguage", "en");
        assertThatThrownBy(() -> processor.process(relay, invalid.toString())).isInstanceOf(BusinessException.class);
        verifyNoInteractions(segments);
        verify(usage, never()).save(any());
    }

    // 정상 완료 후 늦은 번역 오류를 받아도 DB와 공개 화면을 번역 실패로 되돌리지 않는다.
    @Test
    void lateFailureDoesNotOverwriteCompletedTranslation() {
        // 준비
        var stream = context(create(List.of("ko", "ja")));
        var relay = new VoiceRelayConnection(stream, mock(WebSocketSession.class), policy, error -> {
            throw new AssertionError(error);
        });
        var processor = new VoiceAiEventProcessor(mapper, finals, mock(VoiceStreamCommandService.class),
                mock(VoiceUsageQueryService.class), mock(VoiceSourceReadingService.class));
        var completed = event(stream, "ko", "ja");
        var stored = finals.persistCompleted(stream, completed, 1, 1);
        when(segments.findBySession_IdAndChannelAndUtteranceSequence(stream.sessionId(), VoiceChannel.SELF, 1))
                .thenReturn(Optional.of(stored));

        // 실행
        var failure = completed.deepCopy().put("type", "VOICE_PIPELINE_FAILED").put("eventId", "late");
        failure.putObject("error").put("stage", "TRANSLATION").put("code", "TRANSLATION_TIMEOUT");
        var result = processor.process(relay, failure.toString());

        // 검증
        assertThat(result.suppressed()).isTrue();
        assertThat(stored.getStatus()).isEqualTo(VoiceSegmentStatus.COMPLETED);
        assertThat(stored.getTranslatedText()).isEqualTo("こんにちは");
    }

    // 마이크 입력의 저장 정책을 실제 생성 서비스에서 캡처한다.
    private VoiceSession create(List<String> languages) {
        var user = mock(User.class);
        when(entityManager.find(User.class, 1L, LockModeType.PESSIMISTIC_WRITE)).thenReturn(user);
        when(user.getAuthority()).thenReturn(Role.USER);
        when(user.isActiveAccount()).thenReturn(true);

        // 세션 저장 결과를 같은 소유자와 발화 저장 요청에 연결한다.
        var request = new VoiceSessionCreateRequestDto(VoiceMode.MIC, VoiceSourceLanguageMode.AUTO, "ko",
                true, Map.of(), VoiceProcessingMode.LIVE, languages);
        commands.create(1L, request);
        var captured = ArgumentCaptor.forClass(VoiceSession.class);
        verify(sessions).save(captured.capture());
        var session = captured.getValue();
        when(sessions.findOwnedForUpdate(session.getId(), 1L)).thenReturn(Optional.of(session));
        return session;
    }

    // 이전 채널 잠금이 일본어여도 감지한 발화가 우선하는지 검사한다.
    private VoiceStreamContext context(VoiceSession session) {
        return new VoiceStreamContext(1L, session.getId(), VoiceChannel.SELF, "stream",
                VoiceMode.MIC, VoiceSourceLanguageMode.AUTO, null, "ja", "ko", session.getPolicySnapshot(), 0);
    }

    // 인식과 번역 경계를 포함하는 한 발화의 이벤트를 구성한다.
    private ObjectNode event(VoiceStreamContext stream, String detected, String target) {
        return mapper.createObjectNode().put("type", "VOICE_PIPELINE_COMPLETED")
                .put("sessionId", stream.sessionId()).put("channel", "SELF").put("eventId", "event")
                .put("utteranceSequence", 1).put("detectedLanguage", detected).put("targetLanguage", target)
                .put("sourceText", "안녕하세요").put("translatedText", "こんにちは")
                .put("startedAtOffsetMs", 0).put("endedAtOffsetMs", 1_000).put("speechDurationMs", 1_000);
    }
}
