package jp.co.translacat.novel;

import jp.co.translacat.domain.novel.dictionary.dto.DictionaryRegisterDto;
import jp.co.translacat.domain.novel.dictionary.entity.JapaneseDictionary;
import jp.co.translacat.domain.novel.dictionary.repository.JapaneseDictionaryRepository;
import jp.co.translacat.domain.novel.dictionary.service.DictionaryService;
import jp.co.translacat.infrastructure.japanese.FuriganaProcessor;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DictionaryServiceTest {
    // 미등록 표면형을 새 사전에 저장하고 이후 표시에 사용할 발음 목록을 게시한다.
    @Test
    void newReadingIsStoredAndPublishedWithoutChangingEpisodeContent() {
        // 준비: 아직 사전에 없는 단어다.
        var repository = mock(JapaneseDictionaryRepository.class);
        var processor = mock(FuriganaProcessor.class);
        var service = new DictionaryService(repository, processor);
        var request = request("猫", "まお");
        when(repository.findBySurface("猫")).thenReturn(Optional.empty());
        when(repository.findAll()).thenReturn(List.of(JapaneseDictionary.create("猫", "まお")));

        // 실행: 등록 직후 사용자 사전 snapshot을 갱신한다.
        boolean registered = service.register(request);

        // 검증: 신규 저장과 발음 cache 갱신만 일어난다.
        assertThat(registered).isTrue();
        // 저장 성공을 확인한 뒤 새 표면형이 조회 캐시에 반영되는지 검증한다.
        verify(repository).save(any(JapaneseDictionary.class));
        verify(processor).syncCachedDict(Map.of("猫", "まお"));
    }

    // 이미 등록한 표면형은 같은 행의 읽기만 교정하며 새 발음 목록을 게시한다.
    @Test
    void existingReadingCanBeCorrectedWithoutDuplicateInsert() {
        // 준비: 동일 표면형이 이미 등록되어 있다.
        var repository = mock(JapaneseDictionaryRepository.class);
        var processor = mock(FuriganaProcessor.class);
        var service = new DictionaryService(repository, processor);
        var existing = JapaneseDictionary.create("猫", "ねこ");
        when(repository.findBySurface("猫")).thenReturn(Optional.of(existing));
        when(repository.findAll()).thenReturn(List.of(existing));

        // 실행: 같은 단어의 발음만 교정한다.
        boolean registered = service.register(request("猫", "まお"));

        // 검증: 중복 삽입 없이 DB entity와 새 화면 cache가 같은 발음을 사용한다.
        assertThat(registered).isTrue();
        assertThat(existing.getReading()).isEqualTo("まお");
        // 기존 객체에 새 읽기가 반영된 다음 별도 삽입이 없었는지 검증한다.
        verify(repository, never()).save(any(JapaneseDictionary.class));
        verify(processor).syncCachedDict(Map.of("猫", "まお"));
    }

    // 아직 커밋되지 않은 사용자 사전은 공개 표시를 바꾸지 않고 롤백 이후에도 같은 캐시가 유지된다.
    @Test
    void rolledBackRegistrationDoesNotPublishUncommittedReading() {
        // 준비: 저장 도중 트랜잭션이 롤백되는 경우를 제어한다.
        var repository = mock(JapaneseDictionaryRepository.class);
        var processor = mock(FuriganaProcessor.class);
        var service = new DictionaryService(repository, processor);
        when(repository.findBySurface("猫")).thenReturn(Optional.empty());
        when(repository.findAll()).thenReturn(List.of(JapaneseDictionary.create("猫", "まお")));
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        try {
            // 실행: register가 예약한 commit 후 callback에 롤백을 전달한다.
            service.register(request("猫", "まお"));
            verify(processor, never()).syncCachedDict(any());
            for (var callback : TransactionSynchronizationManager.getSynchronizations()) {
                // 등록 중 호출이 없음을 확인한 뒤 완료 콜백에 실패 상태를 전달한다.
                callback.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            }

            // 검증: DB에 없는 발음이 ruby cache에 반영되지 않는다.
            verify(processor, never()).syncCachedDict(any());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    // 새 읽기 게시를 커밋 완료 콜백까지 보류하고 완료된 등록의 발음을 표시 처리기에 전달해야 한다.
    @Test
    void committedRegistrationPublishesReadingBeforeReturningToCaller() {
        // 준비: 실제 트랜잭션의 commit 완료 callback을 제어한다.
        var repository = mock(JapaneseDictionaryRepository.class);
        var processor = mock(FuriganaProcessor.class);
        var service = new DictionaryService(repository, processor);
        when(repository.findBySurface("猫")).thenReturn(Optional.empty());
        when(repository.findAll()).thenReturn(List.of(JapaneseDictionary.create("猫", "まお")));
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        try {
            // 실행: 등록 중에는 cache를 바꾸지 않고 commit 후 발행한다.
            service.register(request("猫", "まお"));
            verify(processor, never()).syncCachedDict(any());
            for (var callback : TransactionSynchronizationManager.getSynchronizations()) {
                // 쓰기 중에 게시되지 않음을 확인한 뒤 커밋 완료를 재현해 등록한 값을 게시한다.
                callback.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
            }

            // 검증: 성공한 POST 다음 reader GET에는 새 발음 사전이 준비된다.
            verify(processor).syncCachedDict(Map.of("猫", "まお"));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    // 선택 복사에서 붙은 공백을 제거해 같은 표면형과 읽기를 조회·저장·표시한다.
    @Test
    void surroundingSpacesAreRemovedBeforeDictionaryLookupAndStorage() {
        // 준비: 선택 복사에서 앞뒤 공백이 들어왔으나 DB에는 정규화된 단어가 없다.
        var repository = mock(JapaneseDictionaryRepository.class);
        var processor = mock(FuriganaProcessor.class);
        var service = new DictionaryService(repository, processor);
        when(repository.findBySurface("猫")).thenReturn(Optional.empty());
        when(repository.findAll()).thenReturn(List.of(JapaneseDictionary.create("猫", "まお")));

        // 표면형과 읽기에 공백을 포함한 요청을 그대로 보내 정규화된 저장값을 확인한다.
        service.register(request("  猫  ", "  まお  "));

        // 검증: 원문과 정확히 일치하는 표면형을 등록하고 캐시에 게시한다.
        var saved = org.mockito.ArgumentCaptor.forClass(JapaneseDictionary.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getSurface()).isEqualTo("猫");
        assertThat(saved.getValue().getReading()).isEqualTo("まお");
        verify(processor).syncCachedDict(Map.of("猫", "まお"));
    }

    // 표면형과 읽기의 입력 차이를 그대로 전달할 합성 등록 DTO를 초기화한다.
    private static DictionaryRegisterDto request(String surface, String reading) {
        var request = new DictionaryRegisterDto();
        ReflectionTestUtils.setField(request, "surface", surface);
        ReflectionTestUtils.setField(request, "reading", reading);
        return request;
    }
}
