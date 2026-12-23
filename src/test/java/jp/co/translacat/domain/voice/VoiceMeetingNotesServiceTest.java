package jp.co.translacat.domain.voice;

import jp.co.translacat.domain.voice.entity.VoiceSegment;
import jp.co.translacat.domain.voice.entity.VoiceSession;
import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.enums.VoiceSessionStatus;
import jp.co.translacat.domain.voice.model.VoiceMeetingNotes;
import jp.co.translacat.domain.voice.repository.VoiceSegmentRepository;
import jp.co.translacat.domain.voice.repository.VoiceSessionRepository;
import jp.co.translacat.domain.voice.service.VoiceMeetingNotesService;
import jp.co.translacat.domain.voice.service.VoiceMeetingNotesSnapshotReader;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.infrastructure.client.ai.server.voice.VoiceMeetingNotesClient;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VoiceMeetingNotesServiceTest {
    private final VoiceSessionRepository sessions = mock(VoiceSessionRepository.class);
    private final VoiceSegmentRepository segments = mock(VoiceSegmentRepository.class);
    private final VoiceMeetingNotesClient client = mock(VoiceMeetingNotesClient.class);
    private final VoiceMeetingNotesService service = new VoiceMeetingNotesService(
            new VoiceMeetingNotesSnapshotReader(sessions, segments), client);

    /** 다른 계정이 세션 ID를 알더라도 원문 조회와 모델 호출을 시작하지 않는다. */
    @Test
    void rejectsUnownedSessionBeforeReadingTranscripts() {
        when(sessions.findByIdAndUser_Id("foreign", 7L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.generate(7L, "foreign", null))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", VoiceErrorCode.NOT_FOUND);
        verifyNoInteractions(segments, client);
    }

    /** 두 채널을 시간순으로 받은 뒤 해당 발화의 실제 시각을 회의록에 표시한다. */
    @Test
    void ordersBothChannelsAndUsesRealEvidenceOffset() {
        configureSession(VoiceSessionStatus.ACTIVE, true);
        VoiceSegment late = mock(VoiceSegment.class);
        when(late.getSourceText()).thenReturn("그 제안은 검토 중입니다.");
        when(late.getChannel()).thenReturn(VoiceChannel.REMOTE);
        when(late.getStartedAtOffsetMs()).thenReturn(2500L);
        when(late.getErrorCode()).thenReturn(VoiceErrorCode.AI_LANGUAGE_MISMATCH);
        VoiceSegment early = mock(VoiceSegment.class);
        when(early.getSourceText()).thenReturn("오늘 안을 검토합시다.");
        when(early.getChannel()).thenReturn(VoiceChannel.SELF);
        when(early.getStartedAtOffsetMs()).thenReturn(300L);
        when(segments.findBySession_IdAndSourceTextIsNotNullOrderByStartedAtOffsetMsAscIdAsc(
                "own", PageRequest.of(0, VoiceMeetingNotes.MAX_SEGMENTS + 1)))
                .thenReturn(List.of(early, late));

        when(client.generate(any())).thenAnswer(invocation -> {
            VoiceMeetingNotes.Snapshot input = invocation.getArgument(0);
            assertThat(input.segments()).extracting(VoiceMeetingNotes.Source::channel)
                    .containsExactly(VoiceChannel.SELF, VoiceChannel.REMOTE);
            assertThat(input.segments().getLast().uncertain()).isTrue();
            return notes(2);
        });
        VoiceMeetingNotes.Result result = service.generate(7L, "own", null);

        assertThat(result.finalVersion()).isFalse();
        assertThat(result.segmentCount()).isEqualTo(2);
        assertThat(result.topics().getFirst().offsetMs()).isEqualTo(2500L);
    }

    /** 비저장 완료에서는 화면의 원문을 일회성으로 쓰며 빈 요청은 공급자에 보내지 않는다. */
    @Test
    void handlesEphemeralFinishedSessionWithoutPersistingText() {
        configureSession(VoiceSessionStatus.COMPLETED, false);
        assertThatThrownBy(() -> service.generate(7L, "own", null))
                .hasFieldOrPropertyWithValue("errorCode", "VOICE_MEETING_NOTES_EMPTY");
        verifyNoInteractions(segments, client);

        var invalidRequest = new VoiceMeetingNotes.Request(List.of(
                new VoiceMeetingNotes.Source(VoiceChannel.REMOTE, -1L, "보고서를 검토합니다.", false)));
        assertThatThrownBy(() -> service.generate(7L, "own", invalidRequest))
                .hasFieldOrPropertyWithValue("errorCode", VoiceErrorCode.REQUEST_INVALID);
        verifyNoInteractions(segments, client);

        when(client.generate(any())).thenReturn(notes(1));
        var request = new VoiceMeetingNotes.Request(List.of(
                new VoiceMeetingNotes.Source(VoiceChannel.REMOTE, 1000L, "보고서를 검토합니다.", false)));
        VoiceMeetingNotes.Result result = service.generate(7L, "own", request);

        assertThat(result.finalVersion()).isTrue();
        assertThat(result.throughOffsetMs()).isEqualTo(1000L);
        verifyNoInteractions(segments);
    }

    // 인증된 계정으로 반환되는 세션의 저장 설정과 상태를 지정한다.
    private void configureSession(VoiceSessionStatus status, boolean saveTranscript) {
        VoiceSession session = mock(VoiceSession.class);
        when(sessions.findByIdAndUser_Id("own", 7L)).thenReturn(Optional.of(session));
        when(session.getStatus()).thenReturn(status);
        when(session.isSaveTranscript()).thenReturn(saveTranscript);
        when(session.getTargetLanguage()).thenReturn("ko");
    }

    // 외부 호출 없이 지정한 근거 번호의 회의록을 반환한다.
    private VoiceMeetingNotes.AiResult notes(int evidence) {
        return new VoiceMeetingNotes.AiResult("개요", List.of(new VoiceMeetingNotes.AiTopic(evidence, "검토", "논의")),
                List.of(), List.of(), List.of(), List.of());
    }
}
