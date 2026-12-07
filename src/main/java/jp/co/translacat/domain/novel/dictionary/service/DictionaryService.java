package jp.co.translacat.domain.novel.dictionary.service;

import jakarta.annotation.PostConstruct;
import jp.co.translacat.domain.novel.dictionary.dto.DictionaryRegisterDto;
import jp.co.translacat.domain.novel.dictionary.entity.JapaneseDictionary;
import jp.co.translacat.domain.novel.dictionary.repository.JapaneseDictionaryRepository;
import jp.co.translacat.global.utils.TransactionUtil;
import jp.co.translacat.infrastructure.japanese.FuriganaProcessor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class DictionaryService {
    private final JapaneseDictionaryRepository repository;
    private final FuriganaProcessor processor;

    /**
     * 서비스 시작 중 DB 사전을 읽어 루비 처리기의 초기 캐시를 채운다.
     */
    @PostConstruct
    public void init() {
        this.refreshCache();
    }

    /**
     * 현재 DB 사전의 스냅샷으로 루비 처리기 캐시를 새로 고친다.
     */
    @Transactional(readOnly = true)
    public void refreshCache() {
        this.processor.syncCachedDict(dictionarySnapshot());
    }

    // 긴 표면형부터 처리하도록 순서를 고정하고, 같은 표면형은 처음 만난 발음을 사용한다.
    private Map<String, String> dictionarySnapshot() {
        return repository.findAll()
                .stream()
                .sorted(Comparator.comparingInt((JapaneseDictionary d) -> d.getSurface().length()).reversed())
                .collect(Collectors.toMap(JapaneseDictionary::getSurface, JapaneseDictionary::getReading,
                        (v1, v2)
                                -> v1, // 중복 키 발생 시 처리
                        LinkedHashMap::new // 순서 보장을 위해 LinkedHashMap 사용
                        ));
    }

    /**
     * 공백을 잘라낸 표면형과 발음을 사전에 추가하거나 기존 발음을 갱신한다.
     * 캐시 교체는 DB 커밋이 성공한 뒤에만 수행한다.
     * @return 등록 또는 갱신 요청이 처리되면 true
     * @throws IllegalArgumentException 공백 제거 후 표면형 또는 발음이 비어 있을 때
     */
    @Transactional
    public Boolean register(DictionaryRegisterDto dictionaryRegisterDto) {
        // 조회와 저장에 같은 표면형을 사용하도록 공백을 제거하고 입력을 먼저 검사한다.
        String surface = dictionaryRegisterDto.getSurface().strip();
        String reading = dictionaryRegisterDto.getReading().strip();
        if (surface.isEmpty() || reading.isEmpty()) {
            throw new IllegalArgumentException("Dictionary surface and reading must not be blank.");
        }

        // 기존 표면형의 발음 교정도 허용하되 같은 단어를 중복 삽입하지 않는다.
        this.repository.findBySurface(surface).ifPresentOrElse(entry
                -> entry.updateReading(reading),
                () -> this.repository.save(JapaneseDictionary.create(surface, reading)));

        // 신규 reader와 구형 표시 API는 원문에서 ruby를 재생성하므로 저장된 회차는 변경하지 않는다.
        // DB commit이 실패했을 때 화면 cache에만 새 발음이 남지 않게 성공 후 교체한다.
        Map<String, String> committedDictionary = dictionarySnapshot();
        TransactionUtil.runAfterCommit(() -> this.processor.syncCachedDict(committedDictionary));

        return true;
    }
}
