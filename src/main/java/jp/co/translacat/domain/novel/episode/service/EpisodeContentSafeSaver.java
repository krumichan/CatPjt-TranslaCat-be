package jp.co.translacat.domain.novel.episode.service;

import jp.co.translacat.domain.novel.episode.entity.Episode;
import jp.co.translacat.domain.novel.episode.entity.EpisodeContent;
import jp.co.translacat.domain.novel.episode.respository.EpisodeContentRepository;
import jp.co.translacat.domain.novel.episode.respository.EpisodeRepository;
import jp.co.translacat.infrastructure.japanese.FuriganaProcessor;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class EpisodeContentSafeSaver {
    private final EpisodeContentRepository episodeContentRepository;
    private final EpisodeRepository episodeRepository;

    private final FuriganaProcessor processor;

    /**
     * 번역을 요청할 때의 회차 스냅샷과 현재 DB가 일치할 때, 해당 회차의 본문 전체를 새 트랜잭션에서 교체한다.
     * Spring을 통해 비동기로 호출하므로 반환 시점은 저장 완료 시점이 아니다.
     * @param episode 교체 대상 회차
     * @param contents 회차 식별자와 본문 순번이 유효한 교체용 레코드
     * @param expectedSnapshot 번역을 시작하기 전 본문의 지문
     * @throws IllegalStateException 입력이 불완전하거나 회차 또는 저장 기준이 달라졌을 때 작업에서 발생한다.
     */
    @Async
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void saveEpisodeContents(Episode episode, List<EpisodeContent> contents, String expectedSnapshot) {
        // 실패/빈 번역과 잘못된 회차·순번을 기존 데이터 삭제 전에 차단한다.
        if (contents.isEmpty()
                || expectedSnapshot == null
                || expectedSnapshot.isBlank()
                || contents.stream().anyMatch(content -> content == null
                        || content.getEpisode() == null
                        || !episode.getId().equals(content.getEpisode().getId())
                        || content.getContent() == null
                        || (!content.getContent().isBlank()
                                && (content.getContentKo() == null || content.getContentKo().isBlank())))
                || contents.stream().map(EpisodeContent::getSequence).distinct().count() != contents.size()) {
            throw new IllegalStateException("Novel content replacement is incomplete or invalid.");
        }

        // 동일 회차의 저장만 직렬화한다. 모델 호출은 이 짧은 트랜잭션 밖에서 이미 끝났다.
        episodeRepository.findForContentUpdate(episode.getId())
                .orElseThrow(() -> new IllegalStateException("Novel episode is missing."));
        List<EpisodeContent> current = episodeContentRepository.findAllByEpisodeIdOrderBySequenceAsc(episode.getId());
        if (!expectedSnapshot.equals(EpisodeContentSnapshot.fingerprint(current))) {
            throw new IllegalStateException(
                    "Novel content changed while translation was running; existing data preserved.");
        }

        // 저장 기준이 일치하면 이전 행을 제거하고 DELETE를 먼저 반영해 같은 순번을 안전하게 다시 쓴다.
        this.episodeContentRepository.deleteAllByEpisodeId(episode.getId());
        this.episodeContentRepository.flush();
        this.episodeContentRepository.batchInsertAll(contents);
    }

    /**
     * 새 사전 표면형과 발음으로 기존 회차의 일본어 루비를 다시 붙인다.
     * 후보가 없거나 치환 결과가 같으면 저장을 생략한다. 실제 갱신은 비동기 트랜잭션에서 완료된다.
     * @param surface 기존 원문에서 찾을 표면형
     * @param reading 생성할 루비의 발음
     */
    @Async
    @Transactional
    public void updateAllEpisodeContentsWithNewQuery(String surface, String reading) {
        // 표면형이 있는 원문만 읽어 검사한다. 후보가 없으면 루비 생성과 저장을 건너뛴다.
        List<EpisodeContent> contents = this.episodeContentRepository.findAllByContentContains(surface);
        if (contents.isEmpty()) {
            return;
        }

        // 모든 후보에 같은 루비를 쓰도록 표면형과 새 발음으로 대체 문자열을 한 번만 만든다.
        String synchronizedReplacement = this.processor.resolveDetailedRuby(surface, reading);

        // 기존 루비나 공백으로 글자 사이가 끊긴 경우까지 치환하도록 검색 패턴을 준비한다.
        StringBuilder patternString = new StringBuilder();
        for (int i = 0; i < surface.length(); i++) {
            patternString.append(Pattern.quote(String.valueOf(surface.charAt(i))));
            if (i < surface.length() - 1) {
                patternString.append("(?:<rt>.*?</rt></ruby><ruby>|<rt>.*?</rt></ruby>|\\s)*");
            }
        }

        String finalRegex = "(?:<ruby>)?" + patternString + "(?:<rt>.*?</rt></ruby>)?";

        // 일본어 표시 본문에 적용한 다음 값이 달라진 행만 모은다.
        List<EpisodeContent> updatedContents = new ArrayList<>();
        for (EpisodeContent content : contents) {
            String contentJa = content.getContentJa();
            if (contentJa == null || contentJa.isBlank())
                continue;

            String corrected = contentJa.replaceAll(finalRegex, synchronizedReplacement);

            if (!corrected.equals(contentJa)) {
                content.updateContentJa(corrected);
                updatedContents.add(content);
            }
        }

        if (!updatedContents.isEmpty()) {
            this.episodeContentRepository.saveAll(updatedContents);
        }
    }
}
