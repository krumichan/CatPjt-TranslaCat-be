package jp.co.translacat.infrastructure.languagelearning.growth;

import jp.co.translacat.domain.languagelearning.common.enums.LearningSource;
import jp.co.translacat.domain.languagelearning.growth.model.GrowthActivitySnapshot;
import jp.co.translacat.domain.languagelearning.growth.model.GrowthSnapshot;
import jp.co.translacat.domain.languagelearning.growth.port.GrowthReadGateway;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningServiceException;
import org.springframework.http.HttpStatus;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

public class RemoteGrowthGateway implements GrowthReadGateway {
    private final GrowthHttpClient client;

    public RemoteGrowthGateway(GrowthHttpClient client) {
        // 성장 조회는 필수 LL client가 없는 상태로 시작하지 않는다.
        this.client = java.util.Objects.requireNonNull(client, "Growth HTTP client is required.");
    }

    /**
     * 양수 사용자 ID와 최대 500개의 키를 받아 LL의 현재 성장 정보를 조회한다.
     * 키 목록이 범위를 넘으면 호출자가 나눈 뒤 다시 요청해야 한다.
     */
    @Override
    public GrowthSnapshot snapshot(Long userId, List<String> masteryKeys) {
        requireUser(userId);
        if (masteryKeys != null && masteryKeys.size() > 500)
            throw new IllegalArgumentException("키워드 조회는 500개씩 나누어 주세요.");

        // 성장의 현재 원본은 LL이다. 조회 요청에는 사용자와 필요한 mastery 범위만 전달한다.
        return client.snapshot(userId, masteryKeys);
    }

    /**
     * 사용자·출처·기간에 맞는 LL 활동을 첫 페이지부터 읽어 불변 목록을 반환한다.
     * 조회 중 revision이 달라지거나 커서가 전진하지 않으면 불완전한 목록을 반환하지 않고 실패한다.
     */
    @Override
    public List<GrowthActivitySnapshot> activities(Long userId, LearningSource source, LocalDate from, LocalDate to) {
        requireUser(userId);

        // LL 페이지의 동일 revision과 커서 전진을 확인해 조회 도중 바뀐 이력을 합치지 않는다.
        List<GrowthActivitySnapshot> result = new ArrayList<>();
        long after = 0;
        String revision = null;
        while (true) {
            var page = client.activities(userId, source, from, to, after);

            // 다른 revision의 결과를 이미 모은 목록에 합치기 전에 페이지의 revision을 확인한다.
            if (revision != null && !revision.equals(page.projectionRevision()))
                throw new LanguageLearningServiceException(HttpStatus.SERVICE_UNAVAILABLE, "GROWTH_READ_CHANGED",
                        "성장 이력이 갱신되어 다시 조회해야 합니다.");
            revision = page.projectionRevision();
            result.addAll(page.activities());
            if (page.nextAfterId() == null)
                break;

            // 다음 페이지가 있다면 이번 결과가 비어 있지 않고 커서가 증가해야 반복을 계속한다.
            if (page.nextAfterId() <= after || page.activities().isEmpty())
                throw new IllegalStateException("성장 조회 커서가 전진하지 않았습니다.");
            after = page.nextAfterId();
        }
        return List.copyOf(result);
    }

    private void requireUser(Long userId) {
        if (userId == null || userId <= 0)
            throw new IllegalArgumentException("userId는 양수여야 합니다.");
    }
}
