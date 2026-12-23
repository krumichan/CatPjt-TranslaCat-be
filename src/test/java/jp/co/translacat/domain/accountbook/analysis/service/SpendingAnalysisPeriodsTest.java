package jp.co.translacat.domain.accountbook.analysis.service;

import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos.*;
import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import static org.assertj.core.api.Assertions.*;

class SpendingAnalysisPeriodsTest {
    // 윤년 1분기와 연도를 넘는 하반기의 시작일과 열린 종료일이 달력에 맞는지 확인한다.
    @Test
    void quarterAndHalfHaveExactCalendarBounds() {
        // 1분기와 하반기를 각각 계산해 짧은 달과 연말에도 같은 구간 규칙을 쓰는지 확인한다.
        var quarter = SpendingAnalysisPeriods.resolve(
                new Request(PeriodType.QUARTERLY, 2024, null, "ko", null, 1, null, null, null));
        var half = SpendingAnalysisPeriods.resolve(
                new Request(PeriodType.HALF_YEARLY, 2026, null, "ko", null, null, 2, null, null));

        // 검증: 윤일과 연도 경계를 포함한다.
        assertThat(quarter.start()).isEqualTo(LocalDate.of(2024, 1, 1));
        assertThat(quarter.end()).isEqualTo(LocalDate.of(2024, 4, 1));
        assertThat(half.start()).isEqualTo(LocalDate.of(2026, 7, 1));
        assertThat(half.end()).isEqualTo(LocalDate.of(2027, 1, 1));
    }

    // 1월 말 시작의 사용자 지정 기간에서 종료일을 포함해 한 달에 닿는 경우만 허용하는지 확인한다.
    @Test
    void customDatesIncludeLastDayAndClampMonthEnd() {
        // 같은 1월 말 시작일에 종료일만 하루 다르게 해 달력 한 달의 경계를 비교한다.
        var accepted = new Request(PeriodType.CUSTOM, 2026, null, "ko", null, null, null, LocalDate.of(2026, 1, 31),
                LocalDate.of(2026, 2, 27));
        var tooShort = new Request(PeriodType.CUSTOM, 2026, null, "ko", null, null, null, LocalDate.of(2026, 1, 31),
                LocalDate.of(2026, 2, 26));

        // 실행 / 검증
        assertThat(SpendingAnalysisPeriods.resolve(accepted).end()).isEqualTo(LocalDate.of(2026, 2, 28));
        assertThatThrownBy(() -> SpendingAnalysisPeriods.resolve(tooShort))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(tooShort.isValidPeriod()).isFalse();
    }
}
