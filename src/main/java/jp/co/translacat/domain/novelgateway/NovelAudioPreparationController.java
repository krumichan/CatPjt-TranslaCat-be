package jp.co.translacat.domain.novelgateway;

import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.novel.novel.dto.NovelResponseDto;
import jp.co.translacat.domain.novel.novel.service.NovelService;
import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.global.utils.ResponseUtil;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayException;
import jp.co.translacat.infrastructure.novel.client.NovelServiceClient;
import jp.co.translacat.novel.application.NovelAudioService;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.NovelProblem;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/** 명시적으로 요청한 관리자 계정의 소설 원문 음성을 준비한다. */
@RestController
@RequestMapping("/api/v1/admin/novel/audio-preparation/{platform}/{novel}")
@PreAuthorize("hasRole('ADMIN')")
public class NovelAudioPreparationController {
    private final NovelService works;
    private final NovelAudioService audio;
    private final Optional<NovelServiceClient> remote;

    /** 준비 도구는 공개 재생 경로가 선택한 데이터 저장소를 함께 사용한다. */
    public NovelAudioPreparationController(NovelService works, NovelAudioService audio,
            Optional<NovelServiceClient> remote) {
        this.works = works;
        this.audio = audio;
        this.remote = remote;
    }

    public record Episodes(List<String> ids, Integer nextPage) {}

    /**
     * 관리자 음성 준비 도구에 작품의 회차 식별자와 다음 페이지를 반환한다.
     * @param platform 원문을 제공하는 플랫폼
     * @param novel 해당 플랫폼의 작품 식별자
     * @param page 1부터 시작하는 목차 페이지 번호
     * @return 검증한 원문 목차 결과. 단편은 단일 회차를 반환하며 새 번역이나 음성 합성을 시작하지 않는다.
     */
    @GetMapping
    public ResponseDto<Episodes> episodes(@PathVariable String platform, @PathVariable String novel,
            @RequestParam(defaultValue = "1") int page) {
        // 원문을 조회하기 전에 현재 계정의 관리자 권한을 확인한다.
        NovelReaderFacade.actor();
        return call(() -> {
            // 회차 없이 작품 ID만 받은 경우에도 기존 플랫폼별 검증을 적용한다.
            String site = EpisodeKey.normalizePlatform(platform);
            boolean kakuyomu = "kakuyomu".equals(site);
            EpisodeKey validated = new EpisodeKey(site, novel, kakuyomu ? "1" : "short");
            if (page < 1 || page > 10_000) {
                throw new NovelProblem("NOVEL_REQUEST_INVALID", 400);
            }
            // 작품·페이지 검증을 마친 뒤 원문 전용 조회를 호출해 준비 도구의 목록 조회로 번역을 시작하지 않는다.
            var index = works.episodes(kakuyomu ? PlatformCode.KAKUYOMU : PlatformCode.SYOSETU,
                    validated.novel(), page, "en");

            // 소설가가 되자의 단편은 정규 회차 대신 단편 식별자 한 개로 응답한다.
            if (index.isShortStory() && !kakuyomu) {
                return new Episodes(List.of("short"), null);
            }
            return new Episodes(index.episodes().stream().map(NovelResponseDto::getIdentifier).toList(),
                    index.pageInfo().getNextPage());
        });
    }

    /** 현재 revision의 일본어 원문과 이미 준비된 단위를 조회한다. */
    @GetMapping("/{episode}")
    public ResponseDto<?> plan(@PathVariable String platform, @PathVariable String novel,
            @PathVariable String episode, @RequestParam String voice,
            @RequestParam(required = false) String contentType) {
        long actor = NovelReaderFacade.actor();
        return call(() -> {
            var key = new EpisodeKey(platform, novel, episode);
            if (remote.isEmpty()) {
                return audio.preparationPlan(key, actor, voice, contentType);
            }

            Map<String, String> query = new HashMap<>();
            query.put("voice", voice);
            if (contentType != null) {
                query.put("contentType", contentType);
            }
            return remote.get().get(actor, preparedPath(key), query);
        });
    }

    /** 완료된 음성을 동일 revision의 R2 재생 자산으로 저장한다. */
    @PutMapping("/{episode}")
    public ResponseDto<?> upload(@PathVariable String platform,
            @PathVariable String novel, @PathVariable String episode,
            @RequestBody NovelAudioService.PreparedUpload upload) {
        long actor = NovelReaderFacade.actor();
        return call(() -> {
            var key = new EpisodeKey(platform, novel, episode);
            if (remote.isPresent()) {
                return remote.get().putPreparedAudio(actor, preparedPath(key), upload);
            }
            return audio.savePrepared(key, actor, upload);
        });
    }

    /** 모든 음성 자산이 준비된 회차를 운영 플레이어의 공유 재생 대상으로 확정한다. */
    @PutMapping("/{episode}/publication")
    public ResponseDto<Boolean> publish(@PathVariable String platform, @PathVariable String novel,
            @PathVariable String episode, @RequestParam String revision, @RequestParam String voice) {
        long actor = NovelReaderFacade.actor();
        return call(() -> {
            var key = new EpisodeKey(platform, novel, episode);
            if (remote.isPresent()) {
                remote.get().publishPreparedAudio(actor, preparedPath(key) + "/publication",
                        Map.of("revision", revision, "voice", voice));
            } else {
                audio.publishPrepared(key, actor, revision, voice);
            }
            return true;
        });
    }

    // 회차 키가 정규화한 경로만 내부 관리자 API로 위임한다.
    private static String preparedPath(EpisodeKey key) {
        return "/internal/v1/novel/admin/novel/audio-preparation/" + key.platform() + "/" + key.novel()
                + "/" + key.episode();
    }

    // 소설의 기존 공개 오류 코드를 준비 도구에도 유지한다.
    private static <T> ResponseDto<T> call(Supplier<T> operation) {
        try {
            return ResponseUtil.ok(operation.get());
        } catch (NovelProblem problem) {
            throw new NovelGatewayException(problem.status(), problem.code(), problem.retryable());
        }
    }
}
