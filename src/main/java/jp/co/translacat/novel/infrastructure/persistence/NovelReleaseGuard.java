package jp.co.translacat.novel.infrastructure.persistence;

import org.springframework.jdbc.core.JdbcTemplate;

/** 소설 저장소의 생성자에서만 사용한다. 소설 모듈이 없는 서비스에는 빈을 추가하지 않는다. */
public final class NovelReleaseGuard {
    private NovelReleaseGuard() {}

    /**
     * 물리 배치와 내장 재개 승인에 따라 생성자가 이 카탈로그를 사용할 수 있는지 확인한다.
     *
     * @param jdbc 앱의 소유 카탈로그와 제어 상태를 읽는 연결
     * @param mode 공개 Go 경로를 선택한 값. 보호된 설치는 true 또는 false를 명시한다.
     * @param generation 운영자가 승인한 이동 세대. 보호되지 않은 구 설치에서만 생략할 수 있다.
     * @return 확인을 통과한 원래 연결
     * @throws IllegalStateException 설정·물리 배치·세대·쓰기 승인 중 하나라도 맞지 않는 경우
     */
    public static JdbcTemplate checked(JdbcTemplate jdbc, String mode, String generation) {
        Long tables = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
                    AND table_name IN ('novel_source_revision','novel_source_current',
                        'novel_shared_audio_publication') AND engine='InnoDB'
                """, Long.class);
        Long control = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
                    AND table_name IN ('novel_gate','novel_expected','novel_part_proof')
                """, Long.class);

        // 기존 원위치 설치에는 새 원장을 조회하지 않는다. 일부 표 누락·무설정 분리는 허용하지 않는다.
        boolean remote = "true".equals(mode);
        if (generation.isEmpty() && Long.valueOf(0).equals(control) && Long.valueOf(3).equals(tables)
                && (mode.isEmpty() || remote || "false".equals(mode))) {
            return jdbc;
        }
        if (!Long.valueOf(3).equals(control) || generation.isEmpty()
                || (!remote && !"false".equals(mode))
                || !generation.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
            throw new IllegalStateException("NOVEL_RELEASE_CONFIGURATION");
        }

        // 표가 돌아와도 공개 Go를 기본으로 유지한다. 별도 동결과 승인으로 바뀐 상태만 내장을 연다.
        boolean home = Long.valueOf(3).equals(tables);
        if (!home && (!remote || !Long.valueOf(0).equals(tables))) {
            throw new IllegalStateException("NOVEL_RELEASE_HOLD");
        }
        String expectedPhase = "REMOTE";
        if (home) {
            expectedPhase = remote ? "HOME" : "HOME_EMBEDDED";
        }

        // 같은 세대의 안정 상태만 허용하며 동결·중간 이동·미증명 복원 상태를 모두 막는다.
        Long allowed = jdbc.queryForObject("""
                SELECT COUNT(*) FROM novel_gate WHERE id=1 AND BINARY generation=BINARY ?
                  AND phase=? AND owner_drained=0 AND metadata_approved=0
                """, Long.class, generation, expectedPhase);
        if (!Long.valueOf(1).equals(allowed)) {
            throw new IllegalStateException("NOVEL_RELEASE_HOLD");
        }
        return jdbc;
    }
}
