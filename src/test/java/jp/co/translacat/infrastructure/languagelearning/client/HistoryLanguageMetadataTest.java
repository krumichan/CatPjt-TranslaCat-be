package jp.co.translacat.infrastructure.languagelearning.client;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.languagelearning.history.dto.response.LearningHistoryItemResponseDto;
import jp.co.translacat.domain.languagelearning.level.dto.response.LevelTestHistoryItemResponseDto;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HistoryLanguageMetadataTest {
    private final ObjectMapper json = new ObjectMapper()
                                              .findAndRegisterModules()
                                              .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                                              .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);

    record Report(List<LearningHistoryItemResponseDto> history, LevelTestHistoryItemResponseDto summary) {}

    // 기존 중첩 이력과 레벨 요약에는 새 언어 필드만 null로 보완되고 저장된 점수가 보존되는지 확인한다.
    @Test
    void nestedReportAndLevelSummaryOnlyBackfillTheNewMetadata() throws Exception {
        // 준비: 기존 report.history와 레벨 상세 summary 형태를 한 응답 안에 둔다.
        byte[] bytes = """
                {"history":[{"activityId":"WRITING:-1","source":"WRITING","learningDate":"2026-10-16",
                  "title":"Writing","topic":"FREE","durationSeconds":0,"overallScore":null,
                  "completionStatus":"READY","evaluationStatus":"NOT_STARTED"}],
                 "summary":{"sessionId":1,"sessionType":"INITIAL","overallScore":80,
                  "proficiencyBand":"ADVANCED","domainScores":null,"completedAt":"2026-10-16T01:00:00"}}
                """.getBytes(StandardCharsets.UTF_8);

        // 최상위 보고서 타입으로 변환해 배열 안의 이력과 단일 레벨 요약을 모두 따라가는 경로를 검사한다.
        var report = HistoryLanguageMetadata.readValue(json, bytes, Report.class);

        // 검증: 새 언어만 null이며 원래의 상태·점수는 보존한다.
        assertNull(report.history().getFirst().originLanguage());
        assertNull(report.history().getFirst().learningLanguage());
        assertNull(report.summary().originLanguage());
        assertNull(report.summary().learningLanguage());
        assertEquals(80, report.summary().overallScore());
    }

    // 언어 필드가 생략된 경우에도 기존 제목과 길이가 없으면 역직렬화 오류가 나는지 확인한다.
    @Test
    void originalRequiredFieldsRemainStrictAfterMetadataBackfill() {
        // 준비: 새 언어 외에 기존 필수 title과 primitive durationSeconds도 빠진 계약이다.
        byte[] bytes = """
                {"activityId":"WRITING:-1","source":"WRITING","learningDate":"2026-10-16",
                 "topic":"FREE","overallScore":null,"completionStatus":"READY","evaluationStatus":"NOT_STARTED"}
                """.getBytes(StandardCharsets.UTF_8);

        // 실행 / 검증: 선택적 새 필드 때문에 이전 필수 필드 검증을 완화하지 않는다.
        assertThrows(com.fasterxml.jackson.databind.JsonMappingException.class,
                () -> HistoryLanguageMetadata.readValue(json, bytes, LearningHistoryItemResponseDto.class));
    }
}
