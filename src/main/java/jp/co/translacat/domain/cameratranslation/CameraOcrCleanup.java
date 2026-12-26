package jp.co.translacat.domain.cameratranslation;

import jp.co.translacat.domain.user.deletion.AccountDataLifecycleAccess;
import jp.co.translacat.domain.user.deletion.AccountDeletionDomainCleanup;
import jp.co.translacat.domain.user.deletion.AccountDeletionStore;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 내장 OCR을 중지한 뒤에도 복호화 키나 AI 연결 없이 기존 계정의 작업을 삭제한다. */
@Component
final class CameraOcrCleanup implements AccountDeletionDomainCleanup {
    private final CameraOcrStore store;
    private final AccountDataLifecycleAccess accounts;
    private final TransactionTemplate transactions;

    // 신규 작업 접수와 동일한 계정 잠금 및 저장소를 사용한다.
    CameraOcrCleanup(CameraOcrStore store, AccountDataLifecycleAccess accounts, PlatformTransactionManager manager) {
        this.store = store;
        this.accounts = accounts;
        this.transactions = new TransactionTemplate(manager);
    }

    /** 계정 정리 오케스트레이터에 카메라가 소유한 영역의 이름을 제공한다. */
    @Override
    public String domain() {
        return "CAMERA_TRANSLATION";
    }

    /** 신규 SQL 적용 전에도 기존 계정 탈퇴를 허용하며 설치 중 스키마 오류는 보고한다. */
    @Override
    public void requireReady() {
        store.provisioned();
    }

    /** 탈퇴가 수락된 계정의 작업 데이터와 재전송 기록을 같은 경계에서 제거한다. */
    @Override
    public boolean clean(AccountDeletionStore.Operation operation) {
        return Boolean.TRUE.equals(transactions.execute(status -> {
            if (!store.provisioned()) {
                return true;
            }

            // 카메라 SQL이 설치된 경우 삭제 접수 상태를 잠근 다음에만 계정 행 전체를 지운다.
            if (!accounts.lockDeletionAccepted(operation.userId())) {
                return false;
            }

            store.deleteOwner(operation.userId());
            return true;
        }));
    }
}
