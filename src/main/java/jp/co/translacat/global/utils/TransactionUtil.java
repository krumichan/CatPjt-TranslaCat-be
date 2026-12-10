package jp.co.translacat.global.utils;

import lombok.experimental.UtilityClass;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Slf4j
@UtilityClass
public class TransactionUtil {
    public static void runAfterCompletion(Runnable runnable) {
        registerSync(null, runnable);
    }

    public static void runAfterCommit(Runnable runnable) {
        // 본문 저장은 상위 작업이 실패/롤백한 경우 실행하지 않는다.
        registerSync(TransactionSynchronization.STATUS_COMMITTED, runnable);
    }

    // 활성 트랜잭션이 있으면 완료 후 상태가 일치할 때 실행한다. 트랜잭션 밖에서 부르면 즉시 실행한다.
    private static void registerSync(Integer targetStatus, Runnable runnable) {
        // 호출 시점의 트랜잭션에 콜백을 묶어 상위 쓰기가 완료될 때까지 후속 처리를 미룬다.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (targetStatus == null || status == targetStatus) {
                        runnable.run();
                    }
                }
            });
        } else {
            log.debug("No active transaction found. Executing immediately.");
            runnable.run();
        }
    }
}
