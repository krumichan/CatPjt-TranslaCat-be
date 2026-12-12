package jp.co.translacat.domain.languagelearning.profile.service;

import jp.co.translacat.domain.languagelearning.common.enums.LearningProfileState;
import jp.co.translacat.domain.languagelearning.common.enums.ProfileSignalType;
import jp.co.translacat.domain.languagelearning.growth.model.GrowthSnapshot;
import jp.co.translacat.domain.languagelearning.growth.port.GrowthReadGateway;
import jp.co.translacat.domain.languagelearning.practice.service.VocabularyMasteryQueryService;
import jp.co.translacat.domain.languagelearning.profile.dto.response.DifficultyPerformanceResponseDto;
import jp.co.translacat.domain.languagelearning.profile.dto.response.ProfileResponseDto;
import jp.co.translacat.domain.languagelearning.profile.dto.response.ProfileSignalResponseDto;
import jp.co.translacat.domain.languagelearning.profile.dto.response.SkillScoresResponseDto;
import jp.co.translacat.domain.languagelearning.setting.port.UserSettingsGateway;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 외부 Profile DTO는 유지한다. 공통 성장 데이터는 LL에서만 읽는다.
 */
@Service
@RequiredArgsConstructor
public class LearningProfileQueryService {
    private final GrowthReadGateway growth;
    private final VocabularyMasteryQueryService vocabulary;
    private final UserSettingsGateway settings;

    /**
     * 현재 활성 학습 언어의 사용자 성장 프로필을 조회한다.
     * 프로필이 생성되기 전에는 레벨 테스트 필요 상태와 빈 집계를 돌려준다.
     */
    public ProfileResponseDto getProfile(Long userId) {
        // 익일 예약 언어를 LL에서 먼저 승격해 성장·어휘 조회가 같은 활성 언어를 사용하게 한다.
        settings.get(userId);
        GrowthSnapshot value = growth.snapshot(userId);

        // 아직 성장 프로필이 없는 사용자는 점수 없이 레벨 테스트 진입 상태를 표시한다.
        var p = value.profile();
        if (p == null)
            return new ProfileResponseDto("PROFILE", LearningProfileState.LEVEL_TEST_REQUIRED, null, null, null,
                    new SkillScoresResponseDto(null, null, null, null, null),
                    new DifficultyPerformanceResponseDto(null, null, null), 0, "stable", List.of(), List.of(),
                    List.of(), List.of(), List.of(), List.of(),
                    new jp.co.translacat.domain.languagelearning.practice.dto.response
                            .VocabularyMasterySummaryResponseDto(0, 0, 0, 0, 0, 0, 0, List.of()));

        // 프로필이 생성된 경우에만 어휘 요약을 읽고 대시보드 표시용 개수 제한을 적용한다.
        return new ProfileResponseDto(p.profileVersion(), p.state(), p.baseLevelScore(), p.calibrationStartedDate(),
                p.calibrationCompletedDate(),
                new SkillScoresResponseDto(p.meaningScore(), p.grammarScore(), p.vocabularyScore(),
                        p.naturalnessScore(), p.expressionScore()),
                new DifficultyPerformanceResponseDto(
                        p.reviewPerformance(), p.normalPerformance(), p.challengePerformance()),
                p.confidence(), p.trend(), value.masteries().stream().limit(100).toList(),
                signals(value, ProfileSignalType.GRAMMAR_WEAKNESS), signals(value, ProfileSignalType.ERROR_PATTERN),
                signals(value, ProfileSignalType.STRENGTH), signals(value, ProfileSignalType.WEAKNESS),
                signals(value, ProfileSignalType.RECOMMENDED_FOCUS), vocabulary.get(userId));
    }

    private List<ProfileSignalResponseDto> signals(GrowthSnapshot value, ProfileSignalType type) {
        return value.signals().getOrDefault(type.name(), List.of()).stream().limit(20).toList();
    }
}
