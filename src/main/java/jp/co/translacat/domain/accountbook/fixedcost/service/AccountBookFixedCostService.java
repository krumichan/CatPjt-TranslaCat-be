package jp.co.translacat.domain.accountbook.fixedcost.service;

import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.category.service.AccountBookCategoryService;
import jp.co.translacat.domain.accountbook.fixedcost.dto.*;
import jp.co.translacat.domain.accountbook.fixedcost.entity.AccountBookFixedCost;
import jp.co.translacat.domain.accountbook.fixedcost.repository.AccountBookFixedCostRepository;
import jp.co.translacat.domain.accountbook.transaction.entity.AccountBookTransaction;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionSourceType;
import jp.co.translacat.domain.accountbook.transaction.repository.AccountBookTransactionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookFixedCostService {
    private final AccountBookAccessService accountBookAccessService;
    private final AccountBookFixedCostRepository accountBookFixedCostRepository;
    private final AccountBookCategoryService accountBookCategoryService;
    private final AccountBookTransactionRepository accountBookTransactionRepository;

    /** 閲覧権限を確認し、削除されていない固定費を有効状態・支払日順で返す。 */
    public List<AccountBookFixedCostResponseDto> getFixedCosts(Long accountBookId, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        return accountBookFixedCostRepository
                .findByAccountBookIdAndDeletedFalseOrderByActiveDescPaymentDayAscIdDesc(accountBookId)
                .stream()
                .map(AccountBookFixedCostResponseDto::from)
                .toList();
    }

    /** 帳簿へ定期支出の雛形を登録する。終了年月が不正なときはカテゴリや雛形を書き込まない。 */
    @Transactional
    public AccountBookFixedCostResponseDto createFixedCost(
            Long accountBookId, AccountBookFixedCostRequestDto request, Long userId) {
        AccountBook accountBook = accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        // 期間を先に検証する。カテゴリは有効な定期支出を受け入れた後でのみ登録する。
        validateEndMonth(request);

        accountBookCategoryService.findOrCreateCategory(accountBookId, request.category());

        AccountBookFixedCost fixedCost =
                AccountBookFixedCost.create(accountBook, request.title(), request.storeName(), request.category(),
                        request.amount(), request.paymentDay(), toMonthDate(request.startYear(), request.startMonth()),
                        toNullableMonthDate(request.endYear(), request.endMonth()), request.memo());

        return AccountBookFixedCostResponseDto.from(accountBookFixedCostRepository.save(fixedCost));
    }

    /** 指定帳簿内の雛形を更新する。存在しない、削除済み、または別の帳簿の ID はエラーとする。 */
    @Transactional
    public AccountBookFixedCostResponseDto updateFixedCost(
            Long accountBookId, Long fixedCostId, AccountBookFixedCostRequestDto request, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        validateEndMonth(request);

        // 更新対象が同じ帳簿だと確認してからカテゴリを用意し、取引行ではなく雛形に反映する。
        AccountBookFixedCost fixedCost = getFixedCost(accountBookId, fixedCostId);

        accountBookCategoryService.findOrCreateCategory(accountBookId, request.category());

        fixedCost.update(request.title(), request.storeName(), request.category(), request.amount(),
                request.paymentDay(), toMonthDate(request.startYear(), request.startMonth()),
                toNullableMonthDate(request.endYear(), request.endMonth()), request.memo());

        return AccountBookFixedCostResponseDto.from(fixedCost);
    }

    /** 生成に使用する状態を切り替える。active が true の場合だけ有効にし、それ以外は無効にする。 */
    @Transactional
    public AccountBookFixedCostResponseDto updateActive(
            Long accountBookId, Long fixedCostId, Boolean active, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        AccountBookFixedCost fixedCost = getFixedCost(accountBookId, fixedCostId);

        if (Boolean.TRUE.equals(active)) {
            fixedCost.activate();
        } else {
            fixedCost.deactivate();
        }

        return AccountBookFixedCostResponseDto.from(fixedCost);
    }

    /** 指定帳簿の雛形を削除状態にして true を返す。対象が見つかる前に削除は行わない。 */
    @Transactional
    public boolean deleteFixedCost(Long accountBookId, Long fixedCostId, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        AccountBookFixedCost fixedCost = getFixedCost(accountBookId, fixedCostId);

        fixedCost.delete();

        return true;
    }

    /** 指定月に登録できる固定費と実際の日付を返す。権限や年月が無効な場合はエラーになる。 */
    public AccountBookFixedCostGenerationTargetsResponseDto getGenerationTargets(
            Long accountBookId, Integer year, Integer month, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        YearMonth targetMonth = toYearMonth(year, month);

        // 有効で、対象月の範囲に入り、同じ月にまだ生成されていない雛形から予定日を求める。
        List<AccountBookFixedCostGenerationTargetResponseDto> targets =
                getGeneratableFixedCosts(accountBookId, targetMonth)
                        .stream()
                        .map(fixedCost -> toGenerationTarget(fixedCost, targetMonth))
                        .toList();

        return AccountBookFixedCostGenerationTargetsResponseDto.of(year, month, targets);
    }

    /** 有効な会員に限り、未生成の定期支出と最終生成月を同じトランザクションで保存する。 */
    @Transactional
    public AccountBookFixedCostGenerateResponseDto generateTransactions(
            Long accountBookId, AccountBookFixedCostGenerateRequestDto request, Long userId) {
        // 帳簿の権限と月を確かめてから対象を取得する。取引と生成月の更新に同じ一覧を使う。
        AccountBook accountBook = accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        YearMonth targetMonth = toYearMonth(request.year(), request.month());

        List<AccountBookFixedCost> generatableFixedCosts = getGeneratableFixedCosts(accountBookId, targetMonth);

        List<AccountBookTransaction> transactions =
                generatableFixedCosts.stream()
                        .map(fixedCost -> toTransaction(accountBook, fixedCost, targetMonth))
                        .toList();

        accountBookTransactionRepository.saveAll(transactions);

        LocalDate generatedMonth = targetMonth.atDay(1);

        generatableFixedCosts.forEach(fixedCost -> updateLastGeneratedMonthIfAfter(fixedCost, generatedMonth));

        return new AccountBookFixedCostGenerateResponseDto(request.year(), request.month(), transactions.size());
    }

    /** バッチの帳簿単位で指定月の取引を生成する。有効な帳簿だけを選び、生成した件数を返す。 */
    @Transactional
    public AccountBookFixedCostGenerateResponseDto generateTransactionsForBatch(
            Long accountBookId, AccountBookFixedCostGenerateRequestDto request) {
        AccountBook accountBook = accountBookAccessService.getActiveAccountBook(accountBookId);

        return generateTransactionsInternal(accountBook, request);
    }

    // 有効な雛形から期間内か先に確認し、その後で対象月の生成済み取引を除外する。
    private List<AccountBookFixedCost> getGeneratableFixedCosts(Long accountBookId, YearMonth targetMonth) {
        return accountBookFixedCostRepository
                .findByAccountBookIdAndActiveTrueAndDeletedFalseOrderByPaymentDayAscIdDesc(accountBookId)
                .stream()
                .filter(fixedCost -> isTargetMonthInRange(fixedCost, targetMonth))
                .filter(fixedCost
                        -> !isAlreadyGenerated(
                                accountBookId, fixedCost.getId(), targetMonth.getYear(), targetMonth.getMonthValue()))
                .toList();
    }

    // 雛形の支払日と生成先の実際の取引日を両方含めて確認画面に渡す。
    private AccountBookFixedCostGenerationTargetResponseDto toGenerationTarget(
            AccountBookFixedCost fixedCost, YearMonth targetMonth) {
        return new AccountBookFixedCostGenerationTargetResponseDto(fixedCost.getId(), fixedCost.getTitle(),
                fixedCost.getStoreName(), fixedCost.getCategory(), fixedCost.getAmount(), fixedCost.getPaymentDay(),
                toTransactionDate(targetMonth, fixedCost.getPaymentDay()), fixedCost.getMemo());
    }

    // 明細の表示項目に加え、同じ雛形と月を後から検索できる生成元情報を取引へ保存する。
    private AccountBookTransaction toTransaction(
            AccountBook accountBook, AccountBookFixedCost fixedCost, YearMonth targetMonth) {
        return AccountBookTransaction.createFromFixedCost(accountBook, fixedCost.getTitle(), fixedCost.getStoreName(),
                fixedCost.getCategory(), fixedCost.getAmount(),
                toTransactionDate(targetMonth, fixedCost.getPaymentDay()), fixedCost.getMemo(), fixedCost.getId(),
                targetMonth.getYear(), targetMonth.getMonthValue());
    }

    // 過去月をあとから生成しても、最後に処理した月の最大値は後退させない。
    private void updateLastGeneratedMonthIfAfter(AccountBookFixedCost fixedCost, LocalDate generatedMonth) {
        if (fixedCost.getLastGeneratedMonth() == null || fixedCost.getLastGeneratedMonth().isBefore(generatedMonth)) {
            fixedCost.updateLastGeneratedMonth(generatedMonth);
        }
    }

    // 同じ帳簿に属する未削除の一件だけを返す。別の帳簿や削除済みの ID は未検出として扱う。
    private AccountBookFixedCost getFixedCost(Long accountBookId, Long fixedCostId) {
        return accountBookFixedCostRepository.findById(fixedCostId)
                .filter(fixedCost -> fixedCost.getAccountBook().getId().equals(accountBookId))
                .filter(fixedCost -> !Boolean.TRUE.equals(fixedCost.getDeleted()))
                .orElseThrow(() -> new IllegalArgumentException("Fixed cost not found."));
    }

    private LocalDate toMonthDate(Integer year, Integer month) {
        return LocalDate.of(year, month, 1);
    }

    // 終了年月が両方未指定なら期限なし、片方だけ指定された場合は入力エラー。
    private LocalDate toNullableMonthDate(Integer year, Integer month) {
        if (year == null && month == null) {
            return null;
        }

        if (year == null || month == null) {
            throw new IllegalArgumentException("End year and end month must be entered together.");
        }

        return LocalDate.of(year, month, 1);
    }

    // 必須年月の欠落と暦として不正な入力を、呼び出し側の入力例外へ変換する。
    private YearMonth toYearMonth(Integer year, Integer month) {
        if (year == null || month == null) {
            throw new IllegalArgumentException("Year and month are required.");
        }

        try {
            return YearMonth.of(year, month);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("Invalid year or month.", e);
        }
    }

    // 月初の値だけで期間を比較する。同じ月の開始と終了は有効とする。
    private void validateEndMonth(AccountBookFixedCostRequestDto request) {
        LocalDate startMonth = toMonthDate(request.startYear(), request.startMonth());

        LocalDate endMonth = toNullableMonthDate(request.endYear(), request.endMonth());

        if (endMonth != null && endMonth.isBefore(startMonth)) {
            throw new IllegalArgumentException("End month must be after start month.");
        }
    }

    // 開始月と終了月を含む範囲で判定する。終了が未指定なら開始月以降のすべてを受け入れる。
    private boolean isTargetMonthInRange(AccountBookFixedCost fixedCost, YearMonth targetMonth) {
        YearMonth startMonth = YearMonth.from(fixedCost.getStartMonth());

        if (targetMonth.isBefore(startMonth)) {
            return false;
        }

        if (fixedCost.getEndMonth() == null) {
            return true;
        }

        YearMonth endMonth = YearMonth.from(fixedCost.getEndMonth());

        return !targetMonth.isAfter(endMonth);
    }

    // 指定支払日がその月に存在しなければ月末を取引日に使う。
    private LocalDate toTransactionDate(YearMonth yearMonth, Integer paymentDay) {
        int day = Math.min(paymentDay, yearMonth.lengthOfMonth());
        return yearMonth.atDay(day);
    }

    // タイトルや金額ではなく、帳簿・生成元 ID・年月で同じ固定費の生成を照合する。
    private boolean isAlreadyGenerated(Long accountBookId, Long fixedCostId, Integer year, Integer month) {
        return accountBookTransactionRepository
                .existsByAccountBookIdAndSourceTypeAndSourceIdAndSourceYearAndSourceMonth(
                        accountBookId, AccountBookTransactionSourceType.FIXED_COST, fixedCostId, year, month);
    }

    // 帳簿を検証済みのバッチから呼ぶ。生成対象を確定して取引を保存した後、各雛形の最大生成月を進める。
    private AccountBookFixedCostGenerateResponseDto generateTransactionsInternal(
            AccountBook accountBook, AccountBookFixedCostGenerateRequestDto request) {
        Long accountBookId = accountBook.getId();

        YearMonth targetMonth = toYearMonth(request.year(), request.month());

        List<AccountBookFixedCost> generatableFixedCosts = getGeneratableFixedCosts(accountBookId, targetMonth);

        List<AccountBookTransaction> transactions =
                generatableFixedCosts.stream()
                        .map(fixedCost -> toTransaction(accountBook, fixedCost, targetMonth))
                        .toList();

        accountBookTransactionRepository.saveAll(transactions);

        LocalDate generatedMonth = targetMonth.atDay(1);

        generatableFixedCosts.forEach(fixedCost -> updateLastGeneratedMonthIfAfter(fixedCost, generatedMonth));

        return new AccountBookFixedCostGenerateResponseDto(request.year(), request.month(), transactions.size());
    }
}
