package jp.co.translacat.domain.novelgateway;

import jp.co.translacat.domain.novel.episode.entity.Episode;
import jp.co.translacat.domain.novel.episode.entity.EpisodeContent;
import jp.co.translacat.domain.novel.episode.respository.EpisodeContentRepository;
import jp.co.translacat.domain.novel.episode.respository.EpisodeRepository;
import jp.co.translacat.domain.novel.episode.service.EpisodeContentSafeSaver;
import jp.co.translacat.domain.novel.episode.service.EpisodeSafeSaver;
import jp.co.translacat.domain.novel.episode.service.EpisodeContentSnapshot;
import jp.co.translacat.domain.novel.novel.entity.Novel;
import jp.co.translacat.domain.novel.novel.model.RawEpisodeContext;
import jp.co.translacat.domain.novel.translation.model.TranslationUnit;
import jp.co.translacat.infrastructure.japanese.FuriganaProcessor;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LegacyNovelPersistenceTest {
    // 동일한 회차 메타데이터를 다시 저장할 때 최초 엔티티가 반환되고 쓰기를 생략하는지 확인한다.
    @Test
    void unchangedCachedEpisodeStillReturnsExistingEntity() {
        // 준비: 번역 캐시 적중 시 metadata에 변경이 없더라도 회차는 존재한다.
        var novel = mock(Novel.class);
        when(novel.getId()).thenReturn(7L);
        var episode = Episode.create(novel, "1", "雨", "雨", "비");
        var repository = mock(EpisodeRepository.class);
        when(repository.findAllByNovelIdAndIdentifierInOrderByIdentifierAsc(7L, List.of("1")))
                .thenReturn(List.of(episode));
        var context = RawEpisodeContext.builder().identifier("1").title(TranslationUnit.of("雨", "雨", "비")).build();

        // 미리 조회되도록 설정한 엔티티와 반환 객체를 비교한 다음 실제 저장 호출 여부를 검사한다.
        assertThat(new EpisodeSafeSaver(repository).saveEpisode(novel, context)).isSameAs(episode);
        verify(repository, never()).save(any());
    }

    // 번역이 불완전한 입력을 받으면 기존 본문을 삭제하거나 새 행을 쓰지 않아야 한다.
    @Test
    void invalidTranslationCannotEraseExistingContents() {
        // 준비
        var repository = mock(EpisodeContentRepository.class);
        var episode = mock(Episode.class);
        when(episode.getId()).thenReturn(3L);
        var saver =
                new EpisodeContentSafeSaver(repository, mock(EpisodeRepository.class), mock(FuriganaProcessor.class));

        // 기존 저장 상태와 별개로 한국어 결과가 빈 조각을 만들어 입력 검증 경계를 분리한다.
        var invalid = EpisodeContent.create(episode, 0, "雨。", "雨。", "");

        // 실행 및 검증
        assertThatThrownBy(()
                                   -> saver.saveEpisodeContents(
                                           episode, List.of(invalid), EpisodeContentSnapshot.fingerprint(List.of())))
                .isInstanceOf(IllegalStateException.class);
        verify(repository, never()).deleteAllByEpisodeId(anyLong());
        verify(repository, never()).batchInsertAll(anyList());
    }

    // 번역 시작 이후 다른 작업이 먼저 본문을 저장했으면 뒤늦게 끝난 결과가 기존을 교체하지 않아야 한다.
    @Test
    void newerPersistedContentsAreNeverOverwrittenByLateResult() {
        // 준비: 번역을 시작할 때 비어 있었지만 다른 작업이 먼저 저장했다.
        var repository = mock(EpisodeContentRepository.class);
        var episodeRepository = mock(EpisodeRepository.class);
        var episode = mock(Episode.class);
        when(episode.getId()).thenReturn(3L);
        when(episodeRepository.findForContentUpdate(3L)).thenReturn(java.util.Optional.of(episode));
        when(repository.findAllByEpisodeIdOrderBySequenceAsc(3L))
                .thenReturn(List.of(EpisodeContent.create(episode, 0, "新しい雨。", "新しい雨。", "새로운 비.")));
        var saver = new EpisodeContentSafeSaver(repository, episodeRepository, mock(FuriganaProcessor.class));

        // 스토어의 최신 본문과 구분되는 늦은 결과를 만들어 서로 다른 저장 기준을 비교한다.
        var late = EpisodeContent.create(episode, 0, "雨。", "雨。", "비.");

        // 실행 및 검증
        assertThatThrownBy(
                () -> saver.saveEpisodeContents(episode, List.of(late), EpisodeContentSnapshot.fingerprint(List.of())))
                .hasMessageContaining("existing data preserved");
        verify(repository, never()).deleteAllByEpisodeId(anyLong());
        verify(repository, never()).batchInsertAll(anyList());
    }

    // 상위 트랜잭션이 롤백될 때 커밋 뒤에만 실행하도록 등록한 본문 갱신 콜백은 호출되지 않아야 한다.
    @Test
    void rolledBackParentDoesNotScheduleContentReplacement() {
        // 준비
        var callback = mock(Runnable.class);
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            // 활성 트랜잭션의 동기화에 작업을 먼저 연결해 이후 완료 상태로 실행 여부를 제어한다.
            jp.co.translacat.global.utils.TransactionUtil.runAfterCommit(callback);

            // 실행: 상위 트랜잭션이 실패했다.
            org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations().forEach(sync
                    -> sync.afterCompletion(
                            org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK));

            // 검증
            verifyNoInteractions(callback);
        } finally {
            // 같은 스레드를 쓰는 다음 테스트에 트랜잭션 상태가 남지 않게 정리한다.
            org.springframework.transaction.support.TransactionSynchronizationManager.clear();
        }
    }
}
