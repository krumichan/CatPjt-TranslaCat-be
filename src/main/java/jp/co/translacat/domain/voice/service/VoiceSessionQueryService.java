package jp.co.translacat.domain.voice.service;

import jp.co.translacat.domain.voice.config.VoicePolicyProperties;
import jp.co.translacat.domain.voice.dto.response.VoiceSegmentListResponseDto;
import jp.co.translacat.domain.voice.dto.response.VoiceSegmentResponseDto;
import jp.co.translacat.domain.voice.dto.response.VoiceSessionListResponseDto;
import jp.co.translacat.domain.voice.dto.response.VoiceSessionResponseDto;
import jp.co.translacat.domain.voice.entity.VoiceSegment;
import jp.co.translacat.domain.voice.entity.VoiceSession;
import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.enums.VoiceSessionStatus;
import jp.co.translacat.domain.voice.mapper.VoiceResponseMapper;
import jp.co.translacat.domain.voice.repository.VoiceSegmentRepository;
import jp.co.translacat.domain.voice.repository.VoiceSessionChannelRepository;
import jp.co.translacat.domain.voice.repository.VoiceSessionRepository;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.domain.voice.support.VoicePolicy;
import jp.co.translacat.global.exception.BusinessException;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class VoiceSessionQueryService {
    private static final EnumSet<VoiceSessionStatus> HISTORY_STATUSES =
            EnumSet.of(VoiceSessionStatus.COMPLETED, VoiceSessionStatus.FAILED);

    private final VoiceSessionRepository sessionRepository;
    private final VoiceSessionChannelRepository channelRepository;
    private final VoiceSegmentRepository segmentRepository;
    private final VoiceResponseMapper responseMapper;
    private final VoicePolicyProperties policy;

    public VoiceSessionResponseDto get(Long userId, String sessionId) {
        VoiceSession session = getOwnedEntity(userId, sessionId);
        return responseMapper.toSessionResponse(
                session, channelRepository.findBySession_IdOrderByChannelAsc(sessionId));
    }

    /**
     * 사용자의 완료·실패 세션 이력을 조회한다. 각 항목에 채널 상태도 포함한다.
     * @param userId 이력을 조회할 계정 ID
     * @param cursor 직전 페이지의 마지막 생성 시각. 첫 조회에서는 null
     * @param requestedSize 조회 크기. 생략하거나 범위를 벗어나면 조회 정책을 적용한다.
     * @return 세션 이력과 다음 페이지가 있을 때의 생성 시각
     */
    public VoiceSessionListResponseDto listHistory(Long userId, LocalDateTime cursor, Integer requestedSize) {
        int size = normalizePageSize(requestedSize);
        List<VoiceSession> fetched = sessionRepository.findHistory(userId, HISTORY_STATUSES, cursor, size + 1);

        // 추가 한 건은 다음 페이지 판단에만 사용한다. 실제 반환 항목만 채널 응답으로 변환한다.
        boolean hasNext = fetched.size() > size;
        List<VoiceSession> page = hasNext ? new ArrayList<>(fetched.subList(0, size)) : new ArrayList<>(fetched);

        List<VoiceSessionResponseDto> items =
                page.stream()
                        .<VoiceSessionResponseDto>map(session -> responseMapper.toSessionResponse(
                                session, channelRepository.findBySession_IdOrderByChannelAsc(session.getId())))
                        .toList();

        LocalDateTime nextCursor = hasNext && !page.isEmpty() ? page.get(page.size() - 1).getCreatedAt() : null;

        return new VoiceSessionListResponseDto(items, nextCursor);
    }

    /**
     * 인증 사용자가 소유한 Voice 세션의 발화를 페이지 단위로 조회한다.
     * @param userId 조회할 세션의 소유자 ID
     * @param sessionId 발화가 속한 세션 ID
     * @param cursor 직전 페이지 마지막 발화 ID. 첫 조회에서는 null
     * @param requestedSize 조회 크기. 기본값과 상한은 조회 정책을 따른다.
     * @return 저장 발화와 다음 페이지가 있을 때의 발화 ID
     */
    public VoiceSegmentListResponseDto listSegments(Long userId, String sessionId, Long cursor, Integer requestedSize) {
        getOwnedEntity(userId, sessionId);

        // 발화를 읽기 전에 소유권을 확인한다. 추가 한 건은 다음 페이지를 판단하는 데만 사용한다.
        int size = normalizePageSize(requestedSize);
        List<VoiceSegment> fetched = segmentRepository.findPage(sessionId, cursor, size + 1);

        boolean hasNext = fetched.size() > size;
        List<VoiceSegment> page = hasNext ? new ArrayList<>(fetched.subList(0, size)) : new ArrayList<>(fetched);
        List<VoiceSegmentResponseDto> items = page.stream().map(responseMapper::toSegmentResponse).toList();

        Long nextCursor = hasNext && !page.isEmpty() ? page.get(page.size() - 1).getId() : null;

        return new VoiceSegmentListResponseDto(items, nextCursor);
    }

    /**
     * 티켓 발행 전에 소유한 열린 세션에 요청한 채널이 등록돼 있는지 확인한다.
     * @param userId 티켓을 요청한 세션 소유자
     * @param sessionId 스트리밍할 Voice 세션
     * @param channel 연결할 채널
     * @throws BusinessException 세션·채널을 찾지 못했거나 스트리밍 가능 상태가 아닌 경우
     */
    public void validateStreamAccess(Long userId, String sessionId, VoiceChannel channel) {
        VoiceSession session = getOwnedEntity(userId, sessionId);
        if (!session.getStatus().isOpen()) {
            throw new BusinessException(
                    "Voice session is not open for streaming.", VoiceErrorCode.SESSION_NOT_STREAMABLE);
        }

        // 소유권과 현재 상태가 맞는 세션에서만 해당 채널이 있는지 조회한다.
        channelRepository.findBySession_IdAndChannel(sessionId, channel).orElseThrow(this::notFound);
    }

    private VoiceSession getOwnedEntity(Long userId, String sessionId) {
        return sessionRepository.findByIdAndUser_Id(sessionId, userId).orElseThrow(this::notFound);
    }

    private int normalizePageSize(Integer requestedSize) {
        int size = requestedSize == null ? VoicePolicy.DEFAULT_PAGE_SIZE : requestedSize;

        return Math.max(1, Math.min(size, VoicePolicy.MAX_PAGE_SIZE));
    }

    private BusinessException notFound() {
        return new BusinessException("Voice resource was not found.", VoiceErrorCode.NOT_FOUND);
    }
}
