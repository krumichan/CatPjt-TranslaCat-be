package jp.co.translacat.infrastructure.japanese;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

@Component
@RequiredArgsConstructor
public class FuriganaProcessor {
    private final KuromojiFuriganaProcessor kuromojiFuriganaProcessor;
    private final SudachiFuriganaProcessor sudachiFuriganaProcessor;
    private final AtomicLong dictionaryRevision = new AtomicLong();

    public String convertToRuby(String rawJa) {
        return this.convertToRuby(rawJa, true);
    }

    public String convertToRuby(String rawJa, boolean useSudachi) {
        return useSudachi ? sudachiFuriganaProcessor.convertToRuby(rawJa)
                          : kuromojiFuriganaProcessor.convertToRuby(rawJa);
    }

    public String resolveDetailedRuby(String surface, String reading) {
        return this.resolveDetailedRuby(surface, reading, true);
    }

    public String resolveDetailedRuby(String surface, String reading, boolean useSudachi) {
        return useSudachi ? sudachiFuriganaProcessor.makeFineGrainedRuby(surface, reading)
                          : kuromojiFuriganaProcessor.makeFineGrainedRuby(surface, reading);
    }

    /** 같은 사전 스냅샷을 두 분석기에 배포하고 둘 다 교체된 다음 조회용 개정을 한 단계 올린다. */
    public void syncCachedDict(Map<String, String> newDict) {
        kuromojiFuriganaProcessor.syncCachedDict(newDict);
        sudachiFuriganaProcessor.syncCachedDict(newDict);

        // 두 엔진의 교체가 끝난 뒤 개정을 안내해 새 개정의 리더가 이전 사전을 읽는 시간을 줄인다.
        dictionaryRevision.incrementAndGet();
    }

    public long dictionaryRevision() {
        return dictionaryRevision.get();
    }
}
