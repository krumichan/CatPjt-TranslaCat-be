package jp.co.translacat.domain.user.service;

import jakarta.persistence.EntityNotFoundException;
import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.novel.platform.entity.Platform;
import jp.co.translacat.domain.novel.platform.service.PlatformService;
import jp.co.translacat.domain.user.dto.RecentViewSaveRequestDto;
import jp.co.translacat.domain.user.entity.RecentView;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.RecentViewType;
import jp.co.translacat.domain.user.repository.RecentViewRepository;
import jp.co.translacat.global.utils.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class RecentViewService {
    private final RecentViewRepository recentViewRepository;

    private final UserService userService;
    private final PlatformService platformService;

    public Optional<RecentView> findBy(Long userId, Long platformId, RecentViewType recentViewType, String novelId) {
        return this.findBy(userId, platformId, recentViewType, novelId, null);
    }

    public Optional<RecentView> findBy(
            Long userId, Long platformId, RecentViewType recentViewType, String novelId, String episodeId) {
        if (Objects.isNull(episodeId)) {
            return this.recentViewRepository.findByUserIdAndPlatformIdAndRecentViewTypeAndNovelIdAndEpisodeIdIsNull(
                    userId, platformId, recentViewType, novelId);
        }
        return this.recentViewRepository.findByUserIdAndPlatformIdAndRecentViewTypeAndNovelIdAndEpisodeId(
                userId, platformId, recentViewType, novelId, episodeId);
    }

    /**
     * 현재 로그인 사용자에게 속한 최근 열람 행을 삭제한다.
     * @param recentViewId 삭제할 목록 항목 ID
     * @return 해당 행의 소유권을 확인해 삭제했으면 true
     * @throws AccessDeniedException 다른 사용자가 소유한 최근 열람 행인 경우
     */
    @Transactional
    public Boolean delete(Long recentViewId) {
        User user = userService.findByEmail(SecurityUtil.getUsername());

        RecentView recentView =
                recentViewRepository.findById(recentViewId)
                        .orElseThrow(() -> new EntityNotFoundException("Recent View is not exist: " + recentViewId));

        // 대상 행을 찾은 뒤 로그인 사용자가 소유한 경우에만 삭제를 요청한다.
        if (!recentView.getUser().getId().equals(user.getId())) {
            throw new AccessDeniedException("Is not your recent view...");
        }

        this.recentViewRepository.deleteById(recentViewId);

        return true;
    }

    public List<RecentView> findTop5By(RecentViewType recentViewType) {
        User user = userService.findByEmail(SecurityUtil.getUsername());
        return this.recentViewRepository.findTop5ByUserIdAndRecentViewTypeOrderByViewedAtDesc(
                user.getId(), recentViewType);
    }

    /**
     * 요청의 열람 정보와 언어별 제목을 호출자의 최근 기록에 반영한다.
     * @param requestDto 작품이나 회차 키와 화면 표시 값
     * @return 저장 호출을 마쳤으면 true
     */
    @Transactional
    public boolean save(RecentViewSaveRequestDto requestDto) {
        this.save(requestDto.getPlatformCode(), requestDto.getType(), requestDto.getNovelId(),
                requestDto.getEpisodeId(), requestDto.getTitle(), requestDto.getTitleJa(), requestDto.getTitleKo(),
                requestDto.getTitleEn(), requestDto.getTargetLanguage());
        return true;
    }

    /**
     * 한국어 열람을 사용하는 기존 호출 형식으로 작품이나 회차를 최근 목록에 기록한다.
     * @param platformCode 작품을 제공하는 플랫폼 코드
     * @param recentViewType 최근 열람의 항목 종류
     * @param novelId 작품 ID
     * @param episodeId 회차 ID이며 작품 단위면 null
     * @param title 기본 표시 제목
     * @param titleJa 일본어 제목
     * @param titleKo 한국어 제목
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void save(PlatformCode platformCode, RecentViewType recentViewType, String novelId, String episodeId,
            String title, String titleJa, String titleKo) {
        save(platformCode, recentViewType, novelId, episodeId, title, titleJa, titleKo, null, "ko");
    }

    /**
     * 로그인 사용자와 작품·회차 조합으로 최근 열람을 만들거나 현재 제목과 마지막 방문 언어를 갱신한다.
     * @param platformCode 작품을 제공하는 플랫폼 코드
     * @param recentViewType 최근 열람의 항목 종류
     * @param novelId 작품 ID
     * @param episodeId 회차 ID이며 작품 단위면 null
     * @param title 기본 표시 제목
     * @param titleJa 일본어 제목
     * @param titleKo 한국어 제목
     * @param titleEn 영어 제목
     * @param targetLanguage 방문한 화면의 번역 대상 언어
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void save(PlatformCode platformCode, RecentViewType recentViewType, String novelId, String episodeId,
            String title, String titleJa, String titleKo, String titleEn, String targetLanguage) {
        // 언어는 마지막 방문 정보다. 기존 사용자·책·에피소드 소유권과 조회 키는 유지한다.
        String target = jp.co.translacat.novel.domain.NovelTargetLanguage.normalize(targetLanguage);
        User user = userService.findByEmail(SecurityUtil.getUsername());
        Platform platform = platformService.getPlatformByCode(platformCode);

        // 사용자와 플랫폼을 조회한 뒤 언어를 제외한 동일한 소유 키로 찾아 기존 행의 제목을 보존한다.
        this.findBy(user.getId(), platform.getId(), recentViewType, novelId, episodeId)
                .ifPresentOrElse(
                        recentView -> recentView.update(title, titleJa, titleKo, titleEn, target),
                        () -> recentViewRepository.save(RecentView.create(
                                user, platform, recentViewType, novelId, episodeId, title, titleJa, titleKo,
                                titleEn, target)));
    }
}
