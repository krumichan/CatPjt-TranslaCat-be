package jp.co.translacat.domain.voice;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.voice.config.VoicePolicyProperties;
import jp.co.translacat.domain.voice.dto.request.VoiceSessionCreateRequestDto;
import jp.co.translacat.domain.voice.entity.VoiceSession;
import jp.co.translacat.domain.voice.entity.VoiceSessionChannel;
import jp.co.translacat.domain.voice.enums.VoiceChannel;
import jp.co.translacat.domain.voice.enums.VoiceMode;
import jp.co.translacat.domain.voice.enums.VoiceProcessingMode;
import jp.co.translacat.domain.voice.enums.VoiceSourceLanguageMode;
import jp.co.translacat.domain.voice.repository.VoiceSegmentRepository;
import jp.co.translacat.domain.voice.repository.VoiceSessionChannelRepository;
import jp.co.translacat.domain.voice.repository.VoiceSessionRepository;
import jp.co.translacat.domain.voice.repository.VoiceUsageLedgerRepository;
import jp.co.translacat.domain.voice.service.VoiceSessionCommandService;
import jp.co.translacat.global.exception.BusinessException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class VoiceLanguagePairTest {
    @ParameterizedTest
    @CsvSource({"FREE, VOICE_FREE_UNAVAILABLE", "LIVE_ENHANCED, VOICE_ROLE_NOT_ALLOWED",
            "FINAL, VOICE_ROLE_NOT_ALLOWED"})
    void sessionCreationRejectsUnavailableProcessingBeforeSaving(VoiceProcessingMode mode, String code) {
        // 準備: 一般会員と、無料翻訳が準備されていない運用設定を使う。
        var entityManager = mock(EntityManager.class);
        var sessions = mock(VoiceSessionRepository.class);
        var user = mock(User.class);
        when(entityManager.find(User.class, 123L, LockModeType.PESSIMISTIC_WRITE)).thenReturn(user);
        when(user.getAuthority()).thenReturn(Role.USER);
        when(user.isActiveAccount()).thenReturn(true);
        var service = new VoiceSessionCommandService(entityManager, sessions,
                mock(VoiceSessionChannelRepository.class), mock(VoiceSegmentRepository.class),
                mock(VoiceUsageLedgerRepository.class), mock(VoicePolicyProperties.class), new ObjectMapper());
        var request = new VoiceSessionCreateRequestDto(VoiceMode.MEDIA, VoiceSourceLanguageMode.AUTO,
                "ko", true, Map.of(), mode);

        // 検証: 拒否理由が区別され、権限外のモードで行が作られない。
        assertThatThrownBy(() -> service.create(123L, request))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(code));
        verifyNoInteractions(sessions);
    }

    // 지원 언어 여섯 방향의 대문자 입력을 정규화해 세션에는 대상 언어, 단일 미디어 채널에는 원본 언어를 저장하는지 확인한다.
    @ParameterizedTest
    @CsvSource({"ko, ja", "ja, ko", "ko, en", "en, ko", "ja, en", "en, ja"})
    void manualSessionPersistsEverySupportedSourceAndTargetPair(String source, String target) {
        // 준비: 실제 DB를 열지 않고 권한·사용량 검사를 통과하는 저장 경계만 구성한다.
        var entityManager = mock(EntityManager.class);
        var sessions = mock(VoiceSessionRepository.class);
        var channels = mock(VoiceSessionChannelRepository.class);
        var usage = mock(VoiceUsageLedgerRepository.class);
        var policy = mock(VoicePolicyProperties.class);
        var user = mock(User.class);
        when(entityManager.find(User.class, 123L, LockModeType.PESSIMISTIC_WRITE)).thenReturn(user);
        when(user.getAuthority()).thenReturn(Role.USER);
        when(user.isActiveAccount()).thenReturn(true);
        when(policy.getDailyLimitMs()).thenReturn(7_200_000L);
        when(sessions.findActiveByUserId(eq(123L), any())).thenReturn(List.of());
        var service = new VoiceSessionCommandService(entityManager, sessions, channels,
                mock(VoiceSegmentRepository.class), usage, policy, new ObjectMapper());
        var request = new VoiceSessionCreateRequestDto(VoiceMode.MEDIA, VoiceSourceLanguageMode.MANUAL,
                target.toUpperCase(Locale.ROOT), true, Map.of(VoiceChannel.REMOTE, source.toUpperCase(Locale.ROOT)));

        // 실행
        service.create(123L, request);

        // 검증: 영어도 기존 언어처럼 정규화되어 세션과 원문 채널에 각각 저장된다.
        var saved = ArgumentCaptor.forClass(VoiceSession.class);
        verify(sessions).save(saved.capture());
        assertThat(saved.getValue().getTargetLanguage()).isEqualTo(target);
        assertThat(saved.getValue().getSourceLanguageMode()).isEqualTo(VoiceSourceLanguageMode.MANUAL);
        assertThat(VoiceProcessingMode.fromSnapshot(saved.getValue().getPolicySnapshot()))
                .isEqualTo(VoiceProcessingMode.LIVE);

        // 세션 저장을 먼저 확인한 뒤 같은 객체와 연결된 원본 채널을 대조한다. 다른 채널이 덧붙지 않았는지도 검사한다.
        verify(channels).saveAll(argThat(values -> {
            var iterator = values.iterator();
            VoiceSessionChannel channel = iterator.next();
            assertThat(channel.getChannel()).isEqualTo(VoiceChannel.REMOTE);
            assertThat(channel.getManualSourceLanguage()).isEqualTo(source);
            assertThat(channel.getSession()).isSameAs(saved.getValue());
            assertThat(iterator.hasNext()).isFalse();
            return true;
        }));
    }
}
