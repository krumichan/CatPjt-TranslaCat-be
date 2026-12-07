package jp.co.translacat.domain.accountbook.fixedcost.entity;

import jakarta.persistence.*;
import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.currency.service.MoneyAmount;
import jp.co.translacat.global.utils.DomainStringUtil;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Entity
@Getter
@Table(name = "account_book_fixed_cost")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AccountBookFixedCost {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "account_book_id", nullable = false)
    private AccountBook accountBook;

    @Column(nullable = false, length = 100) private String title;

    @Column(length = 100) private String storeName;

    @Column(nullable = false, length = 100) private String category;

    @Column(nullable = false, precision = 28, scale = 8) private BigDecimal amount;

    @Column(nullable = false) private Integer paymentDay;

    @Column(nullable = false) private LocalDate startMonth;

    private LocalDate endMonth;

    private LocalDate lastGeneratedMonth;

    @Column(length = 500) private String memo;

    @Column(nullable = false) private Boolean active;

    @Column(nullable = false) private Boolean deleted;

    private LocalDateTime deletedAt;

    private AccountBookFixedCost(AccountBook accountBook, String title, String storeName, String category,
            BigDecimal amount, Integer paymentDay, LocalDate startMonth, LocalDate endMonth, String memo) {
        this.accountBook = accountBook;
        this.title = DomainStringUtil.normalizeRequired(title, "Title is required.");
        this.storeName = DomainStringUtil.normalizeNullable(storeName);
        this.category = DomainStringUtil.normalizeRequired(category, "Category is required.");
        this.amount = MoneyAmount.positive(amount, accountBook.getCurrency());
        this.paymentDay = paymentDay;
        this.startMonth = startMonth;
        this.endMonth = endMonth;
        this.memo = DomainStringUtil.normalizeNullable(memo);
        this.active = true;
        this.deleted = false;
    }

    public static AccountBookFixedCost create(AccountBook accountBook, String title, String storeName, String category,
            BigDecimal amount, Integer paymentDay, LocalDate startMonth, LocalDate endMonth, String memo) {
        return new AccountBookFixedCost(
                accountBook, title, storeName, category, amount, paymentDay, startMonth, endMonth, memo);
    }

    /**
     * 고정비 제목·상점·분류·금액과 결제 일정 및 메모를 변경한다.
     * 필수 이름이나 가계부 통화에 맞지 않는 금액은 기존 검증에서 실패한다.
     */
    public void update(String title, String storeName, String category, BigDecimal amount, Integer paymentDay,
            LocalDate startMonth, LocalDate endMonth, String memo) {
        this.title = DomainStringUtil.normalizeRequired(title, "Title is required.");
        this.storeName = DomainStringUtil.normalizeNullable(storeName);
        this.category = DomainStringUtil.normalizeRequired(category, "Category is required.");

        // 설명 필드를 정리한 뒤 통화 금액의 검증을 통과한 값으로만 결제 일정과 메모를 갱신한다.
        this.amount = MoneyAmount.positive(amount, accountBook.getCurrency());
        this.paymentDay = paymentDay;
        this.startMonth = startMonth;
        this.endMonth = endMonth;
        this.memo = DomainStringUtil.normalizeNullable(memo);
    }

    /**
     * 고정비를 삭제·비활성 상태로 표시하고 처리 시각을 기록한다.
     * 이미 만들어진 거래의 삭제는 이 엔티티 메서드의 책임 범위에 포함되지 않는다.
     */
    public void delete() {
        this.deleted = true;
        this.active = false;
        this.deletedAt = LocalDateTime.now();
    }

    public void activate() {
        this.active = true;
    }

    public void deactivate() {
        this.active = false;
    }

    public void updateLastGeneratedMonth(LocalDate lastGeneratedMonth) {
        this.lastGeneratedMonth = lastGeneratedMonth;
    }
}
