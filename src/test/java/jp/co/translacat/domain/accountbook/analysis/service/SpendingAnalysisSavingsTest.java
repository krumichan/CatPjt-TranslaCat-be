package jp.co.translacat.domain.accountbook.analysis.service;

import com.fasterxml.jackson.databind.json.JsonMapper;
import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos.SavingsScenario;
import jp.co.translacat.domain.accountbook.transaction.dto.AccountBookTransactionResponseDto;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SpendingAnalysisSavingsTest {
    // 지출 금액·거래명·메모를 그대로 파싱한 단일 합성 구매를 반환한다.
    private AccountBookTransactionResponseDto purchase(String amount, String title, String memo) throws Exception {
        return JsonMapper.builder().findAndAddModules().build().readValue(
                "{\"id\":1,\"accountBookId\":1,\"type\":\"EXPENSE\",\"amount\":\"" + amount + "\",\"title\":\"" + title
                        + "\",\"memo\":\"" + memo + "\",\"category\":\"쇼핑\"}",
                AccountBookTransactionResponseDto.class);
    }

    // 의도적으로 과장된 공급자 금액을 담은 제안을 반환한다. 계산에 사용할 제안 종류만 입력받는다.
    private SavingsScenario proposal(String kind) {
        return new SavingsScenario("999999", "999999", "999999", "999999", "0", 9999, 9999, 0, 0, kind,
                "선택 구매의 일부를 조정하는 가정");
    }

    // 공급자의 제안 금액과 다른 실제 영수증 금액에서 감축·대체 비용·절감 범위를 계산하는지 확인한다.
    @Test
    void ignoresProviderAmountsAndSubtractsReplacementCost() throws Exception {
        // 준비: 실제 구매 근거와 다른 공급자 금액을 보낸다.
        var purchases = List.of(purchase("10000", "커피", "아이스 라떼"));

        // 실행
        var result = SpendingAnalysisSavings.calculate(proposal("DRINK_REPLACEMENT"), purchases, 0, false);

        // 검증: 15% 감소 가정의 중간값에서 대체 음료 비용 65%를 뺀다.
        assertThat(result.basisAmount()).isEqualTo("10000");
        assertThat(result.grossReduction()).isEqualTo("1500");
        assertThat(result.replacementCost()).isEqualTo("975");
        assertThat(result.estimate()).isEqualTo("525");
        assertThat(result.lower()).isEqualTo("200");
        assertThat(result.upper()).isEqualTo("1000");
    }

    // 정수 안전 범위를 넘는 세 자리 소수 거래에서도 원금과 절감 기대값의 정밀도가 유지되는지 확인한다.
    @Test
    void preservesLargeDecimalAmountsWithoutFloatingPoint() throws Exception {
        // 소수점 아래 셋째 자리가 있는 큰 금액으로 정수나 부동소수점 반올림 손실을 확인한다.
        var purchases = List.of(purchase("9007199254740993.125", "장식", "추가 장식 구매"));

        // 실행
        var result = SpendingAnalysisSavings.calculate(proposal("SMALLER_SELECTION"), purchases, 3, false);

        // 검증
        assertThat(result.basisAmount()).isEqualTo("9007199254740993.125");
        assertThat(result.estimate()).isEqualTo("765611936652984.416");
    }

    // 부분 기간·불명확 지출·보호 지출 및 식사가 섞인 거래에는 절감 추정 값을 제공하지 않는지 확인한다.
    @Test
    void partialUnknownProtectedAndMixedMealPurchasesHaveNoForecast() throws Exception {
        // 준비
        var drink = purchase("1000", "카페", "커피");

        // 실행 / 검증: 산정 불가를 0원 절약으로 바꾸지 않는다.
        assertThat(SpendingAnalysisSavings.calculate(proposal("DRINK_REPLACEMENT"), List.of(drink), 0, true)).isNull();
        assertThat(SpendingAnalysisSavings.calculate(
                           proposal("SKIP_EXTRA_ITEM"), List.of(purchase("1000", "일반 결제", "")), 0, false))
                .isNull();
        assertThat(SpendingAnalysisSavings.calculate(
                           proposal("SKIP_EXTRA_ITEM"), List.of(purchase("1000", "약국", "처방약")), 0, false))
                .isNull();
        assertThat(SpendingAnalysisSavings.calculate(proposal("DRINK_REPLACEMENT"),
                           List.of(drink, purchase("2000", "식당", "정식과 커피")), 0, false))
                .isNull();
    }

    // 같은 금액의 탄산 음료는 계산에 사용하고 대량 생수는 음료 대체 대상에서 제외하는지 확인한다.
    @Test
    void knownSoftDrinksAndWaterAreDistinguishedByContents() throws Exception {
        // 금액은 동일하게 두고 품목명과 내용만 달리해 음료 유형으로 판단하는지 검사한다.
        var cola = purchase("10000", "Amazon コカ・コーラ", "コカ・コーラ ゼロ 24本");
        var water = purchase("10000", "Amazon 天然水", "天然水 24本");

        // 실행 / 검증
        assertThat(SpendingAnalysisSavings.calculate(proposal("DRINK_REPLACEMENT"), List.of(cola), 0, false).estimate())
                .isEqualTo("525");
        assertThat(SpendingAnalysisSavings.calculate(proposal("DRINK_REPLACEMENT"), List.of(water), 0, false)).isNull();
    }

    // 메모가 없어도 이름이 명확한 음료는 계산하고 같은 단어를 포함한 도구는 제외하는지 확인한다.
    @Test
    void namedDrinkWithoutMemoCanBeEstimatedButAnAccessoryCannot() throws Exception {
        // 준비: 실제 메뉴 이름과 같은 메뉴 이름이 붙은 도구를 구분한다.
        var drink = purchase("10000", "アメリカーノ", "");
        var accessory = purchase("10000", "アメリカーノ用グラス", "");

        // 실행 / 검증
        assertThat(
                SpendingAnalysisSavings.calculate(proposal("DRINK_REPLACEMENT"), List.of(drink), 0, false).estimate())
                .isEqualTo("525");
        assertThat(SpendingAnalysisSavings.calculate(proposal("DRINK_REPLACEMENT"), List.of(accessory), 0, false))
                .isNull();
    }
}
