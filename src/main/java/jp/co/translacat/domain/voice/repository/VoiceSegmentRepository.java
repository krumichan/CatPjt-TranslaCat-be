package jp.co.translacat.domain.voice.repository;

import jp.co.translacat.domain.voice.entity.VoiceSegment;
import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.enums.VoiceSegmentStatus;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.List;

public interface VoiceSegmentRepository extends JpaRepository<VoiceSegment, Long>, VoiceSegmentRepositoryCustom {
    Optional<VoiceSegment> findByIdAndSession_IdAndSession_User_Id(Long id, String sessionId, Long userId);

    Optional<VoiceSegment> findByTranscriptFinalEventId(String transcriptFinalEventId);

    Optional<VoiceSegment> findByPipelineCompletedEventId(String pipelineCompletedEventId);

    Optional<VoiceSegment> findBySession_IdAndChannelAndUtteranceSequence(
            String sessionId, VoiceChannel channel, long utteranceSequence);

    void deleteBySession_Id(String sessionId);

    List<VoiceSegment> findBySession_IdAndStatus(String sessionId, VoiceSegmentStatus status);

    /** 원문이 저장된 발화를 두 채널 공통 시각과 ID 순으로 반환한다. */
    List<VoiceSegment> findBySession_IdAndSourceTextIsNotNullOrderByStartedAtOffsetMsAscIdAsc(
            String sessionId, Pageable page);
}
