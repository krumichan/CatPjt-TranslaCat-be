package jp.co.translacat.domain.accountbook.receiptkeyword.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ReceiptCategorySuggestionPolicyTest {
    // 표기가 다른 기존 분류는 저장된 이름으로 되돌리고 기본 분류는 기본 출처를 유지하는지 확인한다.
    @Test
    void canonicalizesExistingAndDefaultNamesWithoutInventingDuplicates() {
        // 기존 분류 목록에 있는 이름은 대소문자가 달라도 새 항목으로 만들지 않고 원래 표기를 사용한다.
        assertThat(ReceiptCategorySuggestionPolicy.resolve(
                           "food", "matched items", List.of("Food"), List.of("식비", "기타")))
                .satisfies(result -> {
                    assertThat(result.name()).isEqualTo("Food");
                    assertThat(result.source()).isEqualTo("EXISTING");
                    assertThat(result.warnings()).isEmpty();
                });

        // 기존 분류를 확인한 후 일치하는 기본값은 출처를 DEFAULT로 구분하는지 검사한다.
        assertThat(ReceiptCategorySuggestionPolicy.resolve(
                           "식비", "prepared food", List.of("Food"), List.of("식비", "기타")))
                .satisfies(result -> {
                    assertThat(result.name()).isEqualTo("식비");
                    assertThat(result.source()).isEqualTo("DEFAULT");
                });
    }

    // 유효한 새 분류 후보는 새 제안으로, 누락되거나 사용할 수 없는 이름은 기존 분류 대체값으로 반환하는지 확인한다.
    @Test
    void preservesSafeNewSuggestionButFallsBackForMissingOrUnsafeNames() {
        assertThat(ReceiptCategorySuggestionPolicy.resolve(
                           "반려동물", "pet supplies", List.of("Food"), List.of("식비", "기타")))
                .satisfies(result -> {
                    assertThat(result.name()).isEqualTo("반려동물");
                    assertThat(result.source()).isEqualTo("NEW");
                    assertThat(result.warnings()).containsExactly("CATEGORY_NEW_SUGGESTION");
                });

        // 정상 신규 제안을 확인한 뒤 각 부적합 입력도 같은 기본 분류와 경고로 수렴하는지 검증한다.
        for (String unsafe : new String[] {null, "   ", "bad\nname", "---"}) {
            assertThat(ReceiptCategorySuggestionPolicy.resolve(unsafe, null, List.of("Food"), List.of("식비", "기타")))
                    .satisfies(result -> {
                        assertThat(result.name()).isEqualTo("기타");
                        assertThat(result.source()).isEqualTo("FALLBACK");
                        assertThat(result.warnings()).containsExactly("CATEGORY_FALLBACK_USED");
                    });
        }
    }
}
