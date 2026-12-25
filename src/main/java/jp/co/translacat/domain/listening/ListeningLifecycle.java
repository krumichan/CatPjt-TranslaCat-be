package jp.co.translacat.domain.listening;

import com.fasterxml.jackson.databind.JsonNode;
import jp.co.translacat.domain.user.deletion.AccountDataLifecycleAccess;
import jp.co.translacat.domain.user.deletion.AccountDeletionDomainCleanup;
import jp.co.translacat.domain.user.deletion.AccountDeletionStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** 듣기 표시 쓰기와 탈퇴 처리의 순서를 계정 잠금으로 조정한다. */
@Component
@ConditionalOnExpression("${listening.enabled:false} or ${listening.cleanup-enabled:false}")
class ListeningLifecycle implements AccountDeletionDomainCleanup {
    private final ListeningClient client;
    private final AccountDataLifecycleAccess accounts;

    ListeningLifecycle(ListeningClient client, AccountDataLifecycleAccess accounts) {
        this.client = client;
        this.accounts = accounts;
    }

    /** 탈퇴 접수 직전까지의 활성 계정만 대사 표시를 수정할 수 있다. */
    @Transactional
    public JsonNode set(long owner, ListeningController.Mark mark) {
        if (!accounts.lockActive(owner)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        // 전송 시간이 제한된 내부 요청을 계정 잠금이 유지되는 동안 실행한다.
        return client.send(owner, HttpMethod.PUT, "/marks", mark);
    }

    @Override
    public String domain() {
        return "LISTENING";
    }

    @Override
    public void requireReady() {
        client.requireReady();
    }

    /** 이미 삭제된 표시를 다시 지워도 성공하고, 원격 오류가 나면 기존 작업에서 재시도한다. */
    @Override
    @Transactional
    public boolean clean(AccountDeletionStore.Operation operation) {
        if (!accounts.lockDeletionAccepted(operation.userId())) {
            return false;
        }

        return client.send(operation.userId(), HttpMethod.DELETE, "/marks", null).asBoolean(false);
    }
}
