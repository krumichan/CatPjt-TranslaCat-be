package jp.co.translacat.domain.novel.novel.service;

import jakarta.persistence.EntityNotFoundException;
import jp.co.translacat.domain.common.dto.PageNumberResponseDto;
import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.common.enums.PlatformUrlType;
import jp.co.translacat.domain.novel.episode.entity.Episode;
import jp.co.translacat.domain.novel.episode.service.EpisodeSafeSaver;
import jp.co.translacat.domain.novel.episode.service.EpisodeService;
import jp.co.translacat.domain.novel.novel.dto.NovelPageResponseDto;
import jp.co.translacat.domain.novel.novel.dto.NovelResponseDto;
import jp.co.translacat.domain.novel.novel.entity.Novel;
import jp.co.translacat.domain.novel.novel.model.NovelContext;
import jp.co.translacat.domain.novel.novel.model.NovelDetailContext;
import jp.co.translacat.domain.novel.novel.model.RawEpisodeContext;
import jp.co.translacat.domain.novel.novel.repository.NovelRepository;
import jp.co.translacat.domain.novel.platform.entity.Platform;
import jp.co.translacat.domain.novel.platform.entity.PlatformUrlTemplate;
import jp.co.translacat.domain.novel.platform.service.PlatformService;
import jp.co.translacat.domain.novel.translation.model.TranslationUnit;
import jp.co.translacat.domain.user.enums.RecentViewType;
import jp.co.translacat.domain.user.service.RecentViewService;
import jp.co.translacat.global.utils.TransactionUtil;
import jp.co.translacat.infrastructure.client.ai.TranslationExecutor;
import jp.co.translacat.infrastructure.client.ai.server.AiRuleType;
import jp.co.translacat.infrastructure.japanese.FuriganaProcessor;
import jp.co.translacat.novel.infrastructure.japanese.NovelRubyFormatter;
import jp.co.translacat.infrastructure.scraping.common.strategy.NovelStrategy;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class NovelService {
    @org.springframework.beans.factory.annotation.Autowired
    private catalog.CoreWrites catalogWrites;
    private final NovelRepository novelRepository;
    private final List<NovelStrategy> strategies;

    private final NovelSafeSaver novelSafeSaver;

    private final PlatformUrlType URL_TYPE = PlatformUrlType.NOVEL;

    private final PlatformService platformService;
    private final RecentViewService recentViewService;
    private final EpisodeService episodeService;
    private final EpisodeSafeSaver episodeSafeSaver;

    private final TranslationExecutor translationExecutor;
    private final FuriganaProcessor furiganaProcessor;
    private final NovelRubyFormatter rubyFormatter;
    private NovelTocTranslationService tocTranslations;

    @org.springframework.beans.factory.annotation.Autowired
    public void configureTocTranslations(NovelTocTranslationService tocTranslations) {
        this.tocTranslations = tocTranslations;
    }

    public Optional<Novel> findNovel(Long platformId, String identifier) {
        return this.novelRepository.findByPlatformIdAndIdentifier(platformId, identifier);
    }

    public List<Novel> findNovels(Long platformId, List<String> identifiers) {
        return this.novelRepository.findAllByPlatformIdAndIdentifierIn(platformId, identifiers);
    }

    private Optional<NovelStrategy> strategy(PlatformCode platformCode) {
        return strategies.stream().filter(s -> s.getPlatformCode() == platformCode).findFirst();
    }

    /**
     * 작품과 지정된 목차 페이지를 수집하고 기존 한국어 제목을 재사용해 응답을 구성한다.
     * @param platformCode 작품 원문의 플랫폼
     * @param novelIdentifier 플랫폼에서 사용하는 작품 식별자
     * @param page 요청할 목차 페이지 번호
     * @return 작품 정보와 순서대로 정렬된 회차 제목. 최근 열람을 남기며 필요한 제목 저장을 후속 작업으로 넘긴다.
     * @throws EntityNotFoundException 플랫폼에 연결된 수집 전략을 찾을 수 없을 때
     */
    @Transactional
    @SneakyThrows
    public NovelPageResponseDto episodes(PlatformCode platformCode, String novelIdentifier, int page) {
        Platform platform = platformService.getPlatformByCode(platformCode);
        PlatformUrlTemplate urlTemplate = platformService.getUrlTemplate(platform.getId(), URL_TYPE);
        Novel maybeNovel = this.findNovel(platform.getId(), novelIdentifier).orElse(null);

        NovelStrategy strategy =
                this.strategy(platformCode)
                        .orElseThrow(() -> new EntityNotFoundException("지원하지 않는 플랫폼입니다: " + platformCode));

        String url = strategy.getUrl(urlTemplate.getUrlPattern(), novelIdentifier, page);

        NovelDetailContext scrappedNovelDetail = pageDetail(platformCode, strategy.scrape(url), page);

        // 원문을 확보한 뒤 작품을 별도 트랜잭션에서 저장한다. 이후 회차 조회와 열람 기록은 확정된 작품 ID를 사용한다.
        NovelContext scrappedNovel = scrappedNovelDetail.getNovelContext();
        Novel existingNovel = this.saveAndGetNovel(platform, maybeNovel, scrappedNovel);

        // 단편과 연재의 열람 유형을 결정한 뒤 저장된 작품 정보로 사용자 기록을 남긴다.
        this.recentViewService.save(platform.getCode(),
                platformCode != PlatformCode.KAKUYOMU && existingNovel.getIsShortStory() ? RecentViewType.SHORT
                                                                                         : RecentViewType.NOVEL,
                existingNovel.getIdentifier(), null, existingNovel.getTitle(), existingNovel.getTitleJa(),
                existingNovel.getTitleKo());

        // 스크랩 한 데이터들 중 DB에 이미 존재하는 데이터 조회.
        // 원문이 같은 번역은 DB에서 채우고 문맥 검토가 필요한 기존 값도 별도로 식별한다.
        List<RawEpisodeContext> scrappedEpisodes = scrappedNovelDetail.getRawEpisodeContexts();
        List<String> EpisodesIdentifier = scrappedEpisodes.stream().map(RawEpisodeContext::getIdentifier).toList();
        List<Episode> existingEpisodes = episodeService.findEpisodes(existingNovel.getId(), EpisodesIdentifier);
        Map<String, Episode> existingEpisodesMap = existingEpisodes.stream().collect(
                Collectors.toMap(Episode::getIdentifier, r -> r, (oldValue, newValue) -> oldValue));

        // 번역이 필요한 유닛들.
        List<TranslationUnit> dirtyUnits = new ArrayList<>();

        // 변경된 제목만 번역 입력으로 만든다. 기존 결과는 저장 데이터와 분리해 응답에 재사용한다.
        for (RawEpisodeContext ctx : scrappedEpisodes) {
            Episode existing = existingEpisodesMap.get(ctx.getIdentifier());

            // 번역이 필요한 데이터 수집.
            List<TranslationUnit> currentUnits =
                    Objects.isNull(existing) ? ctx.getAllUnit() : ctx.compareAndGetDirtyUnits(existing);

            // ja ruby 설정.
            currentUnits.forEach(unit -> unit.setJa(furiganaProcessor.convertToRuby(unit.getRawJa())));

            // 번역 대상 추가.
            dirtyUnits.addAll(currentUnits);
        }

        // 작품의 원문·확정 소개·용어집을 공유하고 기존 제목은 필요한 patch만 응답에 덧씌운다.
        // 기존 episode 행과 검토 이력은 보존하므로 정상 제목을 일괄 재생성하거나 덮어쓰지 않는다.
        if (tocTranslations == null)
            throw new IllegalStateException("TOC_TRANSLATION_SERVICE_REQUIRED");
        var key = new jp.co.translacat.novel.domain.EpisodeKey(
                platformCode.name().toLowerCase(Locale.ROOT), novelIdentifier, "1");
        var storageEpisodes = tocTranslations.resolve(key, actor(), scrappedNovel, scrappedEpisodes, dirtyUnits);

        // 검토 overlay가 아닌 신규/변경 원문용 저장 사본만 기존 saver에 전달한다.
        catalogWrites.afterCompletion(() -> this.episodeSafeSaver.saveEpisodes(existingNovel, storageEpisodes));

        // 사용자 응답에는 현재 조회에서 보강한 제목을 사용하되 원래 회차 순서로 정렬한다.
        List<NovelResponseDto> episodes = scrappedEpisodes.stream()
                                                  .sorted(Comparator.comparingInt(RawEpisodeContext::getSequence))
                                                  .map(context -> NovelResponseDto.of(context, rubyFormatter))
                                                  .toList();

        // 기존 DB의 ja가 평문이어도 응답에서만 현재 사전 발음을 복구한다.
        // 이미 저장된 한국어와 원문, 번역 재사용 판정은 변경하지 않는다.
        return new NovelPageResponseDto(PageNumberResponseDto.of(scrappedNovelDetail.getPageNumberContext()),
                TranslationUnit.of(existingNovel.getTitle(), rubyFormatter.markup(existingNovel.getTitle()),
                        existingNovel.getTitleKo()),
                TranslationUnit.of(existingNovel.getAuthor().getName(),
                        rubyFormatter.markup(existingNovel.getAuthor().getName()),
                        existingNovel.getAuthor().getNameKo()),
                TranslationUnit.of(existingNovel.getSynopsis(), rubyFormatter.markup(existingNovel.getSynopsis()),
                        existingNovel.getSynopsisKo()),
                episodes, existingNovel.getIsShortStory());
    }

    /**
     * 표시 언어에 맞는 작품과 회차 목록을 반환한다. 한국어는 기존 번역 흐름에 위임한다.
     * @param platformCode 원문 플랫폼
     * @param novelIdentifier 원문의 작품 식별자
     * @param page 요청할 목차 페이지 번호
     * @param targetLanguage 응답에서 사용할 대상 언어
     * @return 한국어는 기존 번역 응답, 영어는 원문과 표시용 일본어를 담은 응답
     */
    @SneakyThrows
    public NovelPageResponseDto episodes(
            PlatformCode platformCode, String novelIdentifier, int page, String targetLanguage) {
        String target = jp.co.translacat.novel.domain.NovelTargetLanguage.normalize(targetLanguage);
        if ("ko".equals(target))
            return episodes(platformCode, novelIdentifier, page);

        // 영어 상세 GET은 원문만 수집한다. 한국어 번역을 새로 생성하거나 legacy 저장값을 변경하지 않는다.
        Platform platform = platformService.getPlatformByCode(platformCode);
        PlatformUrlTemplate template = platformService.getUrlTemplate(platform.getId(), URL_TYPE);
        NovelStrategy strategy =
                strategy(platformCode)
                        .orElseThrow(() -> new EntityNotFoundException("지원하지 않는 플랫폼입니다: " + platformCode));
        NovelDetailContext detail = pageDetail(
                platformCode, strategy.scrape(strategy.getUrl(template.getUrlPattern(), novelIdentifier, page)), page);

        // 대상 언어에 맞춘 응답 사본을 만든다. 영어 상세 조회에서 한국어 저장본을 수정하지 않는다.
        NovelContext source = detail.getNovelContext();
        java.util.function.Function<TranslationUnit, TranslationUnit> raw = unit
                -> TranslationUnit.of(unit.getRawJa(), rubyFormatter.markup(unit.getRawJa()), null)
                           .forTarget(target, null);
        return new NovelPageResponseDto(PageNumberResponseDto.of(detail.getPageNumberContext()),
                raw.apply(source.getTitle()), raw.apply(source.getAuthor()), raw.apply(source.getSynopsis()),
                detail.getRawEpisodeContexts()
                        .stream()
                        .sorted(Comparator.comparingInt(RawEpisodeContext::getSequence))
                        .map(context -> NovelResponseDto.of(context, rubyFormatter).forTarget(target))
                        .toList(),
                source.isShortStory());
    }

    // 전체 목차를 주는 카쿠요무의 결과만 50개 단위로 나눈다. 허용 범위를 벗어난 요청에는 400을 반환한다.
    private NovelDetailContext pageDetail(PlatformCode platform, NovelDetailContext detail, int page) {
        if (platform != PlatformCode.KAKUYOMU)
            return detail;
        if (page < 1 || page > 10000)
            throw new jp.co.translacat.novel.domain.NovelProblem("PAGE_INVALID", 400);

        // 원본 목차를 회차 ID·순서 그대로 50개씩 표시하고 현재 페이지의 제목만 번역한다.
        var episodes = detail.getRawEpisodeContexts()
                               .stream()
                               .sorted(Comparator.comparingInt(RawEpisodeContext::getSequence))
                               .toList();

        // 정렬을 마친 다음 같은 경계를 페이지 이동 정보와 회차 부분 목록에 사용한다.
        int last = Math.max(1, (episodes.size() + 49) / 50);
        int from = Math.min((page - 1) * 50, episodes.size());
        var numbers =
                jp.co.translacat.domain.common.model.PageNumberContext.builder()
                        .current(page)
                        .first(page > 1 ? 1 : null)
                        .prev(page > 1 ? page - 1 : null)
                        .next(page < last ? page + 1 : null)
                        .last(last > page ? last : null)
                        .pages(java.util.stream.IntStream.rangeClosed(Math.max(1, page - 2), Math.min(last, page + 2))
                                        .boxed()
                                        .toList())
                        .build();
        return NovelDetailContext.builder()
                .novelContext(detail.getNovelContext())
                .pageNumberContext(numbers)
                .rawEpisodeContexts(episodes.subList(from, Math.min(from + 50, episodes.size())))
                .build();
    }

    /**
     * 수집한 작품 정보 중 바뀐 번역만 준비하고 작품 메타데이터를 저장한다.
     * @param platform 작품의 원문 플랫폼
     * @param novel 이전 작품 엔티티. 최초 조회이면 null
     * @param ctx 원문 제목·작가·상태·소개를 담은 문맥
     * @return 별도 트랜잭션에서 저장한 작품
     */
    public Novel saveAndGetNovel(Platform platform, Novel novel, NovelContext ctx) {
        // 이전 원문을 비교해 변경된 필드만 번역 대상으로 분리한다.
        List<TranslationUnit> dirtyUnits =
                new ArrayList<>(Objects.isNull(novel) ? ctx.getAllUnit() : ctx.compareAndGetDirtyUnits(novel));

        // 번역과 함께 저장할 일본어 표시 값을 먼저 구성한다.
        dirtyUnits.forEach(unit -> unit.setJa(furiganaProcessor.convertToRuby(unit.getRawJa())));

        // 기존 OpenAI 기반 AI 서버를 통해 변경된 작품 정보만 번역한다.
        if (!dirtyUnits.isEmpty()) {
            this.translationExecutor.executeDirect(dirtyUnits, AiRuleType.RANK);
        }

        // 제목과 소개의 표시·번역 값이 모두 채워진 문맥을 저장 경계에 전달한다.
        return novelSafeSaver.saveNovel(platform, ctx);
    }

    // 현재 인증된 계정의 양의 ID만 반환한다. 계정 주체를 확인할 수 없으면 작품 미발견 응답으로 처리한다.
    private long actor() {
        var authentication =
                org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null
                && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof jp.co.translacat.global.security.UserPrincipal principal
                && principal.getId() != null
                && principal.getId() > 0)
            return principal.getId();
        throw new jp.co.translacat.novel.domain.NovelProblem("NOVEL_NOT_FOUND", 404);
    }
}
