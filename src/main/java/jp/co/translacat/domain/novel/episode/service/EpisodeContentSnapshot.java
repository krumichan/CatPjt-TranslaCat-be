package jp.co.translacat.domain.novel.episode.service;

import jp.co.translacat.domain.novel.episode.entity.EpisodeContent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

public final class EpisodeContentSnapshot {
    private EpisodeContentSnapshot() {
    }

    /**
     * 회차 본문을 저장 기준용 SHA-256 지문으로 변환한다.
     * 행은 순번대로, 각 행의 원문·일본어 표시·한국어 번역은 고정 순서로 비교한다.
     * @return UTF-8로 직렬화한 본문의 SHA-256 소문자 16진수 지문
     * @throws IllegalStateException SHA-256 구현을 얻을 수 없을 때
     */
    public static String fingerprint(List<EpisodeContent> contents) {
        // 위치·본문·번역·루비를 함께 비교해 늦은 저장이 새 번역/사전 변경을 덮지 못하게 한다.
        StringBuilder identity = new StringBuilder();
        contents.stream().sorted(Comparator.comparingInt(EpisodeContent::getSequence)).forEach(content -> {
            append(identity, Integer.toString(content.getSequence()));
            append(identity, content.getContent());
            append(identity, content.getContentJa());
            append(identity, content.getContentKo());
        });

        // 저장 전후 동일한 필드 표현을 축약해 늦게 끝난 작업에서 변경 여부를 비교한다.
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(identity.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Snapshot digest is unavailable.");
        }
    }

    // null과 빈 문자열을 구별하고, 길이 표시로 인접한 필드의 경계를 보존한다.
    private static void append(StringBuilder identity, String value) {
        if (value == null)
            identity.append("-1:");
        else
            identity.append(value.length()).append(':').append(value);
    }
}
