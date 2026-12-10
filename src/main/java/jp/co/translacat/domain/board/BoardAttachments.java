package jp.co.translacat.domain.board;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.model.Part;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static jp.co.translacat.domain.board.BoardDtos.*;

@Slf4j
@Service
@RequiredArgsConstructor
class BoardAttachments {
    static final long MEMBER_MAX = 30_000_000;
    static final long R2_MAX = (5L << 40) - (5L << 30);
    private static final long MIB = 1L << 20;

    private static final RowMapper<StoredUpload> UPLOAD = (rs, index)
            -> new StoredUpload(UUID.fromString(rs.getString("id")), rs.getLong("bytes"), rs.getLong("part_bytes"),
                    rs.getString("upload_id"), rs.getString("state"), rs.getBoolean("expired"));

    private final JdbcTemplate jdbc;
    private final BoardStorage storage;
    private final PlatformTransactionManager transactions;

    // 게시판 유형에 맞는 파일 한도를 적용해 업로드 세션을 저장한다.
    UploadStatus start(Forum forum, long owner, Upload request) {
        // 업로드 ID를 만들기 전에 게시판의 바이트 한도와 파일명을 확인한다.
        long partBytes = partBytes(forum.type(), request.bytes());
        String filename = request.filename().replaceAll("[\\p{Cntrl}/\\\\]", "_").strip();
        if (filename.isEmpty()) {
            throw BoardException.invalid();
        }

        // 실패한 DB 저장 뒤에는 더 이상 사용할 수 없는 R2 업로드를 정리한다.
        UUID id = UUID.randomUUID();
        String uploadId = storage.start(id, filename);
        try {
            jdbc.update("""
                    INSERT INTO board_attachment
                        (id, board, forum_id, owner_id, filename, bytes, part_bytes, upload_id, state, expires_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'OPEN', UTC_TIMESTAMP(6) + INTERVAL 6 DAY)
                    """, id.toString(), forum.type().name(), forum.databaseId(), owner, filename, request.bytes(),
                    partBytes, uploadId);
        } catch (RuntimeException error) {
            try {
                storage.delete(id, uploadId);
            } catch (RuntimeException cleanupError) {
                error.addSuppressed(cleanupError);
            }
            throw error;
        }

        return new UploadStatus(id, partBytes, List.of(), false);
    }

    // 같은 작성자와 게시판의 업로드 상태를 조회하거나 완료 상태를 복구한다.
    @Transactional
    UploadStatus status(Forum forum, long owner, UUID id) {
        StoredUpload upload = owned(forum, owner, id);
        if (upload.ready()) {
            return new UploadStatus(id, upload.partBytes(), List.of(), true);
        }

        // 완료 응답이 끊긴 경우 저장된 객체를 확인하고 같은 업로드를 복구한다.
        if (verifiedObject(upload)) {
            markReady(id);
            return new UploadStatus(id, upload.partBytes(), List.of(), true);
        }

        List<Integer> completed = storage.parts(id, upload.uploadId())
                                          .stream()
                                          .filter(part -> validPart(upload, part))
                                          .map(Part::partNumber)
                                          .toList();
        return new UploadStatus(id, upload.partBytes(), completed, false);
    }

    // 작성자가 지정 게시판에 시작한 미완료 업로드의 유효한 조각 번호에 한해 서명 URL을 반환한다.
    @Transactional
    SignedUrl part(Forum forum, long owner, UUID id, int number) {
        StoredUpload upload = owned(forum, owner, id);
        if (upload.ready() || number < 1 || number > partCount(upload)) {
            throw BoardException.invalid();
        }

        // 요청 범위를 확인한 뒤 해당 조각의 바이트 길이를 계산해 서명에 포함한다.
        return new SignedUrl(storage.signPart(id, upload.uploadId(), number, partLength(upload, number)));
    }

    // 같은 게시판의 조각을 검증해 업로드를 완료한다.
    @Transactional
    Created complete(Forum forum, long owner, UUID id) {
        StoredUpload upload = owned(forum, owner, id);
        if (upload.ready()) {
            return new Created(id);
        }

        // 실제 파트 개수와 바이트를 R2에서 확인한 뒤 완료한다.
        if (!verifiedObject(upload)) {
            List<Part> parts = storage.parts(id, upload.uploadId())
                                       .stream()
                                       .sorted(Comparator.comparingInt(Part::partNumber))
                                       .toList();
            if (parts.size() != partCount(upload)
                    || parts.stream().map(Part::partNumber).distinct().count() != parts.size()
                    || parts.stream().anyMatch(part -> !validPart(upload, part))) {
                throw BoardException.invalid();
            }
            storage.complete(id, upload.uploadId(), parts);
        }

        if (!verifiedObject(upload)) {
            throw BoardException.storage();
        }
        markReady(id);
        return new Created(id);
    }

    // 현재 게시판에 올린 작성자 소유의 파일만 글에 연결한다.
    void attach(Forum forum, long owner, UUID entry, List<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }

        // 제출한 모든 파일을 현재 작성자와 게시판에 묶는다. 하나라도 잘못되면 글 저장도 롤백한다.
        if (ids.stream().anyMatch(Objects::isNull) || new HashSet<>(ids).size() != ids.size()) {
            throw BoardException.invalid();
        }

        int linkedCount = jdbc.queryForObject("""
                SELECT COUNT(*) FROM board_attachment WHERE entry_id = ? AND state = 'ATTACHED'
                """, Integer.class, entry.toString());
        if (linkedCount + ids.size() > 20) {
            throw BoardException.invalid();
        }

        for (UUID id : ids.stream().sorted().toList()) {
            int linked = jdbc.update("""
                    UPDATE board_attachment SET entry_id = ?, state = 'ATTACHED'
                    WHERE id = ? AND owner_id = ? AND board = ? AND forum_id <=> ? AND state = 'READY'
                      AND expires_at > UTC_TIMESTAMP(6)
                    """, entry.toString(), id.toString(), owner, forum.type().name(), forum.databaseId());
            if (linked != 1) {
                throw BoardException.invalid();
            }
        }
    }

    List<Attachment> list(UUID entry) {
        return jdbc.query("""
                SELECT id, filename, bytes FROM board_attachment
                WHERE entry_id = ? AND state = 'ATTACHED' ORDER BY id
                """,
                (rs, index)
                        -> new Attachment(
                                UUID.fromString(rs.getString("id")), rs.getString("filename"), rs.getLong("bytes")),
                entry.toString());
    }

    // 호출자가 열람을 확인한 글의 ATTACHED 파일에만 서명 URL을 만든다. 연결이 없으면 조회 오류다.
    SignedUrl download(UUID entry, UUID id) {
        boolean linked = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM board_attachment
                    WHERE id = ? AND entry_id = ? AND state = 'ATTACHED')
                """, Boolean.class, id.toString(), entry.toString()));
        if (!linked) {
            throw BoardException.missing();
        }

        // 글과 객체의 연결을 확인한 뒤에만 원격 다운로드를 서명한다.
        return new SignedUrl(storage.download(id));
    }

    void remove(UUID entry) {
        jdbc.update("""
                UPDATE board_attachment SET state = 'DELETE', entry_id = NULL, expires_at = UTC_TIMESTAMP(6)
                WHERE entry_id = ? AND state = 'ATTACHED'
                """, entry.toString());
    }

    // 만료된 업로드 후보를 최대 열 개 확인한 뒤 각 행의 최신 상태와 외부 객체를 독립적으로 정리한다.
    @Scheduled(fixedDelayString = "${translacat.board.storage.cleanup-interval-ms:60000}", initialDelayString = "60000")
    void cleanExpired() {
        // 후보를 찾는 동안 다른 첨부의 업로드나 글 등록을 잠그지 않는다.
        List<String> expired = jdbc.queryForList("""
                SELECT id FROM board_attachment
                WHERE state IN ('OPEN', 'READY', 'DELETE') AND expires_at <= UTC_TIMESTAMP(6)
                ORDER BY expires_at LIMIT 10
                """, String.class);

        // 후보를 잠금 밖에서 읽은 후 제거 작업별로 트랜잭션을 열어 서로 다른 첨부의 영향을 줄인다.
        var transaction = new TransactionTemplate(transactions);
        for (String id : expired) {
            transaction.executeWithoutResult(status -> cleanOne(id));
        }
    }

    // 만료 상태를 잠금 아래 재확인하고 원격 작업과 DB 상태를 정리한다. 저장소 정리에 실패하면 한 시간 뒤 다시 시도한다.
    private void cleanOne(String id) {
        // 업로드 완료·글 등록과 같은 행에서 상태를 다시 확인한다.
        var expired = jdbc.query("""
                SELECT a.*, TRUE AS expired FROM board_attachment a
                WHERE id = ? AND state IN ('OPEN', 'READY', 'DELETE') AND expires_at <= UTC_TIMESTAMP(6)
                FOR UPDATE
                """, UPLOAD, id);
        if (expired.isEmpty()) {
            return;
        }

        // 아직 후보인 행에 대해서만 외부 삭제를 실행하고 성공한 뒤 DB 행을 지운다.
        StoredUpload upload = expired.getFirst();
        try {
            storage.delete(upload.id(), upload.uploadId());
            jdbc.update("DELETE FROM board_attachment WHERE id = ?", id);
        } catch (BoardException failure) {
            // 실패한 외부 정리는 기록을 유지해 다시 시도한다.
            log.warn("Board attachment cleanup will retry ({})", failure.getMessage());
            jdbc.update("""
                    UPDATE board_attachment SET state = 'DELETE', expires_at = UTC_TIMESTAMP(6) + INTERVAL 1 HOUR
                    WHERE id = ?
                    """, id);
        }
    }

    // 게시판 유형별 최대 크기를 검증하고 전체 첨부를 최대 10,000개로 나눌 MiB 단위의 파트 크기를 계산한다.
    static long partBytes(Board board, long bytes) {
        long limit = board == Board.ADMIN ? R2_MAX : MEMBER_MAX;
        if (bytes < 1 || bytes > limit) {
            throw BoardException.invalid();
        }

        // R2 최대 크기도 10,000개 이하의 동일 크기 파트로 분할한다.
        long minBytes = (bytes + 9999) / 10000;
        return Math.max(32L * MIB, ((minBytes + MIB - 1) / MIB) * MIB);
    }

    // 지정 게시판·작성자에 연결된 만료 전 OPEN/READY 임시 업로드를 잠근다. 조건에 맞지 않으면 조회 오류다.
    private StoredUpload owned(Forum forum, long owner, UUID id) {
        return jdbc.query("""
                SELECT a.*, expires_at <= UTC_TIMESTAMP(6) AS expired FROM board_attachment a
                WHERE id = ? AND board = ? AND forum_id <=> ? AND owner_id = ?
                  AND state IN ('OPEN', 'READY') FOR UPDATE
                """, UPLOAD, id.toString(), forum.type().name(), forum.databaseId(), owner)
                .stream()
                .filter(upload -> !upload.expired())
                .findFirst()
                .orElseThrow(BoardException::missing);
    }

    // 기존 원격 객체가 업로드 요청의 바이트 길이와 같으면 true다. 없으면 false로 이어서 완료를 시도하고 길이 불일치는 거절한다.
    private boolean verifiedObject(StoredUpload upload) {
        Long bytes = storage.bytes(upload.id());
        if (bytes == null) {
            return false;
        }

        // 객체가 없는 경우와 존재하지만 업로드 계약이 다른 경우를 구분한다.
        if (bytes != upload.bytes()) {
            throw BoardException.invalid();
        }
        return true;
    }

    private void markReady(UUID id) {
        jdbc.update("""
                UPDATE board_attachment SET state = 'READY', expires_at = UTC_TIMESTAMP(6) + INTERVAL 1 DAY
                WHERE id = ?
                """, id.toString());
    }

    private static int partCount(StoredUpload upload) {
        return (int) ((upload.bytes() + upload.partBytes() - 1) / upload.partBytes());
    }

    private static long partLength(StoredUpload upload, int part) {
        long remaining = upload.bytes() - (part - 1L) * upload.partBytes();
        return Math.min(remaining, upload.partBytes());
    }

    private static boolean validPart(StoredUpload upload, Part part) {
        int number = part.partNumber();
        return number >= 1 && number <= partCount(upload) && part.size() == partLength(upload, number);
    }

    private record StoredUpload(UUID id, long bytes, long partBytes, String uploadId, String state, boolean expired) {
        boolean ready() {
            return "READY".equals(state);
        }
    }
}
