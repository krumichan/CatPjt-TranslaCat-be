package jp.co.translacat.domain.common.language.dto;

import jp.co.translacat.domain.common.language.entity.Language;
import lombok.Getter;

@Getter
public class RespLanguageDto {
    private String code;
    private String name;

    /** 언어 엔티티의 저장된 코드와 표시 이름을 응답으로 옮긴다. */
    public static RespLanguageDto of(Language language) {
        return of(language.getCode(), language.getName());
    }

    /** 지정 언어 코드와 표시 이름을 그대로 사용하는 응답 객체를 만든다. */
    public static RespLanguageDto of(String code, String name) {
        RespLanguageDto dto = new RespLanguageDto();

        dto.code = code;
        dto.name = name;

        return dto;
    }
}
