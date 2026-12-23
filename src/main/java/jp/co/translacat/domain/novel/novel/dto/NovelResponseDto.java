package jp.co.translacat.domain.novel.novel.dto;

import jp.co.translacat.domain.novel.novel.model.RawEpisodeContext;
import jp.co.translacat.domain.novel.translation.model.TranslationUnit;
import jp.co.translacat.novel.infrastructure.japanese.NovelRubyFormatter;
import lombok.Getter;

@Getter
public class NovelResponseDto {
    private int sequence;
    private String identifier;

    private TranslationUnit title;

    /**
     * 회차 식별자와 순번을 유지하면서 제목을 지정된 언어의 표시 계약에 맞춘 응답 사본을 만든다.
     */
    public NovelResponseDto forTarget(String targetLanguage) {
        NovelResponseDto copy = new NovelResponseDto();
        copy.sequence = sequence;
        copy.identifier = identifier;
        copy.title = title.forTarget(targetLanguage, null);
        return copy;
    }

    /**
     * 수집한 회차의 순번·식별자와 현재 제목을 기본 목록 응답으로 변환한다.
     */
    public static NovelResponseDto of(RawEpisodeContext context) {
        NovelResponseDto result = new NovelResponseDto();
        result.sequence = context.getSequence();
        result.identifier = context.getIdentifier();
        result.title = context.getTitle();
        return result;
    }

    /**
     * 기본 목록 응답에서 일본어 표시 제목을 현재 사전의 읽기로 보충한다. 원문과 저장된 한국어 제목은 유지한다.
     */
    public static NovelResponseDto of(RawEpisodeContext context, NovelRubyFormatter ruby) {
        NovelResponseDto result = of(context);

        // 현재 표시를 응답에만 적용하도록 번역 단위를 새로 만든다.
        TranslationUnit title = result.title;
        result.title = TranslationUnit.of(title.getRawJa(), ruby.markup(title.getRawJa()), title.getKo());
        return result;
    }
}
