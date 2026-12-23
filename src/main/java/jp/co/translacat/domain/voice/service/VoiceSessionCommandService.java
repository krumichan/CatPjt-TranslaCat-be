package jp.co.translacat.domain.voice.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.voice.config.VoicePolicyProperties;
import jp.co.translacat.domain.voice.dto.request.VoiceSessionCreateRequestDto;
import jp.co.translacat.domain.voice.dto.request.VoiceSessionUpdateRequestDto;
import jp.co.translacat.domain.voice.entity.VoiceSession;
import jp.co.translacat.domain.voice.entity.VoiceSessionChannel;
import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.enums.VoiceChannelStatus;
import jp.co.translacat.domain.voice.enums.VoiceMode;
import jp.co.translacat.domain.voice.enums.VoiceProcessingMode;
import jp.co.translacat.domain.voice.enums.VoiceSegmentStatus;
import jp.co.translacat.domain.voice.enums.VoiceSessionStatus;
import jp.co.translacat.domain.voice.enums.VoiceSourceLanguageMode;
import jp.co.translacat.domain.voice.repository.VoiceSegmentRepository;
import jp.co.translacat.domain.voice.repository.VoiceSessionChannelRepository;
import jp.co.translacat.domain.voice.repository.VoiceSessionRepository;
import jp.co.translacat.domain.voice.repository.VoiceUsageLedgerRepository;
import jp.co.translacat.domain.voice.support.VoiceErrorCode;
import jp.co.translacat.domain.voice.support.VoiceMeetingLanguages;
import jp.co.translacat.domain.voice.support.VoicePolicy;
import jp.co.translacat.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.*;

@Service
@RequiredArgsConstructor
public class VoiceSessionCommandService {
    private static final EnumSet<VoiceSessionStatus> ACTIVE_STATUSES = EnumSet.of(VoiceSessionStatus.CREATED,
            VoiceSessionStatus.ACTIVE, VoiceSessionStatus.DEGRADED, VoiceSessionStatus.COMPLETING);

    private final EntityManager entityManager;
    private final VoiceSessionRepository sessionRepository;
    private final VoiceSessionChannelRepository channelRepository;
    private final VoiceSegmentRepository segmentRepository;
    private final VoiceUsageLedgerRepository usageRepository;
    private final VoicePolicyProperties policy;
    private final ObjectMapper objectMapper;

    @Value("${translacat.voice.free-translation-enabled:false}")
    private boolean freeTranslationEnabled;

    /**
     * 現在のユーザー権限と運用設定で選択できる処理経路を返す。
     */
    @Transactional(readOnly = true)
    public Map<VoiceProcessingMode, Boolean> processingModes(Long userId) {
        User user = entityManager.find(User.class, userId);
        if (user == null || !user.isActiveAccount()) {
            throw notFound();
        }
        requireVoiceRole(user);

        Map<VoiceProcessingMode, Boolean> available = new EnumMap<>(VoiceProcessingMode.class);
        for (VoiceProcessingMode mode : VoiceProcessingMode.values()) {
            available.put(mode, mode.allows(user.getAuthority()) && (mode != VoiceProcessingMode.FREE
                    || freeTranslationEnabled));
        }
        return available;
    }

    /**
     * 사용자의 언어와 모드, 활성 세션 및 일일 한도를 검사하고 Voice 세션과 채널을 한 트랜잭션에 만든다.
     * @param userId 기능 사용 권한이 있는 사용자 ID
     * @param request 모드, 언어, 원문 저장 정책
     * @return 새 세션 ID
     * @throws BusinessException 계정·권한·입력 또는 사용 한도가 허용되지 않는 경우
     */
    @Transactional
    public String create(Long userId, VoiceSessionCreateRequestDto request) {
        ValidatedCreateRequest validated = validateCreateRequest(request);

        // 입력 규칙을 먼저 검사한다. 사용자 잠금을 얻은 뒤에 활성 세션과 사용량을 조회해 동시 생성 시에도 같은 순서로 판정한다.
        User user = entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE);
        if (user == null || !user.isActiveAccount()) {
            throw notFound();
        }

        requireVoiceRole(user);
        VoiceProcessingMode processingMode = request.processingMode() == null
                ? VoiceProcessingMode.LIVE : request.processingMode();
        if (!processingMode.allows(user.getAuthority())) {
            throw new BusinessException("Voice processing mode requires admin access.", VoiceErrorCode.ROLE_NOT_ALLOWED);
        }
        if (processingMode == VoiceProcessingMode.FREE && !freeTranslationEnabled) {
            throw new BusinessException("Local Voice translation is unavailable.", VoiceErrorCode.FREE_UNAVAILABLE);
        }

        if (!sessionRepository.findActiveByUserId(userId, ACTIVE_STATUSES).isEmpty()) {
            throw new BusinessException(
                    "Only one active Voice session is allowed per user.", VoiceErrorCode.ACTIVE_SESSION_EXISTS);
        }

        // 단일 활성 세션 조건을 통과한 사용자에 한해 오늘 처리한 음성 길이를 확인한다.
        long usedToday = usageRepository.sumProcessedAudioMs(userId, LocalDate.now());
        if (usedToday >= policy.getDailyLimitMs()) {
            throw new BusinessException(
                    "Daily Voice usage limit has been reached.", VoiceErrorCode.DAILY_LIMIT_EXCEEDED);
        }

        // 검사를 모두 통과하면 당시 정책을 세션에 저장하고, 모드에 필요한 채널을 부모 세션에 연결한다.
        VoiceSession session = VoiceSession.create(
                user,
                validated.mode(),
                validated.sourceLanguageMode(),
                validated.targetLanguage(),
                validated.saveTranscript(),
                createPolicySnapshot(processingMode, validated.meetingLanguages()));
        sessionRepository.save(session);

        List<VoiceSessionChannel> channels = validated.mode()
                .allowedChannels()
                .stream()
                .sorted()
                .map(channel -> VoiceSessionChannel.create(
                        session, channel, validated.manualSourceLanguages().get(channel)))
                .toList();
        channelRepository.saveAll(channels);

        return session.getId();
    }

    @Transactional
    public void update(Long userId, String sessionId, VoiceSessionUpdateRequestDto request) {
        VoiceSession session = sessionRepository.findOwnedForUpdate(sessionId, userId).orElseThrow(this::notFound);

        session.updateTitle(request == null ? null : request.title());
    }

    /**
     * 소유한 세션의 종료 처리를 시작한다. 이미 완료되었거나 실패한 세션은 다시 활성화하지 않는다.
     * @param userId 세션 소유자 ID
     * @param sessionId 종료할 Voice 세션
     * @return 종료 처리를 시작했으면 true, 이미 확정되어 있으면 false
     */
    @Transactional
    public boolean startCompleting(Long userId, String sessionId) {
        VoiceSession session = findFreshSessionForCompletion(sessionId, userId).orElseThrow(this::notFound);

        // 이미 확정된 종료를 다시 요청해도 실패 세션을 재활성화하거나 INVALID_STATE로 덮지 않는다.
        if (session.getStatus() == VoiceSessionStatus.COMPLETED || session.getStatus() == VoiceSessionStatus.FAILED) {
            return false;
        }

        session.startCompleting();
        return true;
    }

    /**
     * 채널의 저장된 상태를 반영해 세션 종료를 확정하고, 정책에 따라 녹취와 미완료 번역을 정리한다.
     * @param userId 세션 소유자 ID
     * @param sessionId 종료할 Voice 세션
     * @return 완료 상태면 true, 이미 실패했거나 오류 채널로 실패하면 false
     */
    @Transactional
    public boolean finishCompletion(Long userId, String sessionId) {
        VoiceSession session = findFreshSessionForCompletion(sessionId, userId).orElseThrow(this::notFound);

        // 다른 종료 요청이 먼저 실패를 확정했어도 같은 정리를 반복하고 실패 상태를 보존한다.
        if (session.getStatus() == VoiceSessionStatus.FAILED) {
            cleanupFailedTranscripts(session, sessionId);
            return false;
        }

        // 이전 실패의 정리를 마친 뒤, 아직 완료되지 않은 세션에 대해서만 채널 오류를 반영한다.
        if (session.getStatus() != VoiceSessionStatus.COMPLETED) {
            // 브라우저가 먼저 소켓을 닫아 registry에서 사라진 실패도 DB 채널 상태로 확인한다.
            // 재연결에 성공한 채널은 ERROR가 해제되어 정상 완료할 수 있다.
            if (channelRepository.countBySession_IdAndStatusIn(sessionId, EnumSet.of(VoiceChannelStatus.ERROR)) > 0) {
                session.fail();
                cleanupFailedTranscripts(session, sessionId);
                return false;
            }

            session.complete();
        }

        // 재연결 전 유실된 번역과 이전 버전이 남긴 미완료 행도 정상 API 재호출로 정리한다.
        cleanupTranscripts(session, sessionId, VoiceErrorCode.AI_CONNECTION_CLOSED);
        return true;
    }

    /**
     * 조회 가능한 소유 세션을 실패 처리하고 저장 정책에 맞춰 녹취를 정리한다. 조회되지 않으면 변경하지 않는다.
     * @param userId 세션 소유자 ID
     * @param sessionId 실패 처리할 Voice 세션
     */
    @Transactional
    public void fail(Long userId, String sessionId) {
        // Final 저장과 같은 세션 잠금 안에서 상태 확정과 미보관 데이터 삭제를 함께 처리한다.
        VoiceSession session = findFreshSessionForCompletion(sessionId, userId).orElse(null);
        if (session == null) {
            return;
        }

        // 세션을 새 상태로 조회하고 잠근 뒤에만 실패 전이와 종속 데이터 정리를 실행한다.
        session.fail();
        cleanupFailedTranscripts(session, sessionId);
    }

    /**
     * 휴면 정리 대상 중 활성 상태인 소유 세션만 실패로 전환하고 녹취를 정책대로 정리한다.
     * @param userId 세션 소유자 ID
     * @param sessionId 재조회할 후보 세션
     */
    @Transactional
    public void cleanupStale(Long userId, String sessionId) {
        VoiceSession session = sessionRepository.findOwnedForUpdate(sessionId, userId).orElse(null);
        if (session == null || !session.getStatus().isActiveLike()) {
            return;
        }

        // 잠금 안에서 아직 활성 상태임을 확인한 후보만 정리한다.
        session.fail();
        cleanupFailedTranscripts(session, sessionId);
    }

    private void cleanupFailedTranscripts(VoiceSession session, String sessionId) {
        cleanupTranscripts(session, sessionId, VoiceErrorCode.COMPLETE_TIMEOUT);
    }

    private void cleanupTranscripts(VoiceSession session, String sessionId, String errorCode) {
        if (!session.isSaveTranscript()) {
            segmentRepository.deleteBySession_Id(sessionId);
            return;
        }

        // 보관한 원문은 유지하되 끝나지 않은 번역을 영구 진행 중 상태로 남기지 않는다.
        segmentRepository.findBySession_IdAndStatus(sessionId, VoiceSegmentStatus.TRANSLATING)
                .forEach(segment -> segment.markTranslationFailed(errorCode));
    }

    // 소유자 범위에서 조회한 뒤 행을 비관적 쓰기 잠금으로 다시 읽는다. 소유하지 않은 세션의 결과는 빈 Optional이다.
    private Optional<VoiceSession> findFreshSessionForCompletion(String sessionId, Long userId) {
        // 완료/실패 트랜잭션 진입점에서만 사용한다. OSIV가 이전 트랜잭션의 엔티티를 보유해도
        // refresh와 row lock을 함께 적용해 flush 대기 중 worker가 commit한 사용량/version을 읽는다.
        var owned = sessionRepository.findByIdAndUser_Id(sessionId, userId);
        owned.ifPresent(session -> entityManager.refresh(session, LockModeType.PESSIMISTIC_WRITE));
        return owned;
    }

    /**
     * 활성 상태가 아닌 소유 세션과 종속 채널·발화를 한 트랜잭션에서 삭제한다.
     * @param userId 세션 소유자 ID
     * @param sessionId 제거할 Voice 세션
     * @throws BusinessException 소유한 세션을 찾을 수 없거나 아직 활성 상태인 경우
     */
    @Transactional
    public void delete(Long userId, String sessionId) {
        VoiceSession session = sessionRepository.findOwnedForUpdate(sessionId, userId).orElseThrow(this::notFound);

        if (session.getStatus().isActiveLike()) {
            throw new BusinessException(
                    "Active Voice session cannot be deleted.", VoiceErrorCode.ACTIVE_SESSION_DELETE_DENIED);
        }

        // 활성 세션을 거절한 뒤 참조하는 발화와 채널을 먼저 제거하고 세션을 삭제한다.
        segmentRepository.deleteBySession_Id(sessionId);
        channelRepository.deleteBySession_Id(sessionId);
        sessionRepository.delete(session);
    }

    // 요청을 내부 기본값과 소문자 언어 코드로 정리한다. 모드별 채널 및 수동 언어 조건에 맞지 않으면 저장 전에 거절한다.
    private ValidatedCreateRequest validateCreateRequest(VoiceSessionCreateRequestDto request) {
        if (request == null || request.mode() == null) {
            throw new BusinessException("Voice mode is required.", VoiceErrorCode.REQUEST_INVALID);
        }

        // 모드 유효성을 확인한 뒤 생략한 인식 모드와 보관 옵션에 기본값을 적용한다.
        VoiceSourceLanguageMode sourceLanguageMode =
                request.sourceLanguageMode() == null ? VoiceSourceLanguageMode.AUTO : request.sourceLanguageMode();
        String targetLanguage = normalizeLanguage(request.targetLanguage());
        boolean saveTranscript = request.saveTranscript() == null || request.saveTranscript();

        Map<VoiceChannel, String> manualSourceLanguages = new EnumMap<>(VoiceChannel.class);
        if (request.manualSourceLanguages() != null) {
            manualSourceLanguages.putAll(request.manualSourceLanguages());
        }

        // 자동 모드에는 수동 출발 언어를 받지 않고, 수동 모드에서는 활성 채널마다 지원 언어를 확인한다.
        if (sourceLanguageMode == VoiceSourceLanguageMode.AUTO
                && !manualSourceLanguages.isEmpty()) {
            throw new BusinessException(
                    "manualSourceLanguages is only allowed in MANUAL mode.", VoiceErrorCode.SOURCE_LANGUAGE_INVALID);
        }

        if (sourceLanguageMode == VoiceSourceLanguageMode.MANUAL) {
            EnumMap<VoiceChannel, String> normalized = new EnumMap<>(VoiceChannel.class);
            for (VoiceChannel channel : request.mode().allowedChannels()) {
                normalized.put(channel, normalizeLanguage(manualSourceLanguages.get(channel)));
            }
            manualSourceLanguages = normalized;
        }

        // 단방향 자동 감지와 선택 언어 사이의 양방향 번역을 구분한다.
        List<String> meetingLanguages =
                VoiceMeetingLanguages.validate(request.meetingLanguages(), sourceLanguageMode, targetLanguage);
        return new ValidatedCreateRequest(request.mode(), sourceLanguageMode, targetLanguage,
                saveTranscript, manualSourceLanguages, meetingLanguages);
    }

    // 언어를 로케일 독립 소문자로 정리한다. null이거나 제품 지원 집합 밖이면 예외를 발생시킨다.
    private String normalizeLanguage(String language) {
        if (language == null) {
            throw unsupportedLanguage();
        }

        String normalized = language.toLowerCase(Locale.ROOT);
        if (!VoicePolicy.SUPPORTED_LANGUAGES.contains(normalized)) {
            throw unsupportedLanguage();
        }
        return normalized;
    }

    // 생성 순간의 길이·침묵·언어 전환 기준을 JSON으로 기록할 수 있게 직렬화한다.
    private String createPolicySnapshot(VoiceProcessingMode processingMode, List<String> meetingLanguages) {
        try {
            Map<String, Object> snapshot = new LinkedHashMap<>(Map.of(
                    "processingMode", processingMode,
                    "maxSessionMs", policy.getMaxSessionMs(),
                    "dailyLimitMs", policy.getDailyLimitMs(),
                    "endpointingSilenceMs", policy.getEndpointingSilenceMs(),
                    "minUtteranceDurationMs", policy.getMinUtteranceDurationMs(),
                    "maxUtteranceDurationMs", policy.getMaxUtteranceDurationMs(),
                    "languageLockConfidence", policy.getLanguageLockConfidence(),
                    "languageSwitchConfidence", policy.getLanguageSwitchConfidence(),
                    "languageSwitchConsecutiveCount", policy.getLanguageSwitchConsecutiveCount()));

            // 기존 정책에는 새 필드를 추가하지 않는다. 선택한 경우에만 재연결 시 필요한 순서를 보존한다.
            if (!meetingLanguages.isEmpty()) {
                snapshot.put("meetingLanguages", meetingLanguages);
            }
            return objectMapper.writeValueAsString(snapshot);
        } catch (JsonProcessingException e) {
            throw new BusinessException("Failed to build Voice policy snapshot.", e);
        }
    }

    private void requireVoiceRole(User user) {
        if (user.getAuthority() != Role.USER && user.getAuthority() != Role.ADMIN) {
            throw new BusinessException("Voice Translation is not allowed.", VoiceErrorCode.ROLE_NOT_ALLOWED);
        }
    }

    private BusinessException unsupportedLanguage() {
        return new BusinessException("Voice language must be one of ko, ja, en.", VoiceErrorCode.LANGUAGE_UNSUPPORTED);
    }

    private BusinessException notFound() {
        return new BusinessException("Voice resource was not found.", VoiceErrorCode.NOT_FOUND);
    }

    private record ValidatedCreateRequest(VoiceMode mode, VoiceSourceLanguageMode sourceLanguageMode,
            String targetLanguage, boolean saveTranscript, Map<VoiceChannel, String> manualSourceLanguages,
            List<String> meetingLanguages) {}
}
