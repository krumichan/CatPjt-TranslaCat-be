package jp.co.translacat.domain.novel.novel.service;

import jp.co.translacat.domain.novel.novel.dto.NovelPageResponseDto;
import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.user.enums.RecentViewType;
import jp.co.translacat.domain.user.service.RecentViewService;
import jp.co.translacat.novel.application.NovelRepository;
import jp.co.translacat.novel.application.CatalogCommandService;
import jp.co.translacat.novel.application.NovelExecutionSettings;
import jp.co.translacat.novel.application.NovelPorts;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.infrastructure.persistence.CatalogStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** 명시적으로 번역해 저장한 목록 메타데이터만 상세 화면에서 재사용한다. */
@Service
public class NovelMetadataQueryService {
    private final CatalogStore catalogs;
    private final NovelRepository repository;
    private NovelDetailReader detail;
    private final RecentViewService recentViews;
    private final NovelExecutionSettings settings;
    private final NovelPorts.Ai ai;

    /** Spring 조립 시 항상 연결한다. 기존 직접 생성 호출은 종전 저장소를 유지한다. */
    @org.springframework.beans.factory.annotation.Autowired
    public void configureDetail(NovelDetailReader detail) {
        this.detail = detail;
    }

    /**
     * 저장된 목록 번역, 사용자 용어집, 실행 정책과 최근 방문을 연결하는 조회 서비스를 구성한다.
     */
    @Autowired
    public NovelMetadataQueryService(CatalogStore catalogs, NovelRepository repository, RecentViewService recentViews,
            NovelExecutionSettings settings, NovelPorts.Ai ai) {
        this.catalogs = catalogs;
        this.repository = repository;
        this.recentViews = recentViews;
        this.settings = settings;
        this.ai = ai;
    }

    /**
     * 상세 응답에 재사용 가능한 영어 메타데이터를 채우고 유효한 사용자 요청은 최근 방문으로 기록한다.
     * 사용자 ID가 없거나 양수가 아니면 원래 응답을 그대로 반환한다. 지원 플랫폼 이외에는 번역 조회를 생략한다.
     * @return 준비된 번역을 합친 상세 응답 또는 원래 상세 응답
     */
    public NovelPageResponseDto english(NovelPageResponseDto source, String platform, String work, Long actor) {
        // 로그인 사용자에게만 용어집을 적용한다. 지원하지 않는 플랫폼도 기존 방문 기록은 남긴다.
        if (actor == null || actor <= 0)
            return source;
        if (!java.util.Set.of("syosetu", "syosyetu", "kakuyomu").contains(platform)) {
            recordVisit(source, platform, work);
            return source;
        }
        // 기존 제목·저자·소개와 동일한 저장 번역을 찾도록 원문 필드를 먼저 준비한다.
        EpisodeKey key = new EpisodeKey(platform, work, "1");
        var raw = new java.util.LinkedHashMap<String, String>();
        raw.put("title", source.title().getRawJa());
        raw.put("author", source.author().getRawJa());
        raw.put("synopsis", source.synopsis().getRawJa());

        // 사용자 용어집의 실제 내용과 현재 실행 정책이 같은 공개 번역만 계정 간 재사용한다.
        boolean remote = detail != null && detail.enabled();
        var ready = remote
                ? detail.metadata(key, actor, work, raw, CatalogCommandService.policyIdentity(settings, ai))
                : catalogs.readyMetadata(key.platform(), work, raw, repository.glossary(key, actor, "en").terms(),
                        CatalogCommandService.policyIdentity(settings, ai));

        var result = new NovelPageResponseDto(source.pageInfo(), source.title().forTarget("en", ready.get("title")),
                source.author().forTarget("en", ready.get("author")),
                source.synopsis().forTarget("en", ready.get("synopsis")), source.episodes(), source.isShortStory());

        // 응답에 쓰는 언어 값을 확정한 뒤 같은 값을 기록해야 최근 목록과 상세 화면이 일치한다.
        if (remote) {
            detail.active(actor, () -> true);
            recordVisit(result, platform, work);
            return detail.active(actor, () -> result);
        }
        recordVisit(result, platform, work);
        return result;
    }

    // 상세 화면의 제목을 플랫폼별 방문 유형에 기록한다. 기록 서비스가 없으면 그대로 종료한다.
    private void recordVisit(NovelPageResponseDto page, String platform, String work) {
        if (recentViews == null)
            return;
        var code = java.util.Set.of("syosetu", "syosyetu").contains(platform) ? PlatformCode.SYOSETU
                                                                              : PlatformCode.fromString(platform);
        // 응답에 사용한 같은 원문과 영어만 기록한다. 기존 한국어 제목은 새 영어 방문으로 덮지 않는다.
        recentViews.save(code,
                code != PlatformCode.KAKUYOMU && page.isShortStory() ? RecentViewType.SHORT : RecentViewType.NOVEL,
                work, null, page.title().getRawJa(), page.title().getJa(), null, page.title().getTranslatedText(),
                "en");
    }
}
