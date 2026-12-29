package jp.co.translacat.novel.infrastructure.persistence;

import jp.co.translacat.novel.domain.NovelProblem;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

/** R2 객체의 소유권과 상태를 기존 BE DataSource에서 짧은 SQL 명령으로 관리한다. */
@Repository
public class NovelAudioAssetStore {
    public static final long SHARED_AUDIO_OWNER = 0;
    private final NovelAccountFence accountFence;
    public record Asset(String id, String identity, String sourceKey, long actor, String language, int partIndex,
            String textSha256, String model, String objectKey, String checksum, Long bytes, String contentType,
            Double duration, String state, String owner, long fence, long leaseUntil, int attempts) {}
    public record Claim(Asset asset, boolean owner) {}

    private final JdbcTemplate jdbc;

    public void beginObjectWrite(Asset asset) {
        if (accountFence != null)
            accountFence.beginObjectWrite(asset.actor(), asset.identity(), asset.attempts());
    }

    public void finishObjectWrite(Asset asset, boolean confirmed) {
        if (accountFence != null)
            accountFence.finishObjectWrite(asset.identity(), asset.attempts(), confirmed);
    }

    public NovelAudioAssetStore(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    /** 저장소가 주입되기 전에 해당 세대의 원문과 발행 위치를 확인한다. */
    @Autowired
    public NovelAudioAssetStore(JdbcTemplate jdbc, NovelAccountFence accountFence,
            @org.springframework.beans.factory.annotation.Value("${novel.gateway.native-enabled:}") String mode,
            @org.springframework.beans.factory.annotation.Value("${novel.release.generation:}") String generation) {
        this(NovelReleaseGuard.checked(jdbc, mode, generation), accountFence);
    }

    public NovelAudioAssetStore(JdbcTemplate jdbc, NovelAccountFence accountFence) {
        this.accountFence = accountFence;
        this.jdbc = jdbc;
    }

    public Optional<Asset> find(String identity) {
        return jdbc.query("SELECT * FROM novel_audio_asset WHERE identity_hash=?", this::map, identity)
                .stream()
                .findFirst();
    }

    /** 현재 원문 버전의 공개 음성 회차가 발행됐는지 확인한다. */
    public boolean sharedPublished(String sourceKey, String revision, String voice) {
        return !jdbc.queryForList("SELECT 1 FROM novel_shared_audio_publication "
                + "WHERE source_key=? AND source_revision=? AND voice_name=?", Integer.class,
                sourceKey, revision, voice).isEmpty();
    }

    /** 준비 검증을 마친 회차는 같은 발행 요청을 반복해도 한 번만 기록한다. */
    public void publishShared(String sourceKey, String revision, String voice) {
        try {
            jdbc.update("INSERT INTO novel_shared_audio_publication(source_key,source_revision,voice_name,published_at) "
                    + "VALUES(?,?,?,?)", sourceKey, revision, voice, System.currentTimeMillis());
        } catch (DuplicateKeyException published) {
            // 이 회차와 보이스의 발행은 이미 확정됐다.
        }
    }

    public Claim claim(String identity, String sourceKey, long actor, String language, int partIndex, String textSha256,
            String model, String pronunciationVersion, long leaseMillis) {
        return claim(identity, sourceKey, actor, language, partIndex, textSha256, model, pronunciationVersion,
                leaseMillis, null, "wav");
    }

    /** 외부 합성 호출이 없는 준비 음성은 만료된 업로드 소유권을 다시 얻을 수 있다. */
    public Claim claimPrepared(String identity, String sourceKey, long actor, int partIndex, String textSha256,
            String model, String pronunciationVersion, long leaseMillis, String voice) {
        return claim(identity, sourceKey, actor, "ja", partIndex, textSha256, model, pronunciationVersion, leaseMillis,
                voice, "wav");
    }

    /** 관리자 게시 음성을 계정과 독립적인 원문 재생 자산으로 등록한다. */
    public Claim claimSharedOpus(String identity, String sourceKey, int partIndex, String textSha256,
            String model, String pronunciationVersion, long leaseMillis, String voice) {
        return claim(identity, sourceKey, SHARED_AUDIO_OWNER, "ja", partIndex, textSha256, model,
                pronunciationVersion, leaseMillis, voice, "ogg");
    }

    // 음성 키의 생성 또는 업로드를 선점한다. 현재 상태가 복구 가능한 경우에만 소유권을 다시 등록한다.
    private Claim claim(String identity, String sourceKey, long actor, String language, int partIndex,
            String textSha256, String model, String pronunciationVersion, long leaseMillis, String preparedVoice,
            String format) {
        // 개인 음성은 탈퇴 잠금을 공유한다. 공개 자산은 identity와 소유권 토큰으로 쓰기 경합을 막는다.
        return withAssetOwner(actor, () -> {
            long now = System.currentTimeMillis();
            String owner = UUID.randomUUID().toString();
            try {
                // identity unique가 두 BE 인스턴스의 첫 삽입 경합을 하나의 합성으로 묶는다.
                jdbc.update(
                        "INSERT INTO novel_audio_asset(asset_id,identity_hash,source_key,actor_id,language,part_index,"
                                + "text_sha256,pronunciation_version,model_name,voice_name,audio_format,state,owner_token,"
                                + "fence,lease_until,attempt_count,created_at,updated_at) "
                                + "VALUES(?,?,?,?,?,?,?,?,?,?,?,'GENERATING',?,1,?,1,?,?)",
                        UUID.randomUUID().toString(), identity, sourceKey, actor, language, partIndex, textSha256,
                        pronunciationVersion, model, preparedVoice == null ? "marin" : preparedVoice, format, owner,
                        now + leaseMillis, now, now);
                return new Claim(find(identity).orElseThrow(), true);
            } catch (DuplicateKeyException existing) {
                // 정상 자산·진행 중 자산은 재합성 대상이 아니다. 만료된 upload는 같은 바이트를 복구한다.
                // 같은 자산을 먼저 등록한 행을 읽은 뒤 필요한 복구 범위를 결정한다.
                Asset current = find(identity).orElseThrow();
                if (preparedVoice != null && ("UNCERTAIN".equals(current.state())
                        || "GENERATING".equals(current.state()) && current.leaseUntil() < now)) {
                    // 로컬 파일을 다시 제출하는 작업이므로, 이전 owner를 fence로 차단하고 쓰기를 이어간다.
                    int changed = jdbc.update("UPDATE novel_audio_asset SET state='GENERATING',owner_token=?,"
                                    + "fence=fence+1,lease_until=?,attempt_count=attempt_count+1,updated_at=? "
                                    + "WHERE identity_hash=? AND (state='UNCERTAIN' "
                                    + "OR (state='GENERATING' AND lease_until<?))",
                            owner, now + leaseMillis, now, identity, now);
                    return new Claim(find(identity).orElseThrow(), changed == 1);
                }
                if ("MISSING".equals(current.state())) {
                    int changed = jdbc.update("UPDATE novel_audio_asset SET state='GENERATING',owner_token=?,"
                                    + "fence=fence+1,lease_until=?,attempt_count=attempt_count+1,updated_at=? "
                                    + "WHERE identity_hash=? AND state='MISSING'",
                            owner, now + leaseMillis, now, identity);
                    return new Claim(find(identity).orElseThrow(), changed == 1);
                }

                // 합성 이후 업로드가 실패한 상태는 같은 시도의 바이트로 복구한다.
                if ("UPLOAD_FAILED".equals(current.state())
                        || "UPLOADING".equals(current.state()) && current.leaseUntil() < now) {
                    int changed = jdbc.update("UPDATE novel_audio_asset SET state='UPLOADING',owner_token=?,"
                                    + "fence=fence+1,lease_until=?,updated_at=? WHERE identity_hash=? "
                                    + "AND (state='UPLOAD_FAILED' OR (state='UPLOADING' AND lease_until<?))",
                            owner, now + leaseMillis, now, identity, now);
                    return new Claim(find(identity).orElseThrow(), changed == 1);
                }
                if ("GENERATING".equals(current.state()) && current.leaseUntil() < now) {
                    // provider 전송 후 process가 사라진 시도는 자동 재과금하지 않는다.
                    jdbc.update("UPDATE novel_audio_asset SET state='UNCERTAIN',owner_token=NULL,lease_until=0,"
                                    + "updated_at=? WHERE identity_hash=? AND state='GENERATING' AND lease_until<?",
                            now, identity, now);
                    return new Claim(find(identity).orElseThrow(), false);
                }
                return new Claim(current, false);
            }
        });
    }

    public void abandon(Asset owner) {
        jdbc.update("UPDATE novel_audio_asset SET state='MISSING',owner_token=NULL,lease_until=0,updated_at=? "
                        + "WHERE identity_hash=? AND owner_token=? AND fence=? AND state='GENERATING'",
                System.currentTimeMillis(), owner.identity(), owner.owner(), owner.fence());
    }

    /**
     * 현재 생성 소유권으로 객체 업로드에 필요한 체크섬과 메타데이터를 확정한다.
     * @return 업로드에 사용할 갱신된 자산
     * @throws NovelProblem 자산의 소유권이나 실행 상태가 변경됐을 때
     */
    public Asset uploading(Asset owner, String objectKey, String checksum, long bytes, String contentType,
            Double duration, long leaseMillis) {
        // 탈퇴 접수와 같은 사용자 잠금 안에서 쓰기 전체를 확정한다.
        return withAssetOwner(owner.actor(), () -> {
            // 생성 상태와 소유권 세대가 모두 일치해야 생성 바이트의 저장 의도를 다음 상태에 기록한다.
            int changed = jdbc.update("UPDATE novel_audio_asset SET state='UPLOADING',object_key=?,checksum_sha256=?,"
                            + "bytes=?,content_type=?,duration_seconds=?,lease_until=?,updated_at=? "
                            + "WHERE identity_hash=? AND owner_token=? AND fence=? AND state='GENERATING'",
                    objectKey, checksum, bytes, contentType, duration, System.currentTimeMillis() + leaseMillis,
                    System.currentTimeMillis(), owner.identity(), owner.owner(), owner.fence());
            if (changed != 1)
                throw new NovelProblem("AUDIO_CLAIM_LOST", 409);
            return find(owner.identity()).orElseThrow();
        });
    }

    /**
     * 검증된 객체가 있는 현재 소유자의 업로드를 재생 가능한 상태로 확정한다.
     * @throws NovelProblem 업로드 시작 시 받은 소유권이 현재 자산과 일치하지 않을 때
     */
    public void ready(Asset owner) {
        // 탈퇴 접수와 같은 사용자 잠금 안에서 쓰기 전체를 확정한다.
        withAssetOwner(owner.actor(), () -> {
            // 객체 확인을 끝낸 업로드 한 건만 준비 상태로 변경하고 해당 시도의 실행 소유권을 해제한다.
            int changed = jdbc.update("UPDATE novel_audio_asset SET state='READY',owner_token=NULL,lease_until=0,"
                            + "updated_at=? WHERE identity_hash=? AND owner_token=? AND fence=? AND state='UPLOADING'",
                    System.currentTimeMillis(), owner.identity(), owner.owner(), owner.fence());
            if (changed != 1)
                throw new NovelProblem("AUDIO_CLAIM_LOST", 409);
            return null;
        });
    }

    public void failed(Asset owner, String state) {
        if (!"UPLOAD_FAILED".equals(state) && !"UNCERTAIN".equals(state)) {
            throw new IllegalArgumentException("Unsupported audio failure state");
        }
        jdbc.update("UPDATE novel_audio_asset SET state=?,owner_token=NULL,lease_until=0,updated_at=? "
                        + "WHERE identity_hash=? AND owner_token=? AND fence=?",
                state, System.currentTimeMillis(), owner.identity(), owner.owner(), owner.fence());
    }

    public void missing(Asset asset) {
        jdbc.update("UPDATE novel_audio_asset SET state='MISSING',updated_at=? "
                        + "WHERE identity_hash=? AND state='READY' AND object_key=?",
                System.currentTimeMillis(), asset.identity(), asset.objectKey());
    }

    /**
     * 같은 계정과 원문 버전의 음성 조각을 준비된 자산 및 번역 기준에 연결한다.
     * 동일 조각을 재생성하면 현재 연결을 갱신한다. 신규 연결이 경합하면 같은 연결 키로 다시 갱신한다.
     */
    public void link(String sourceKey, String revision, long actor, String segmentId, String language, int partIndex,
            String assetId, String translationCacheKey) {
        // 탈퇴 접수와 같은 사용자 잠금 안에서 쓰기 전체를 확정한다.
        withActiveActor(actor, () -> {
            // 같은 원문 revision에서 KO가 바뀌면 현재 문장 연결만 새 asset으로 갱신한다.
            int updated = jdbc.update("UPDATE novel_audio_segment_link SET asset_id=?,translation_cache_key=? "
                            + "WHERE source_key=? AND source_revision=? AND actor_id=? AND segment_id=? "
                            + "AND language=? AND part_index=?",
                    assetId, translationCacheKey, sourceKey, revision, actor, segmentId, language, partIndex);
            if (updated == 1)
                return;
            try {
                // 기존 연결 갱신이 없을 때만 삽입을 시도한다. 다른 트랜잭션이 먼저 연결하면 해당 행을 갱신한다.
                jdbc.update("INSERT INTO novel_audio_segment_link(source_key,source_revision,actor_id,segment_id,"
                                + "language,part_index,asset_id,translation_cache_key) VALUES(?,?,?,?,?,?,?,?)",
                        sourceKey, revision, actor, segmentId, language, partIndex, assetId, translationCacheKey);
            } catch (DuplicateKeyException race) {
                jdbc.update("UPDATE novel_audio_segment_link SET asset_id=?,translation_cache_key=? "
                                + "WHERE source_key=? AND source_revision=? AND actor_id=? AND segment_id=? "
                                + "AND language=? AND part_index=?",
                        assetId, translationCacheKey, sourceKey, revision, actor, segmentId, language, partIndex);
            }
        });
    }

    // 자산의 저장 행을 복원한다. 크기와 길이의 SQL null을 실제 숫자 0과 구별한다.
    private Asset map(ResultSet row, int ignored) throws SQLException {
        long bytes = row.getLong("bytes");
        Long size = row.wasNull() ? null : bytes;

        // JDBC의 wasNull은 가장 최근 읽기 결과에만 적용되므로 각 숫자를 읽은 직후 확인한다.
        double duration = row.getDouble("duration_seconds");
        Double seconds = row.wasNull() ? null : duration;

        // 선택적인 숫자값을 복원한 뒤 저장 파일과 소유권의 나머지 필드를 조합한다.
        return new Asset(row.getString("asset_id"), row.getString("identity_hash"), row.getString("source_key"),
                row.getLong("actor_id"), row.getString("language"), row.getInt("part_index"),
                row.getString("text_sha256"), row.getString("model_name"), row.getString("object_key"),
                row.getString("checksum_sha256"), size, row.getString("content_type"), seconds, row.getString("state"),
                row.getString("owner_token"), row.getLong("fence"), row.getLong("lease_until"),
                row.getInt("attempt_count"));
    }

    public <T> T withActiveActor(long actor, java.util.function.Supplier<T> action) {
        return accountFence == null ? action.get() : accountFence.active(actor, action);
    }

    /** 업로드 소유권을 가진 공개·개인 자산의 상태 변경에 맞는 트랜잭션을 연다. */
    public <T> T withAssetOwner(long actor, java.util.function.Supplier<T> action) {
        return actor == SHARED_AUDIO_OWNER && accountFence != null
                ? accountFence.sharedAudio(action)
                : withActiveActor(actor, action);
    }

    private void withActiveActor(long actor, Runnable action) {
        if (accountFence == null)
            action.run();
        else
            accountFence.active(actor, action);
    }
}
