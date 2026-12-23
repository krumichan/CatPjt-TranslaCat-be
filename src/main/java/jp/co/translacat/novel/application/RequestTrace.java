package jp.co.translacat.novel.application;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** 현재 HTTP 요청의 단조 시계 계측. 본문·인증 키·사용자 데이터는 기록하지 않는다. */
public final class RequestTrace {
    private static final ThreadLocal<RequestTrace> CURRENT = new ThreadLocal<>();
    private final String id;
    private final long started = System.nanoTime();
    private final Map<String, Object> values = new LinkedHashMap<>();

    private RequestTrace(String id) {
        this.id = id;
        values.put("sourceFetchIncluded", false);
    }

    /**
     * 현재 스레드에 새 소설 요청 추적 범위를 시작한다.
     * @param supplied 선택적으로 전달한 유효한 상관 ID. 비어 있으면 새 ID를 만든다.
     * @return 요청 범위의 추적 상태. 호출자가 종료 시 clear를 호출한다.
     * @throws jp.co.translacat.novel.domain.NovelProblem 넘겨받은 ID 형식이 유효하지 않을 때
     */
    public static RequestTrace begin(String supplied) {
        String id = supplied == null || supplied.isBlank() ? UUID.randomUUID().toString() : supplied;
        if (id.length() > 64
                || !id.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
            throw new jp.co.translacat.novel.domain.NovelProblem("TRACE_ID_INVALID", 400);
        }
        // 요청 ID 검증이 완료된 뒤에만 스레드 상태를 설정한다.
        RequestTrace trace = new RequestTrace(id);
        CURRENT.set(trace);
        return trace;
    }
    public static RequestTrace current() {
        return CURRENT.get();
    }
    public static String idOrNew() {
        return current() == null ? UUID.randomUUID().toString() : current().id;
    }
    public static void clear() {
        CURRENT.remove();
    }
    public String id() {
        return id;
    }
    public static double elapsed(long start) {
        return Math.max(0, (System.nanoTime() - start) / 1_000_000.0);
    }
    public static void duration(String name, long start) {
        if (current() != null)
            current().add(name, elapsed(start));
    }
    public void add(String name, double millis) {
        values.merge(name, millis, (a, b) -> ((Number) a).doubleValue() + ((Number) b).doubleValue());
    }
    public static void fetchedSource() {
        if (current() != null)
            current().values.put("sourceFetchIncluded", true);
    }

    /**
     * 응답 조립 시점까지 기록한 구간을 사본으로 반환한다. 관측하지 않은 값은 기존 응답 계약에 따라 비워 둔다.
     */
    public Map<String, Object> snapshot() {
        // 현재까지 관측한 값을 복사한 후 조립 시간을 추가해 이후 원래 추적 상태와 분리한다.
        var copy = new LinkedHashMap<>(values);
        copy.put("novelResponseAssemblyMs", elapsed(started));
        // 응답 직렬화/네트워크/브라우저 전달과 Provider 첫 토큰은 여기서 관측하지 않는다.
        copy.put("deliveryMs", null);
        copy.put("providerTtftMs", null);
        return copy;
    }
}
