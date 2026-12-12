package jp.co.translacat.domain.voice.service;

import jp.co.translacat.domain.voice.entity.VoiceSession;
import jp.co.translacat.domain.voice.enums.VoiceProcessingMode;
import jp.co.translacat.domain.voice.enums.VoiceSessionStatus;
import jp.co.translacat.domain.voice.model.VoiceMeetingNotes;
import jp.co.translacat.domain.voice.repository.VoiceSegmentRepository;
import jp.co.translacat.domain.voice.repository.VoiceSessionRepository;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Set;

@Component
@RequiredArgsConstructor
public class VoiceMeetingNotesSnapshotReader {
    private static final Set<String> UNCERTAIN_LANGUAGE_CODES = Set.of(
            VoiceErrorCode.AI_LANGUAGE_MISMATCH,
            VoiceErrorCode.AI_LANGUAGE_UNDETERMINED,
            VoiceErrorCode.AI_UNSUPPORTED_LANGUAGE);

    private final VoiceSessionRepository sessions;
    private final VoiceSegmentRepository segments;

    /**
     * 소유 세션의 확정 발화를 읽는다. 보관하지 않고 종료한 세션의 화면 자료는 DB에 쓰지 않는다.
     * @param userId 인증된 요청자의 계정 ID
     * @param sessionId 요청한 Voice 세션 ID
     * @param request 저장하지 않은 세션의 화면 발화. 없으면 null
     * @return 외부 호출 전에 읽기 트랜잭션을 닫을 수 있는 자료
     */
    @Transactional(readOnly = true)
    public VoiceMeetingNotes.Snapshot read(
            Long userId, String sessionId, VoiceMeetingNotes.Request request) {
        // 출처를 선택하거나 공급자를 호출하기 전에 앱의 기존 세션 소유권을 확인한다.
        VoiceSession session = sessions.findByIdAndUser_Id(sessionId, userId).orElseThrow(
                () -> new BusinessException("Voice resource was not found.", VoiceErrorCode.NOT_FOUND));
        if (VoiceProcessingMode.fromSnapshot(session.getPolicySnapshot()) == VoiceProcessingMode.FREE) {
            throw new BusinessException("AI meeting notes are unavailable in free mode.",
                    VoiceErrorCode.FREE_ACTION_UNAVAILABLE);
        }
        boolean finalVersion = session.getStatus() == VoiceSessionStatus.COMPLETED
                || session.getStatus() == VoiceSessionStatus.FAILED;
        List<VoiceMeetingNotes.Source> submitted = request == null || request.segments() == null
                ? List.of() : request.segments();

        // 보관 세션과 진행 세션의 정본은 서버에 있다. 비저장 종료 후에만 화면의 원문을 허용한다.
        List<VoiceMeetingNotes.Source> sources;
        if (finalVersion && !session.isSaveTranscript()) {
            validateSubmittedSources(submitted);
            sources = submitted.stream()
                    .sorted(Comparator.comparing(VoiceMeetingNotes.Source::offsetMs,
                            Comparator.nullsLast(Comparator.naturalOrder())))
                    .toList();
        } else {
            if (!submitted.isEmpty()) {
                throw new BusinessException("Use the server transcript for this session.",
                        VoiceErrorCode.REQUEST_INVALID);
            }
            sources = readSavedSources(sessionId);
        }

        // 일부 발화를 몰래 제외해 완전한 회의록처럼 보이지 않게 한다.
        if (sources.isEmpty()) {
            throw new BusinessException("No final voice transcripts are available.", "VOICE_MEETING_NOTES_EMPTY");
        }
        if (sources.size() > VoiceMeetingNotes.MAX_SEGMENTS
                || sources.stream().mapToLong(source -> source.sourceText().length()).sum()
                    > VoiceMeetingNotes.MAX_TEXT_CHARS) {
            throw transcriptLimit();
        }
        return new VoiceMeetingNotes.Snapshot(session.getTargetLanguage(), finalVersion, sources);
    }

    // 두 오디오 채널의 저장 순서가 달라도 발화 시각에 따라 같은 회의로 합친다.
    private List<VoiceMeetingNotes.Source> readSavedSources(String sessionId) {
        var rows = segments.findBySession_IdAndSourceTextIsNotNullOrderByStartedAtOffsetMsAscIdAsc(
                sessionId, PageRequest.of(0, VoiceMeetingNotes.MAX_SEGMENTS + 1));
        if (rows.size() > VoiceMeetingNotes.MAX_SEGMENTS) {
            throw transcriptLimit();
        }
        return rows.stream()
                .filter(segment -> segment.getSourceText() != null && !segment.getSourceText().isBlank())
                .map(segment -> new VoiceMeetingNotes.Source(
                        segment.getChannel(),
                        segment.getStartedAtOffsetMs(),
                        segment.getSourceText(),
                        segment.getErrorCode() != null && UNCERTAIN_LANGUAGE_CODES.contains(segment.getErrorCode())))
                .toList();
    }

    // 화면에서 넘어온 원문은 정렬과 공급자 호출 전에 입력 형식과 크기를 확인한다.
    private void validateSubmittedSources(List<VoiceMeetingNotes.Source> sources) {
        if (sources.size() > VoiceMeetingNotes.MAX_SEGMENTS) {
            throw transcriptLimit();
        }
        if (sources.stream().anyMatch(source -> source == null || source.channel() == null
                || (source.offsetMs() != null && source.offsetMs() < 0)
                || source.sourceText() == null || source.sourceText().isBlank()
                || source.sourceText().length() > 10_000)) {
            throw new BusinessException("Invalid final transcript segment.", VoiceErrorCode.REQUEST_INVALID);
        }
    }

    // 회의 일부만 요약하고 전체로 표시하지 않도록 길이 상한 오류를 반환한다.
    private BusinessException transcriptLimit() {
        return new BusinessException("Voice transcript exceeds the meeting notes limit.", "VOICE_MEETING_NOTES_LIMIT");
    }
}
