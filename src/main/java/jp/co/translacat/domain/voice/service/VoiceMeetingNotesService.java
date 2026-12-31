package jp.co.translacat.domain.voice.service;

import jp.co.translacat.global.config.LocalDrainState;

import jp.co.translacat.domain.voice.model.VoiceMeetingNotes;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.infrastructure.client.ai.server.voice.VoiceMeetingNotesClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
public class VoiceMeetingNotesService implements LocalDrainState {
    private final VoiceMeetingNotesSnapshotReader reader;
    private final VoiceMeetingNotesClient client;
    private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();

    /**
     * 세션 발화의 사본을 받아 계정당 한 개의 생성 요청을 수행한다. 결과나 비저장 원문은 보관하지 않는다.
     * @param userId 인증된 요청자
     * @param sessionId 해당 계정이 소유한 세션
     * @param request 필요하면 사용하는 비저장 종료 화면의 원문
     * @return 근거 시각이 포함된 회의록
     */
    public VoiceMeetingNotes.Result generate(
            Long userId, String sessionId, VoiceMeetingNotes.Request request) {
        if (!inFlight.add(userId)) {
            throw new BusinessException("A meeting notes request is in progress.", "VOICE_MEETING_NOTES_BUSY");
        }

        // 결과를 기다리는 동안 DB 트랜잭션을 유지하지 않는다.
        try {
            VoiceMeetingNotes.Snapshot snapshot = reader.read(userId, sessionId, request);
            return format(snapshot, client.generate(snapshot));
        } finally {
            inFlight.remove(userId);
        }
    }

    // AI의 숫자를 실제 입력 시각으로 바꾼다. 생성된 시각을 그대로 사용자에게 표시하지 않는다.
    private VoiceMeetingNotes.Result format(VoiceMeetingNotes.Snapshot snapshot, VoiceMeetingNotes.AiResult notes) {
        List<VoiceMeetingNotes.Source> segments = snapshot.segments();
        if (notes.overview() == null || notes.overview().isBlank() || notes.topics() == null
                || notes.decisions() == null || notes.followUps() == null || notes.openQuestions() == null
                || notes.uncertainties() == null || notes.topics().stream().anyMatch(
                    topic -> topic == null || topic.firstSegment() < 1 || topic.firstSegment() > segments.size()
                            || topic.title() == null || topic.detail() == null)) {
            throw new BusinessException("Invalid meeting notes response.", "VOICE_MEETING_NOTES_FAILED");
        }

        List<VoiceMeetingNotes.Topic> topics = notes.topics().stream()
                .map(topic -> new VoiceMeetingNotes.Topic(
                        segments.get(topic.firstSegment() - 1).offsetMs(), topic.title(), topic.detail()))
                .toList();
        Long throughOffsetMs = segments.stream().map(VoiceMeetingNotes.Source::offsetMs)
                .filter(Objects::nonNull).max(Long::compareTo).orElse(null);
        return new VoiceMeetingNotes.Result(snapshot.finalVersion(), segments.size(), throughOffsetMs,
                notes.overview(), topics, notes.decisions(), notes.followUps(), notes.openQuestions(),
                notes.uncertainties());
    }

    @Override
    public LocalDrainState.Kind drainKind() {
        return LocalDrainState.Kind.NOTES;
    }

    @Override
    public boolean hasLocalState() {
        return !inFlight.isEmpty();
    }
}
