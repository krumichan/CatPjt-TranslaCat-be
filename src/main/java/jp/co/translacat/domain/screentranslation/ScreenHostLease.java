package jp.co.translacat.domain.screentranslation;

import jp.co.translacat.global.config.ScreenServerOwner;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** 같은 호스트의 세대들이 공유하는 파일을 잠근다. 호출은 모델 런타임의 단일 잠금 안에서만 한다. */
@Component
@ConditionalOnProperty(prefix = "translacat.screen-server", name = "enabled", havingValue = "true")
class ScreenHostLease {
    private final ScreenServerOwner owner;
    private final Path file;
    private FileLock lock;

    // 자식 프로세스가 없는 동안에는 파일을 열지 않는다.
    ScreenHostLease(ScreenServerOwner owner, @Value("${translacat.screen-server.lock-file}") String file) {
        this.owner = owner;
        this.file = Path.of(file);
        if (!this.file.isAbsolute()) {
            throw new IllegalArgumentException("Absolute screen lock file required");
        }
    }

    // 이미 실행 중인 작업은 끝까지 처리한 뒤 소유권 회수를 확인한다.
    boolean eligible() {
        return owner.allowed() && (lock == null || lock.isValid());
    }

    // 잠금 파일은 삭제하지 않는다. 서로 다른 세대가 다른 파일을 잠그는 일을 방지한다.
    void acquire() {
        if (!eligible()) {
            throw ScreenProblem.unavailable();
        }
        if (lock != null) {
            return;
        }

        try {
            var channel = FileChannel.open(file, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            try {
                lock = channel.tryLock();
                if (lock == null) {
                    throw ScreenProblem.unavailable();
                }
            } finally {
                if (lock == null) {
                    channel.close();
                }
            }
        } catch (IOException | OverlappingFileLockException failure) {
            throw ScreenProblem.unavailable();
        }
    }

    // 엔진의 종료가 확인된 뒤에만 새 세대에 잠금을 넘긴다.
    void release() {
        if (lock == null) {
            return;
        }
        try {
            lock.channel().close();
            lock = null;
        } catch (IOException failure) {
            throw ScreenProblem.unavailable();
        }
    }
}
