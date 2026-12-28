package catalog;

import jp.co.translacat.domain.common.enums.PlatformCode;
import jp.co.translacat.domain.novel.novel.model.NovelContext;
import jp.co.translacat.domain.novel.novel.model.RawEpisodeContext;
import jp.co.translacat.domain.novel.translation.model.TranslationUnit;
import jp.co.translacat.global.utils.TransactionUtil;
import jp.co.translacat.novel.domain.NovelProblem;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.LongConsumer;

/** 열린 Core 작업과 후속 커밋의 경계를 단일 Core 인스턴스에서 유지한다. */
public final class CoreWrites {
    private final JdbcTemplate core;
    private final ThreadLocal<String> callback = new ThreadLocal<>();

    // 접수를 먼저 영속한다. 만료된 토큰은 소유자 재기동 뒤에도 재사용할 수 없다.
    private String reserve(long actor) {
        return writer.call(Map.of("op","reserve","actor",actor)).textValue();
    }

    // 콜백이 롤백되거나 본문이 없을 때도 보류 중인 예약만 회수한다.
    private void releaseTicket(long actor, String ticket) {
        writer.call(Map.of("op","release","actor",actor,"ticket",ticket));
    }

    // 호출자가 보낸 계정 번호를 신뢰하지 않는다.
    void send(long actor, Map<String,Object> body) {
        body.put("actor",actor);
        if (callback.get()!=null) body.put("ticket",callback.get());
        writer.call(body);
    }
    private final org.springframework.transaction.support.TransactionTemplate fresh;
    private final CatalogClient writer;
    private final CatalogClient erase;
    private final Semaphore[] gates = new Semaphore[128];

    // 연결 대상은 시작할 때 고정한다. 사용자 요청이 선택할 수 없다.
    CoreWrites(JdbcTemplate core, CatalogClient writer, CatalogClient erase) {
        this.core = core;
        fresh = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(core.getDataSource()));
        fresh.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        fresh.setReadOnly(true);
        this.writer = writer;
        this.erase = erase;
        java.util.Arrays.setAll(gates, index -> new Semaphore(1, true));
    }

    // 동일 계정의 선행 작업이 완료 콜백을 마칠 때까지 후행 쓰기와 삭제를 막는다.
    private Semaphore enter(long actor) {
        if (actor <= 0) {
            throw new NovelProblem("ACCOUNT_UNAVAILABLE", 403);
        }
        Semaphore gate = gates[(int) (actor % gates.length)];
        if (!gate.tryAcquire()) {
            throw new NovelProblem("CATALOG_DRAINING", 409, true, 1000);
        }
        return gate;
    }

    // Core의 현재 계정 상태를 별도 읽기로 확인하고 작업 요청의 주체를 고정한다.
    private void check(long actor, String state) {
        var current = fresh.execute(status ->
                core.queryForList("SELECT account_state FROM user WHERE id=?", String.class, actor));
        if (current.size() != 1 || !state.equals(current.getFirst())) {
            throw new NovelProblem("ACCOUNT_UNAVAILABLE", 403);
        }
    }

    // 원문, 일본어 표시와 한국어 번역은 서로 대체할 수 없다.
    private Map<String, String> unit(TranslationUnit value) {
        var result = new HashMap<String, String>();
        result.put("rawJa", value.getRawJa());
        result.put("ja", value.getJa());
        result.put("ko", value.getKo());
        return result;
    }

    // 작품 커밋 이후에만 방문을 저장한다. 회차 사본은 원래 afterCompletion 시점에 확정한다.
    void save(long actor, String auditor, PlatformCode code, NovelContext book, RawEpisodeContext episode,
            LongConsumer visit) {
        var gate = enter(actor);
        var released = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable release = () -> {
            if (released.compareAndSet(false, true)) {
                gate.release();
            }
        };
        boolean registered = false;
        try {
            check(actor, "ACTIVE");
            var request = new HashMap<String, Object>();
            request.put("actor",actor);
            request.put("platform", code.name());
            request.put("novel", book.getIdentifier());
            request.put("episode", episode.getIdentifier());
            request.put("auditor", auditor);
            var page = new HashMap<>(request);
            page.put("op", "saveBook");
            page.put("genre", book.getGenreText());
            page.put("authorId", book.getAuthorIdentifier());
            page.put("author", unit(book.getAuthor()));
            page.put("title", unit(book.getTitle()));
            page.put("status", unit(book.getStatus()));
            page.put("synopsis", unit(book.getSynopsis()));
            page.put("shortStory", book.isShortStory());
            long id = writer.call(page).longValue();
            check(actor, "ACTIVE");
            visit.accept(id);

            // 호출 스레드의 보안 컨텍스트나 나중에 변경될 번역 객체를 다시 읽지 않는다.
            request.put("op", "saveEpisode");
            request.put("title", unit(episode.getTitle()));
            TransactionUtil.runAfterCompletion(() -> {
                try {
                    check(actor, "ACTIVE");
                    writer.call(request);
                } finally {
                    release.run();
                }
            });
            registered = true;
        } finally {
            if (!registered) {
                release.run();
            }
        }
    }

    /**
     * 현재 관리자 인증에 묶인 본문 사본을 커밋 후에만 전달한다.
     * @param code 수집한 플랫폼
     * @param novel 기존 작품의 식별자
     * @param episode 기존 회차의 식별자
     * @param contents 기존 거래에서 완성한 본문 사본
     * @param expected 번역 직전의 원문 및 루비 지문
     */
    public void onCommit(PlatformCode code, String novel, String episode,
            java.util.List<jp.co.translacat.domain.novel.episode.entity.EpisodeContent> contents, String expected) {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()
                || !(auth.getPrincipal() instanceof jp.co.translacat.global.security.UserPrincipal principal)
                || principal.getId() == null
                || auth.getAuthorities().stream().noneMatch(role -> "ROLE_ADMIN".equals(role.getAuthority()))) {
            throw new NovelProblem("ACCOUNT_UNAVAILABLE", 403);
        }
        long actor = principal.getId();
        String auditor = jp.co.translacat.global.utils.SecurityUtil.getAuditorIdentity();
        var lines = contents.stream().map(item -> {
            var line = new HashMap<String, Object>();
            line.put("sequence", item.getSequence());
            line.put("content", item.getContent());
            line.put("ja", item.getContentJa());
            line.put("ko", item.getContentKo());
            return line;
        }).toList();
        var request = Map.of("op", "replaceLines", "platform", code.name(), "novel", novel, "episode", episode,
                "lines", lines, "expected", expected, "auditor", auditor);
        var gate = enter(actor);
        String ticket = null;
        boolean registered = false;
        try {
            check(actor, "ACTIVE");
            ticket = reserve(actor);
            String reserved = ticket;
            TransactionUtil.runAfterCommit(() -> {
                check(actor, "ACTIVE");
                var payload = new HashMap<String,Object>(request);
                payload.put("ticket",reserved);
                payload.put("actor",actor);
                writer.call(payload);
            });
            // 롤백에서는 커밋 콜백이 실행되지 않는다. 두 경로 모두 마지막에 배출을 알린다.
            TransactionUtil.runAfterCompletion(() -> {
                gate.release();
                releaseTicket(actor,reserved);
            });
            registered = true;
        } finally {
            if (!registered) {
                gate.release();
                if (ticket!=null) releaseTicket(actor,ticket);
            }
        }
    }



    private final java.util.concurrent.ConcurrentHashMap<Long,Integer> pending =
            new java.util.concurrent.ConcurrentHashMap<>();

    // 마지막 예약만 제거한다. 등록 실패와 동기 실행도 정확히 한 번 회수한다.
    private void releasePending(long actor) {
        pending.compute(actor, (key, count) -> count == 1 ? null : count - 1);
    }

    /** 작업을 접수한 계정의 기존 완료 콜백을 보존하고 삭제보다 먼저 배출한다. */
    public void afterCompletion(Runnable action) {
        var context = org.springframework.security.core.context.SecurityContextHolder.getContext();
        var auth = context.getAuthentication();
        if (auth == null || !auth.isAuthenticated()
                || !(auth.getPrincipal() instanceof jp.co.translacat.global.security.UserPrincipal principal)
                || principal.getId() == null
                || auth.getAuthorities().stream().noneMatch(role -> "ROLE_ADMIN".equals(role.getAuthority()))) {
            throw new NovelProblem("ACCOUNT_UNAVAILABLE",403);
        }

        long actor = principal.getId();
        String ticket;
        var guard = enter(actor);
        try {
            check(actor, "ACTIVE");
            ticket = reserve(actor);
            pending.merge(actor, 1, Integer::sum);
        } finally {
            guard.release();
        }

        var done = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            TransactionUtil.runAfterCompletion(() -> {
                try {
                    if (org.springframework.security.core.context.SecurityContextHolder
                            .getContext().getAuthentication() != auth) {
                        throw new NovelProblem("ACCOUNT_UNAVAILABLE",403);
                    }
                    check(actor, "ACTIVE");
                    callback.set(ticket);
                    action.run();
                } finally {
                    if (done.compareAndSet(false,true)) {
                        callback.remove();
                        releasePending(actor);
                        releaseTicket(actor,ticket);
                    }
                }
            });
        } catch (RuntimeException | Error failure) {
            if (done.compareAndSet(false,true)) {
                        callback.remove();
                        releasePending(actor);
                        releaseTicket(actor,ticket);
                    }
            throw failure;
        }
    }

    // 동기 작성과 탈퇴 사이에서 같은 게이트를 사용한다.
    void submit(long actor, Runnable action) {
        var gate = enter(actor);
        try {
            check(actor, "ACTIVE");
            action.run();
            check(actor, "ACTIVE");
        } finally {
            gate.release();
        }
    }

}
