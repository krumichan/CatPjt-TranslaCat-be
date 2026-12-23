package jp.co.translacat.novel.application;

import jp.co.translacat.novel.domain.CatalogModels;
import jp.co.translacat.novel.infrastructure.persistence.CatalogStore;
import jp.co.translacat.novel.infrastructure.japanese.NovelRubyFormatter;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class CatalogQueryService {
    private final CatalogStore store;
    private final NovelRubyFormatter ruby;

    public CatalogQueryService(CatalogStore store, NovelRubyFormatter ruby) {
        this.store = store;
        this.ruby = ruby;
    }

    /**
     * 현재 계정의 카탈로그 스냅샷을 읽고 저장된 결과의 일본어 표시를 현재 사전으로 보충한다.
     * @param actor 카탈로그 소유자 계정
     * @param id 조회할 스냅샷 ID
     * @return 작업 상태·순서·페이지 정보 및 표시용 제목이 포함된 응답
     */
    public CatalogModels.Snapshot snapshot(long actor, String id) {
        CatalogModels.Snapshot saved = store.snapshot(actor, id);

        // 소유자의 저장 결과를 읽은 뒤 응답 사본의 일본어 표시만 현재 사전으로 변환한다.
        List<CatalogModels.Item> items =
                saved.items()
                        .stream()
                        .map(item
                                -> new CatalogModels.Item(item.itemId(), item.identifier(), item.rank(),
                                        item.sourcePosition(), item.status(), display(item.title()),
                                        display(item.author()), display(item.synopsis()), display(item.statusText()),
                                        item.genreText(), item.isShortStory(), item.arrivalSequence(), item.errorCode(),
                                        item.cached()))
                        .toList();

        // 항목 변환이 끝나면 저장소가 반환한 진행 순서와 페이지 정보를 같은 스냅샷으로 묶는다.
        return new CatalogModels.Snapshot(saved.snapshotId(), saved.eventSequence(), saved.state(), saved.total(),
                saved.ready(), saved.failed(), saved.pageInfo(), saved.selector(), items, saved.traceId(),
                saved.sourceFetchMs());
    }

    private CatalogModels.Text display(CatalogModels.Text value) {
        // 원문 selector와 번역 목표 언어는 별개다. 기존 FE의 ko/en unit 계약을 유지하며
        // JA 원문을 번역문으로 채우지 않고 영어의 실제 번역·언어도 그대로 보존한다.
        boolean original = "ja".equals(value.targetLanguage());
        return new CatalogModels.Text(value.rawJa(), ruby.markup(value.rawJa()), original ? null : value.ko(),
                original ? null : value.translatedText(), original ? "ko" : value.targetLanguage());
    }
}
