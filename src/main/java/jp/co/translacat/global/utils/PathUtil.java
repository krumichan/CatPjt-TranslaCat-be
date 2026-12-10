package jp.co.translacat.global.utils;

import lombok.experimental.UtilityClass;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Objects;

@Slf4j
@UtilityClass
public class PathUtil {
    /** 입력 URL의 경로를 반환한다. 비어 있거나 해석할 수 없는 주소는 빈 문자열을 반환한다. */
    public static String extractPath(String url) {
        if (Objects.isNull(url) || url.isBlank())
            return "";

        // 스킴이 없는 주소는 호스트를 포함한 URI로 파싱할 수 있도록 HTTPS를 보충한다.
        String urlToParse = url.contains("://") ? url : "https://" + url;

        try {
            URI uri = new URI(urlToParse);
            String path = uri.getPath();
            return (path != null) ? path : "";
        } catch (URISyntaxException e) {
            return "";
        }
    }

    public static String getQueryParamFirst(String url, String tagName) {
        try {
            return UriComponentsBuilder.fromUriString(url).build().getQueryParams().getFirst(tagName);
        } catch (Exception e) {
            log.warn("failed to extract query parameters from {}", url, e);
            return null;
        }
    }
}
