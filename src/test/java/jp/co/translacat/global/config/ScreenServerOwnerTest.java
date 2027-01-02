package jp.co.translacat.global.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** CPU 소유권은 실제 세대의 승인 파일을 호출 시점에 판독한다. */
class ScreenServerOwnerTest {
    // 누락, 획득, 이전 및 판독 불능을 순서대로 검증한다.
    @Test
    void onlyManagedOwnerCanServe(@TempDir Path directory) throws IOException {
        Path file = directory.resolve("owner");
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("activity", new RuntimeActivity(file, "screen_01"));
        var owner = new ScreenServerOwner(new MockEnvironment(), beans.getBeanProvider(RuntimeActivity.class));

        assertThat(owner.allowed()).isFalse();
        Files.writeString(file, "screen_01");
        assertThat(owner.allowed()).isTrue();
        Files.writeString(file, "screen_02");
        assertThat(owner.allowed()).isFalse();
        Files.writeString(file, "bad data");

        assertThat(owner.allowed()).isFalse();
    }
}
