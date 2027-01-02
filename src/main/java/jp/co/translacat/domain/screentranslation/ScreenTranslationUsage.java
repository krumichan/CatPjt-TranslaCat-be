package jp.co.translacat.domain.screentranslation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import jp.co.translacat.domain.user.deletion.AccountDataLifecycleAccess;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.UUID;

/** 계정 행을 잠근 짧은 트랜잭션으로 예약과 정산을 분리한다. AI 대기 중에는 DB 잠금을 잡지 않는다. */
@Service
@ConditionalOnProperty(prefix = "translacat.screen-ai", name = "enabled", havingValue = "true")
class ScreenTranslationUsage {
    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");
    private static final long MINUTE = 60_000L;
    private final JdbcTemplate jdbc;
    private final AccountDataLifecycleAccess accounts;
    private final TransactionTemplate tx;
    private final int characterLimit;
    private final int requestLimit;
    private final boolean unlimited;

    // 관리자 전용 명시 설정에서만 월 한도를 해제한다. 일반 계정에 잘못 적용한 구성은 기동 전에 거부한다.
    ScreenTranslationUsage(JdbcTemplate jdbc, AccountDataLifecycleAccess accounts, PlatformTransactionManager manager,
            @Value("${translacat.screen-ai.monthly-characters:0}") int characterLimit,
            @Value("${translacat.screen-ai.monthly-requests:0}") int requestLimit,
            @Value("${translacat.screen-ai.admin-only:true}") boolean adminOnly,
            @Value("${translacat.screen-ai.admin-unlimited:false}") boolean unlimited) {
        if (unlimited && !adminOnly) {
            throw new IllegalStateException("Unlimited screen AI requires admin-only access");
        }

        this.unlimited = unlimited;
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.tx = new TransactionTemplate(manager);
        this.characterLimit = unlimited ? 0 : Math.max(0, characterLimit);
        this.requestLimit = unlimited ? 0 : Math.max(0, requestLimit);
    }

    record Usage(boolean enabled, boolean unlimited, String month, int characterLimit, long used, long reserved,
            long remaining, int requestLimit, long attempts, Instant resetsAt) {
    }

    // 운영 중 서버가 재시작된 경우에도 마지막 1분 이내에 시작된 예약만 예산을 점유한다.
    private Usage snapshot(long owner, Instant now) {
        YearMonth month = YearMonth.from(now.atZone(ZONE));
        Instant reset = month.plusMonths(1).atDay(1).atStartOfDay(ZONE).toInstant();
        if (!enabled()) {
            return new Usage(false, false, month.toString(), characterLimit, 0, 0, 0, requestLimit, 0, reset);
        }

        // 요청 횟수는 실패까지 포함한다. 글자 수는 확정한 번역과 아직 진행 중인 예약을 분리한다.
        long start = month.atDay(1).atStartOfDay(ZONE).toInstant().toEpochMilli();
        return jdbc.queryForObject("""
                select count(*) as attempts, coalesce(sum(charged_chars),0) as used_chars,
                       coalesce(sum(case when charged_chars is null and started_ms > ?
                                    then requested_chars else 0 end),0) as reserved_chars
                from screen_translation_usage where owner_id=? and started_ms>=? and started_ms<?
                """, (row, index) -> {
            long used = row.getLong("used_chars");
            long pending = row.getLong("reserved_chars");
            return new Usage(true, unlimited, month.toString(), characterLimit, used, pending,
                    Math.max(0, characterLimit - used - pending), requestLimit, row.getLong("attempts"), reset);
        }, now.toEpochMilli() - MINUTE, owner, start, reset.toEpochMilli());
    }

    // 인증된 계정이 실제 쓰기 가능한지 탈퇴 트랜잭션과 같은 잠금으로 검사한다.
    private void requireActive(long owner) {
        if (!accounts.lockActive(owner)) {
            throw new ScreenProblem(HttpStatus.FORBIDDEN, "INACTIVE_ACCOUNT");
        }
    }

    private boolean enabled() {
        return unlimited || (characterLimit > 0 && requestLimit > 0);
    }

    // 읽기 직전에도 계정 상태를 확인한다. 조회 자체는 시도 횟수에 포함되지 않는다.
    Usage current(long owner) {
        return tx.execute(status -> {
            requireActive(owner);
            return snapshot(owner, Instant.now());
        });
    }

    // 예약을 커밋한 호출만 외부 AI에 보낸다. 실패·타임아웃을 포함해 같은 요청 키는 재사용하지 않는다.
    void reserve(long owner, UUID id, int characters) {
        tx.executeWithoutResult(status -> {
            requireActive(owner);
            if (!enabled()) {
                throw new ScreenProblem(HttpStatus.FORBIDDEN, "SCREEN_AI_DISABLED");
            }
            Instant now = Instant.now();
            long started = now.toEpochMilli();
            if (!jdbc.queryForList("""
                    select request_id from screen_translation_usage where owner_id=? and request_id=?
                    """, String.class, owner, id.toString()).isEmpty()) {
                throw new ScreenProblem(HttpStatus.CONFLICT, "DUPLICATE_REQUEST");
            }

            // 월 경계를 지나도 동시 요청과 직전 1분의 호출 밀도를 제한한다.
            jdbc.queryForObject("""
                    select count(*) as recent, count(charged_chars) as finished
                    from screen_translation_usage where owner_id=? and started_ms>?
                    """, (row, index) -> {
                long recent = row.getLong("recent");
                if (recent != row.getLong("finished") || recent >= 30) {
                    throw new ScreenProblem(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", 2);
                }
                return recent;
            }, owner, started - MINUTE);

            // 월 한도가 없는 관리자도 같은 잠금, 중복 검사, 분당 제한과 사용량 정산을 거친다.
            if (!unlimited) {
                Usage usage = snapshot(owner, now);
                if (usage.remaining() < characters || usage.attempts() >= requestLimit) {
                    throw new ScreenProblem(HttpStatus.TOO_MANY_REQUESTS, "MONTHLY_LIMIT");
                }
            }
            jdbc.update("""
                    insert into screen_translation_usage(owner_id, request_id, started_ms, requested_chars)
                    values (?,?,?,?)
                    """, owner, id.toString(), started, characters);
        });
    }

    // 결과가 늦게 도착해 예약이 만료되거나 탈퇴한 계정에는 결과와 추가 차감을 모두 적용하지 않는다.
    Usage finish(long owner, UUID id, int charged) {
        return tx.execute(status -> {
            requireActive(owner);
            Instant now = Instant.now();
            int changed = jdbc.update("""
                    update screen_translation_usage set charged_chars=?
                    where owner_id=? and request_id=? and charged_chars is null and started_ms>?
                    and requested_chars>=?
                    """, charged, owner, id.toString(), now.toEpochMilli() - MINUTE, charged);
            if (changed != 1) {
                throw ScreenProblem.unavailable();
            }
            return snapshot(owner, now);
        });
    }

    // 구세대에서 탈퇴를 접수한 계정도 다시 확인한다. 사용자 복원과 경합하면 상태를 잠금 안에서 판정한다.
    void purgeWithdrawn() {
        var targets = jdbc.queryForList("""
                select distinct usage_row.owner_id from screen_translation_usage usage_row
                join `user` account on account.id=usage_row.owner_id
                where account.account_state in ('DELETION_PENDING','DELETED') limit 100
                """, Long.class);
        for (long target : targets) {
            tx.executeWithoutResult(status -> {
                if (accounts.lockDeletionAccepted(target)) {
                    jdbc.update("delete from screen_translation_usage where owner_id=?", target);
                }
            });
        }
    }

    // 지난달과 이번 달의 중복 방지 키를 유지한다. 한 번에 처리하는 양을 제한한다.
    void purge() {
        if (!enabled()) {
            return;
        }
        long cutoff = YearMonth.now(ZONE).minusMonths(1).atDay(1).atStartOfDay(ZONE).toInstant().toEpochMilli();
        jdbc.update("delete from screen_translation_usage where started_ms<? limit 5000", cutoff);
    }
}
