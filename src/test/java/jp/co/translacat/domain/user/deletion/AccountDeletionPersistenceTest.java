package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jp.co.translacat.domain.user.auth.AuthAttemptLimiter;
import jp.co.translacat.domain.user.auth.AuthException;
import jp.co.translacat.domain.user.auth.account.GoogleIdentityVerifier;
import jp.co.translacat.domain.user.auth.session.*;
import jp.co.translacat.domain.user.entity.*;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.enums.SocialType;
import jp.co.translacat.domain.user.repository.*;
import jp.co.translacat.global.security.JWTService;
import jp.co.translacat.global.security.UserPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.*;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringJUnitConfig(AccountDeletionPersistenceTest.Config.class)
class AccountDeletionPersistenceTest {
    @Autowired UserRepository users;
    @Autowired AuthSessionRepository sessions;
    @Autowired AccountDeletionStore store;
    @Autowired AccountDeletionService service;
    @Autowired AccountDeletionReauthentication reauth;
    @Autowired AccountDeletionWorker worker;
    @Autowired AccountDeletionProperties properties;
    @Autowired AccountDeletionRemoteClients remote;
    @Autowired AccountDeletionPersonalData personal;
    @Autowired GoogleIdentityVerifier google;
    @Autowired PasswordEncoder passwords;
    @Autowired JdbcTemplate jdbc;
    @Autowired JWTService jwt;
    @Autowired PlatformTransactionManager manager;

    // 삭제 SQL을 격리 H2에서 사용할 수 있게 준비하고 기존 행과 원격 서비스 모의를 초기화한다.
    @BeforeEach
    void prepare() throws Exception {
        // 준비: 운영 설정을 읽지 않는 H2에 신규 migration만 실행한다.
        String sql = Files.readString(Path.of("scripts/sql/20261023_account_deletion.sql"))
                             .replaceAll("(?m)^\\s*INDEX .*\\n", "")
                             .replaceAll(",\\s*\\)", ")")
                             .replace("ENGINE=InnoDB", "");
        for (String statement : sql.replaceAll("(?m)^--.*$", "").split(";"))
            if (!statement.isBlank())
                jdbc.execute(statement);
        jdbc.execute("create table if not exists push_registry_lock(id int primary key)");
        jdbc.execute(
                "create table if not exists push_installation(installation_id varchar(36) primary key,user_id bigint)");

        // 정리할 객체와 단계를 먼저 지우고 작업·증명·사용자를 제거해 다음 사례에 참조가 남지 않게 한다.
        jdbc.update("delete from account_deletion_object");
        jdbc.update("delete from account_deletion_step");
        jdbc.update("delete from account_deletion_operation");
        jdbc.update("delete from account_deletion_proof");
        jdbc.update("delete from push_installation");
        sessions.deleteAllInBatch();
        users.deleteAllInBatch();
        jdbc.update("delete from push_registry_lock");
        jdbc.update("insert into push_registry_lock(id) values(1)");
        reset(remote, personal, google);
        properties.setEnabled(true);
        properties.setWorkerEnabled(true);
    }

    // 접수가 계정 식별 정보를 익명화하고 신·구 세션과 푸시 등록을 함께 폐기하며 상태 응답에 민감값을 담지 않는지 검증한다.
    @Test
    void acceptanceAnonymizesAccountAndRevokesEverySessionAndPushAtomically() throws Exception {
        // 준비
        User user = user(false);
        String sid = session(user);
        session(user);
        String legacyAccess = jwt.generateAccessToken(user.getId(), user.getEmail());
        String access = jwt.generateAccessToken(user.getId(), user.getEmail(), sid);
        jdbc.update("insert into push_installation values(?,?)", UUID.randomUUID().toString(), user.getId());
        var proof = reauth.password(user.getId(), sid, "current-password");
        var request = request(user, proof.reauthenticationToken());

        // 실행
        var accepted = service.request(user.getId(), sid, request);

        // 검증: 원문 receipt와 증명은 DB에 없고, 구형 access도 상태 검사를 우회하지 못한다.
        User deleted = users.findById(user.getId()).orElseThrow();
        assertThat(accepted.status()).isEqualTo("PENDING");
        assertThat(deleted.isActiveAccount()).isFalse();
        assertThat(deleted.getEmail()).endsWith("@deleted.invalid");
        assertThat(deleted.getPassword()).isNull();
        assertThat(deleted.getUsername()).isEqualTo("탈퇴한 사용자");
        assertThat(deleted.getPublicId()).isNotEqualTo(user.getPublicId());
        assertThat(sessions.count()).isZero();
        assertThat(jdbc.queryForObject("select count(*) from push_installation", Integer.class)).isZero();
        assertThat(store.operation(request.operationId(), false).orElseThrow().receiptHash())
                .isEqualTo(DeletionTokens.hash(request.receiptSecret()));
        assertThatThrownBy(() -> jwt.getAccessId(access)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> jwt.getAccessId(legacyAccess)).isInstanceOf(RuntimeException.class);

        // 사용할 수 없게 된 토큰을 확인한 뒤 별도 영수증 상태 응답이 개인정보 없이 남는지 검사한다.
        assertThat(new ObjectMapper().findAndRegisterModules().writeValueAsString(service.status(
                           new AccountDeletionService.StatusRequest(request.operationId(), request.receiptSecret()),
                           "peer")))
                .doesNotContain("userId", "email", "receiptSecret", "auditIdentity");
    }

    // 필수 삭제 단계 저장이 실패하면 접수·증명 소비·계정 차단과 세션 변경이 적용되지 않는지 검증한다.
    @Test
    void failedPersistenceRollsBackProofAccountAndSessionsTogether() {
        // 준비: operation 저장 단계의 실제 제약 실패를 유발한다.
        User user = user(false);
        String sid = session(user);
        var proof = reauth.password(user.getId(), sid, "current-password");
        var request = request(user, proof.reauthenticationToken());
        jdbc.execute("alter table account_deletion_step add constraint reject_step check (step <> 'CHAT')");
        try {
            // 실행
            assertThatThrownBy(() -> service.request(user.getId(), sid, request)).isInstanceOf(RuntimeException.class);

            // 검증
            assertThat(users.findById(user.getId()).orElseThrow().isActiveAccount()).isTrue();
            assertThat(sessions.count()).isEqualTo(1);
            assertThat(store.proof(proof.reauthenticationToken(), false).orElseThrow().consumedAt()).isNull();
            assertThat(store.operation(request.operationId(), false)).isEmpty();
        } finally {
            jdbc.execute("alter table account_deletion_step drop constraint reject_step");
        }
    }

    // 예상하는 공개 계정이나 현재 세션이 발급 때와 다를 때 접수가 증명을 소비하지 않는지 검증한다.
    @Test
    void mismatchedBrowserAccountAndForeignSessionCannotConsumeProof() {
        // 준비
        User user = user(false);
        String sid = session(user);
        var proof = reauth.password(user.getId(), sid, "current-password");
        var original = request(user, proof.reauthenticationToken());
        var wrong = new AccountDeletionService.Request(original.operationId(), original.receiptSecret(),
                original.reauthenticationToken(), "DELETE_ACCOUNT", "TCAT-OTHER");

        // 실행
        assertThatThrownBy(() -> service.request(user.getId(), sid, wrong)).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.request(user.getId(), session(user), original))
                .isInstanceOf(AuthException.class);

        // 검증
        assertThat(users.findById(user.getId()).orElseThrow().isActiveAccount()).isTrue();
        assertThat(store.proof(proof.reauthenticationToken(), false).orElseThrow().consumedAt()).isNull();
    }

    // 만료 또는 목적이 틀린 증명을 사용할 때 계정과 증명의 소비 상태가 남는지 검증한다.
    @Test
    void expiredAndWrongPurposeProofsAreRejectedWithoutMutation() {
        // 준비
        User user = user(false);
        String sid = session(user);
        String proof = reauth.password(user.getId(), sid, "current-password").reauthenticationToken();
        jdbc.update("update account_deletion_proof set expires_at=?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(1)));

        // 실행
        assertThatThrownBy(() -> service.request(user.getId(), sid, request(user, proof)))
                .isInstanceOf(AuthException.class);

        // 만료 조건은 해제하고 목적만 바꾼 상태로 다시 요청해 각 입력 검사를 독립적으로 확인한다.
        jdbc.update("update account_deletion_proof set expires_at=?,kind='ADD_PASSWORD'",
                java.sql.Timestamp.from(Instant.now().plusSeconds(300)));
        assertThatThrownBy(() -> service.request(user.getId(), sid, request(user, proof)))
                .isInstanceOf(AuthException.class);

        // 검증
        assertThat(users.findById(user.getId()).orElseThrow().isActiveAccount()).isTrue();
        assertThat(store.proof(proof, false).orElseThrow().consumedAt()).isNull();
    }

    // 고정 nonce·세션의 응답에서 다른 subject는 거부하고 연결된 subject의 결과로 일회성 삭제 증명을 발급하는지 검증한다.
    @Test
    void googleDeletionReauthenticationRequiresSameSubjectNonceAndSessionAndIsSingleUse() {
        // 준비: 비밀번호와 Google이 둘 다 있는 계정도 삭제 전용 재인증이 가능하다.
        User user = user(true);
        String sid = session(user);
        var start = reauth.startGoogle(user.getId(), sid);
        when(google.verify("wrong"))
                .thenReturn(new GoogleIdentityVerifier.Identity("different", user.getEmail(), "Other", start.nonce()));
        when(google.verify("correct"))
                .thenReturn(new GoogleIdentityVerifier.Identity(
                        "same-subject", user.getEmail(), "Original", start.nonce()));

        // 실행
        assertThatThrownBy(() -> reauth.completeGoogle(user.getId(), sid, start.intentToken(), "wrong"))
                .isInstanceOf(AuthException.class);
        var proof = reauth.completeGoogle(user.getId(), sid, start.intentToken(), "correct");

        // 검증
        assertThat(store.proof(proof.reauthenticationToken(), false).orElseThrow().kind()).isEqualTo("DELETE_ACCOUNT");
        assertThatThrownBy(() -> reauth.completeGoogle(user.getId(), sid, start.intentToken(), "correct"))
                .isInstanceOf(AuthException.class);
        assertThat(users.findById(user.getId()).orElseThrow().isActiveAccount()).isTrue();
    }

    // 기능이 꺼졌거나 필수 서비스가 준비되지 않았으면 활성 계정과 접수 저장소가 변하지 않는지 검증한다.
    @Test
    void disabledOrUnreadyDownstreamDoesNotStartDeletion() {
        // 준비
        User user = user(false);
        String sid = session(user);
        var request = request(user, reauth.password(user.getId(), sid, "current-password").reauthenticationToken());
        properties.setEnabled(false);

        // 실행
        assertThatThrownBy(() -> service.request(user.getId(), sid, request)).isInstanceOf(AuthException.class);
        verifyNoInteractions(remote);
        properties.setEnabled(true);
        doThrow(new AuthException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "UNREADY", "unready"))
                .when(remote)
                .requireReady(user.getId());
        assertThatThrownBy(() -> service.request(user.getId(), sid, request)).isInstanceOf(AuthException.class);

        // 검증
        assertThat(users.findById(user.getId()).orElseThrow().isActiveAccount()).isTrue();
        assertThat(store.operation(request.operationId(), false)).isEmpty();
    }

    // 하나의 필수 단계가 진행 중이면 작업을 대기 상태에 두고 재시도 때 이미 완료한 단계를 반복하지 않는지 검증한다.
    @Test
    void workerRetriesOnlyPendingStagesAndNeverCompletesBeforeEveryRequiredCleanup() {
        // 준비
        User user = user(false);
        String sid = session(user);
        var request = request(user, reauth.password(user.getId(), sid, "current-password").reauthenticationToken());
        service.request(user.getId(), sid, request);
        when(remote.delete(eq("CHAT"), any())).thenReturn(true);
        when(remote.delete(eq("LL"), any())).thenReturn(false, true);
        when(personal.clean(any())).thenReturn(true);
        when(personal.cleanObjects(any())).thenReturn(true);

        // 실행: 한 단계 PENDING은 요청 전체를 완료시키지 않는다.
        worker.process(request.operationId());
        assertThat(store.operation(request.operationId(), false).orElseThrow().status()).isEqualTo("PENDING");

        // 첫 실행이 진행 중인 상태를 확인한 뒤 DB의 다음 시도 시간을 당겨 실제 대기 없이 재시도한다.
        jdbc.update("update account_deletion_step set next_attempt_at=?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(1)));
        worker.process(request.operationId());

        // 검증: 성공한 CHAT은 재전송하지 않고 작업 이메일을 완료 후 제거한다.
        var complete = store.operation(request.operationId(), false).orElseThrow();
        assertThat(complete.status()).isEqualTo("COMPLETED");
        assertThat(complete.auditIdentity()).isNull();
        assertThat(complete.receiptExpiresAtUtc()).isAfter(complete.completedAtUtc().plusSeconds(6 * 86400));
        verify(remote, times(1)).delete(eq("CHAT"), any());
        verify(remote, times(2)).delete(eq("LL"), any());
    }

    // 영수증 불일치·만료가 상태를 숨기고 만료 정리는 접수 기록을 유지한 채 영수증 해시만 제거하는지 검증한다.
    @Test
    void wrongReceiptCannotRevealStatusAndExpiredHashIsRemovedWithoutRecreatingOperation() {
        // 준비
        User user = user(false);
        String sid = session(user);
        var request = request(user, reauth.password(user.getId(), sid, "current-password").reauthenticationToken());
        service.request(user.getId(), sid, request);

        // 실행
        assertThatThrownBy(()
                                   -> service.status(new AccountDeletionService.StatusRequest(
                                                             request.operationId(), DeletionTokens.issue()),
                                           "peer"))
                .isInstanceOf(AuthException.class);
        jdbc.update("update account_deletion_operation set receipt_expires_at=?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(1)));
        store.expireReceipts(Instant.now());

        // 검증
        assertThat(store.operation(request.operationId(), false).orElseThrow().receiptHash()).isNull();
        assertThatThrownBy(()
                                   -> service.status(new AccountDeletionService.StatusRequest(
                                                             request.operationId(), request.receiptSecret()),
                                           "peer"))
                .isInstanceOf(AuthException.class);
    }

    // 첫 리스가 만료된 뒤 그 worker가 보낸 완료보다 현재 리스가 보낸 완료만 유효한지 검증한다.
    @Test
    void leaseRejectsAStaleWorkerResult() {
        // 준비
        User user = user(false);
        String operation = UUID.randomUUID().toString();
        new TransactionTemplate(manager).executeWithoutResult(status
                -> store.create(operation, user.getId(), DeletionTokens.issue(), user.getEmail(), Instant.now()));

        // 재접수를 생성한 뒤 첫 리스를 확보하고 만료를 재현해 두 번째 리스가 같은 단계를 가져가게 한다.
        assertThat(store.claim(operation, "CHAT", "first", Instant.now())).isTrue();
        jdbc.update("update account_deletion_step set next_attempt_at=?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(1)));
        assertThat(store.claim(operation, "CHAT", "second", Instant.now())).isTrue();

        // 실행
        store.finish(operation, "CHAT", "first", true, Instant.now());

        // 검증
        assertThat(store.remaining(operation)).contains("CHAT");
        store.finish(operation, "CHAT", "second", true, Instant.now());
        assertThat(store.remaining(operation)).doesNotContain("CHAT");
    }

    // 독립 ID와 시험 비밀번호로 사용자를 저장하고 선택한 사례에서는 기존 Google subject도 연결한다.
    private User user(boolean linked) {
        String seed = UUID.randomUUID().toString().substring(0, 8);
        User user = User.createLocalUser(
                seed + "@example.com", passwords.encode("current-password"), "Original", Role.USER, "TCAT-" + seed);
        if (linked)
            user.linkGoogle("same-subject");
        return users.saveAndFlush(user);
    }

    // 사용자가 신청할 때 사용할 활성 세션 행을 저장하고 UID에 연결한 새 sid를 반환한다.
    private String session(User user) {
        String sid = UUID.randomUUID().toString();
        sessions.saveAndFlush(
                AuthSession.create(sid, user.getId(), "a".repeat(64), Instant.now(), Instant.now().plusSeconds(3600)));
        return sid;
    }

    private AccountDeletionService.Request request(User user, String proof) {
        return new AccountDeletionService.Request(
                UUID.randomUUID().toString(), DeletionTokens.issue(), proof, "DELETE_ACCOUNT", user.getPublicId());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @EnableJpaRepositories(basePackageClasses = {UserRepository.class, AuthSessionRepository.class},
            excludeFilters =
                    @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = RecentViewRepository.class))
    @Import({AccountDeletionStore.class, AccountDeletionService.class, AccountDeletionReauthentication.class,
            AccountDeletionWorker.class})
    static class Config {
        @Bean
        DataSource dataSource() {
            return new DriverManagerDataSource(
                    "jdbc:h2:mem:account_deletion;MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1", "sa", "");
        }
        // 테스트 H2에 삭제 접수와 세션 차단에 필요한 사용자·인증 엔티티를 등록한다.
        @Bean
        LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource source) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(source);
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setManagedTypes(PersistenceManagedTypes.of(User.class.getName(), AuthSession.class.getName(),
                    RefreshToken.class.getName(), UserAllowed.class.getName()));
            factory.setJpaPropertyMap(
                    Map.of("hibernate.hbm2ddl.auto", "create-drop", "hibernate.physical_naming_strategy",
                            "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
            return factory;
        }
        @Bean
        PlatformTransactionManager transactionManager(EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }
        @Bean
        JdbcTemplate jdbc(DataSource source) {
            return new JdbcTemplate(source);
        }
        @Bean
        PasswordEncoder passwords() {
            return new BCryptPasswordEncoder(4);
        }
        @Bean
        GoogleIdentityVerifier google() {
            return mock(GoogleIdentityVerifier.class);
        }
        @Bean
        AccountDeletionRemoteClients remote() {
            return mock(AccountDeletionRemoteClients.class);
        }
        @Bean
        AccountDeletionPersonalData personal() {
            return mock(AccountDeletionPersonalData.class);
        }
        @Bean
        AccountDeletionProperties properties() {
            return new AccountDeletionProperties();
        }
        @Bean
        AuthAttemptLimiter attempts() {
            return new AuthAttemptLimiter();
        }
        @Bean
        JWTService jwt(AuthSessionRepository sessions, UserRepository users) {
            return new JWTService(
                    "YWNjb3VudC1kZWxldGlvbi1zeW50aGV0aWMta2V5LTIwMjYtMTA=", 300000, 604800000, sessions, users);
        }
    }
}
