package jp.co.translacat.domain.listening;

import com.fasterxml.jackson.databind.node.BooleanNode;
import jp.co.translacat.domain.user.deletion.AccountDataLifecycleAccess;
import jp.co.translacat.domain.user.deletion.AccountDeletionStore;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 실제 계정의 저장 내용을 수정하지 않고 계정 잠금과 삭제 호출의 순서를 확인한다. */
class ListeningLifecycleTest {
    private final AccountDataLifecycleAccess accounts = mock(AccountDataLifecycleAccess.class);
    private final ListeningClient client = mock(ListeningClient.class);
    private final ListeningLifecycle lifecycle = new ListeningLifecycle(client, accounts);
    private final ListeningController.Mark mark = new ListeningController.Mark("radio-milk", 1, "saved", true);
    private final AccountDeletionStore.Operation operation = new AccountDeletionStore.Operation(
            "test", 37L, null, "ACCEPTED", null, null, null, null);

    /** 탈퇴를 접수한 계정에서 뒤늦게 보낸 저장 요청은 내부 서버로 보내지 않는다. */
    @Test
    void rejectsInactiveOwnerBeforeWrite() {
        when(accounts.lockActive(37L)).thenReturn(false);

        var failure = assertThrows(ResponseStatusException.class, () -> lifecycle.set(37L, mark));

        assertEquals(HttpStatus.FORBIDDEN, failure.getStatusCode());
        verifyNoInteractions(client);
    }

    /** 저장 요청은 활성 계정을 잠근 후 같은 계정으로만 전송한다. */
    @Test
    void locksActiveOwnerBeforeWrite() {
        when(accounts.lockActive(37L)).thenReturn(true);
        when(client.send(37L, HttpMethod.PUT, "/marks", mark)).thenReturn(BooleanNode.TRUE);

        assertTrue(lifecycle.set(37L, mark).asBoolean());

        var calls = inOrder(accounts, client);
        calls.verify(accounts).lockActive(37L);
        calls.verify(client).send(37L, HttpMethod.PUT, "/marks", mark);
        verifyNoMoreInteractions(client);
    }

    /** 탈퇴가 접수되지 않은 계정의 표시는 지우지 않는다. */
    @Test
    void refusesCleanupWithoutAcceptedDeletion() {
        when(accounts.lockDeletionAccepted(37L)).thenReturn(false);

        assertFalse(lifecycle.clean(operation));

        verifyNoInteractions(client);
    }

    /** 삭제 실패를 완료로 오인하지 않고 재시도에서도 최초의 소유자만 지운다. */
    @Test
    void retriesOnlyTheAcceptedOwner() {
        when(accounts.lockDeletionAccepted(37L)).thenReturn(true);
        when(client.send(37L, HttpMethod.DELETE, "/marks", null))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE))
                .thenReturn(BooleanNode.FALSE, BooleanNode.TRUE);

        assertThrows(ResponseStatusException.class, () -> lifecycle.clean(operation));
        assertFalse(lifecycle.clean(operation));
        assertTrue(lifecycle.clean(operation));

        verify(accounts, times(3)).lockDeletionAccepted(37L);
        verify(client, times(3)).send(37L, HttpMethod.DELETE, "/marks", null);
        verifyNoMoreInteractions(client);
    }
}
