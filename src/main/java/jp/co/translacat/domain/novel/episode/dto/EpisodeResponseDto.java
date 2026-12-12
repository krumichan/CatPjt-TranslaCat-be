package jp.co.translacat.domain.novel.episode.dto;

import jp.co.translacat.domain.novel.episode.model.EpisodeContentContext;
import jp.co.translacat.domain.novel.episode.model.EpisodePagerContext;
import jp.co.translacat.domain.novel.translation.model.TranslationUnit;
import jp.co.translacat.novel.infrastructure.japanese.NovelRubyFormatter;
import lombok.Getter;

import java.util.ArrayList;
import java.util.List;

@Getter
public class EpisodeResponseDto {
    private EpisodePagerResponseDto pagerInfo;
    private TranslationUnit title;
    private List<TranslationUnit> contents;

    /**
     * 페이지 이동 정보, 제목과 본문을 회차 응답으로 조합한다.
     * @param pagerContext 이전·다음·목록으로 이동할 때 사용할 식별자
     * @param title 언어별 회차 제목
     * @param contents 원문 순서대로 전달할 본문 조각
     * @return 제목과 이동 정보를 담고, 본문은 순서를 보존하여 새 단위로 복사한 응답
     */
    public static EpisodeResponseDto of(
            EpisodePagerContext pagerContext, TranslationUnit title, List<EpisodeContentContext> contents) {
        EpisodeResponseDto result = new EpisodeResponseDto();
        result.pagerInfo = EpisodePagerResponseDto.of(pagerContext);
        result.title = title;

        // 응답용 본문은 새 단위로 복사해 입력 문맥을 변경하지 않는다.
        result.contents = new ArrayList<>();
        for (EpisodeContentContext content : contents) {
            TranslationUnit unit = new TranslationUnit(
                    content.getContent().getRawJa(), content.getContent().getJa(), content.getContent().getKo());
            result.contents.add(unit);
        }
        return result;
    }

    /**
     * 기본 회차 응답을 구성한 뒤 현재 사전의 읽기 표기를 일본어 표시값에 적용한다.
     * @param ruby 제목과 본문 표시용 읽기를 생성하는 변환기
     * @return 원문·기존 한국어 번역·회차 순서를 유지한 응답
     */
    public static EpisodeResponseDto of(EpisodePagerContext pagerContext, TranslationUnit title,
            List<EpisodeContentContext> contents, NovelRubyFormatter ruby) {
        EpisodeResponseDto result = of(pagerContext, title, contents);

        // 기본 응답이 준비된 후 현재 사전 표기를 덧씌운다. 이 변환은 응답 사본에만 적용한다.
        result.title = TranslationUnit.of(title.getRawJa(), ruby.markup(title.getRawJa()), title.getKo());
        result.contents =
                result.contents.stream()
                        .map(unit -> TranslationUnit.of(unit.getRawJa(), ruby.markup(unit.getRawJa()), unit.getKo()))
                        .toList();
        return result;
    }
}
