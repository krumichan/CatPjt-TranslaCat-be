package jp.co.translacat.domain.accountbook.category.service;

import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.repository.AccountBookRepository;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.category.dto.AccountBookCategoryRequestDto;
import jp.co.translacat.domain.accountbook.category.dto.AccountBookCategoryResponseDto;
import jp.co.translacat.domain.accountbook.category.entity.AccountBookCategory;
import jp.co.translacat.domain.accountbook.category.repository.AccountBookCategoryRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookCategoryService {
    private final AccountBookRepository accountBookRepository;
    private final AccountBookCategoryRepository accountBookCategoryRepository;

    private final AccountBookAccessService accountBookAccessService;

    public List<AccountBookCategoryResponseDto> getCategories(Long accountBookId, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        return accountBookCategoryRepository
                .findByAccountBookIdAndActiveTrueOrderByDisplayOrderAscNameAsc(accountBookId)
                .stream()
                .map(AccountBookCategoryResponseDto::from)
                .toList();
    }

    /**
     * 현재 멤버인 사용자가 같은 이름이 없는 새 분류를 마지막 표시 순서에 추가한다.
     * 가계부 접근, 빈 이름과 중복 이름은 예외로 전달한다.
     */
    @Transactional
    public AccountBookCategoryResponseDto createCategory(
            Long accountBookId, AccountBookCategoryRequestDto request, Long userId) {
        AccountBook accountBook = accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        // 접근 권한 이후 이름을 정규화하고 기존 분류와 중복되는지 확인한다.
        String name = normalizeName(request.name());

        accountBookCategoryRepository.findByAccountBookIdAndName(accountBookId, name).ifPresent(category -> {
            throw new IllegalArgumentException("Category already exists.");
        });

        // 중복이 없을 때만 표시 순서를 구해 새 분류를 저장한다.
        Integer nextDisplayOrder = getNextDisplayOrder(accountBookId);

        AccountBookCategory category = AccountBookCategory.create(accountBook, name, nextDisplayOrder);

        return AccountBookCategoryResponseDto.from(accountBookCategoryRepository.save(category));
    }

    /**
     * 권한을 확인한 호출자가 가계부 ID와 분류 이름으로 거래에 연결할 분류를 얻는다.
     * 같은 이름의 비활성 분류는 활성화하고 없으면 마지막 표시 순서에 새로 저장한다.
     */
    @Transactional
    public AccountBookCategory findOrCreateCategory(Long accountBookId, String categoryName) {
        AccountBook accountBook = getAccountBook(accountBookId);
        String normalizedName = normalizeName(categoryName);


        // 정규화한 이름으로 기존 행을 먼저 읽어 같은 분류를 복원하거나 재사용한 뒤 필요한 경우에만 생성한다.
        return accountBookCategoryRepository.findByAccountBookIdAndName(accountBookId, normalizedName)
                .map(category -> {
                    if (!Boolean.TRUE.equals(category.getActive())) {
                        category.activate();
                    }

                    return category;
                })
                .orElseGet(()
                                   -> accountBookCategoryRepository.save(AccountBookCategory.create(
                                           accountBook, normalizedName, getNextDisplayOrder(accountBookId))));
    }

    private AccountBook getAccountBook(Long accountBookId) {
        return accountBookRepository.findById(accountBookId)
                .orElseThrow(() -> new IllegalArgumentException("Account book not found."));
    }

    private Integer getNextDisplayOrder(Long accountBookId) {
        return accountBookCategoryRepository
                .findByAccountBookIdAndActiveTrueOrderByDisplayOrderAscNameAsc(accountBookId)
                .stream()
                .map(AccountBookCategory::getDisplayOrder)
                .max(Integer::compareTo)
                .map(order -> order + 1)
                .orElse(1);
    }

    private String normalizeName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Category name is required.");
        }

        return name.trim();
    }
}