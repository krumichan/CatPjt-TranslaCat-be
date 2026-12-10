package jp.co.translacat.domain.user.dto;

import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.novel.translation.model.TranslationUnit;
import jp.co.translacat.domain.user.entity.RecentView;
import jp.co.translacat.domain.user.enums.RecentViewType;
import lombok.Getter;

import java.time.LocalDateTime;

@Getter
public class RecentViewResponseDto {
    private Long id;
    private PlatformCode platformCode;
    private RecentViewType type;
    private String novelId;
    private String episodeId;
    private TranslationUnit title;
    private String titleEn;
    private String targetLanguage;
    private LocalDateTime viewedAt;

    /**
     * 저장된 열람 행을 클라이언트가 표시할 플랫폼·작품·제목·방문 정보로 변환한다.
     * @param recentView 조회 권한을 확인한 열람 행
     * @return 작품 키와 대상 언어, 제목, 최근 방문 시각이 포함된 응답
     */
    public static RecentViewResponseDto of(RecentView recentView) {
        RecentViewResponseDto response = new RecentViewResponseDto();
        response.id = recentView.getId();
        response.platformCode = recentView.getPlatform().getCode();
        response.type = recentView.getRecentViewType();
        response.novelId = recentView.getNovelId();
        response.episodeId = recentView.getEpisodeId();

        // 식별 값을 먼저 복사한 다음 기존 제목 묶음과 별도 영어 제목을 API 계약대로 매핑한다.
        response.title = TranslationUnit.of(recentView.getTitle(), recentView.getTitleJa(), recentView.getTitleKo());
        response.titleEn = recentView.getTitleEn();
        response.targetLanguage = recentView.getTargetLanguage();
        response.viewedAt = recentView.getViewedAt();
        return response;
    }
}
