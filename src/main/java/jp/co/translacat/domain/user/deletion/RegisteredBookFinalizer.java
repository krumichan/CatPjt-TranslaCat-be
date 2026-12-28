package jp.co.translacat.domain.user.deletion;

import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/** 구 가계부의 동일 작업·예약·실효 ACK만 확인한다. */
@Component
final class RegisteredBookFinalizer implements DeletionFinalizationParticipant {
    private static final String STEP = "SRC:ACCOUNTBOOK";
    private final CoreBookArchiveOwnership ownership;
    private final AccountDeletionPersonalData personal;

    /** 기존 가계부 등록과 소유자 정리기를 사용한다. */
    RegisteredBookFinalizer(CoreBookArchiveOwnership ownership, AccountDeletionPersonalData personal) {
        this.ownership = ownership;
        this.personal = personal;
    }

    /** 현재 가계부 완료 계약의 독립 식별자다. */
    @Override
    public String id() {
        return "book-v1";
    }

    /** 현재 Book 원장에 보호된 소유 세대를 같은 작업에 등록한다. */
    @Override
    public Registration register(String operation, Instant now) {
        ownership.register(operation);
        String generation = ownership.registeredFinalizerGeneration(operation);
        return generation == null ? null : new Registration(id(), generation, List.of(STEP));
    }

    /** 같은 Book 원장·세대와 단계만 소유할 수 있다. */
    @Override
    public boolean matches(String operation, Registration registered) {
        if (!id().equals(registered.module()) || !List.of(STEP).equals(registered.steps())) {
            return false;
        }
        // 이미 등록된 소유자가 유실됐으면 빈 등록으로 해석하지 않는다.
        try {
            return registered.generation().equals(ownership.registeredFinalizerGeneration(operation));
        } catch (IllegalStateException | DataAccessException unavailable) {
            return false;
        }
    }

    /** V6의 일반 탈퇴 단계는 기존 복제 비교 예약을 먼저 확인한다. */
    @Override
    public boolean beforeOrdinary(AccountDeletionStore.Operation operation, String step) {
        return !"ACCOUNTBOOK".equals(step) || ownership.prepareReplicaClose(operation);
    }

    /** 등록된 소유자가 확인한 효과를 같은 작업의 임대에서 준비한다. */
    @Override
    public PendingProof claim(AccountDeletionStore.Operation operation, Registration registered, Lease lease) {
        return () -> personal.cleanOwner(STEP, operation) ? inspect(operation, registered, lease) : null;
    }

    // 외부 ACK 이후에는 로컬 예약을 다시 조회할 수 있도록 소유권 자료를 붙인다.
    private PreparedProof inspect(AccountDeletionStore.Operation operation, Registration registered, Lease lease) {
        if ("legacy".equals(registered.generation())) {
            String evidence = DeletionTokens.hash(operation.operationId() + "/" + operation.userId() + "/"
                    + operation.requestedAtUtc() + "/legacy");
            return new BookProof(operation, registered, lease, null, evidence);
        }
        var proof = ownership.inspectJointCompletion(operation);
        return proof == null ? null : new BookProof(operation, registered, lease, proof, proof.evidence());
    }

    private final class BookProof implements PreparedProof {
        private final AccountDeletionStore.Operation operation;
        private final Registration registered;
        private final Lease lease;
        private final CoreBookArchiveOwnership.JointProof archive;
        private final String evidence;

        private BookProof(AccountDeletionStore.Operation operation, Registration registered, Lease lease,
                CoreBookArchiveOwnership.JointProof archive, String evidence) {
            this.operation = operation;
            this.registered = registered;
            this.lease = lease;
            this.archive = archive;
            this.evidence = evidence;
        }

        /** Archive ACK의 확인 시각과 Core 임대 중 더 이른 기한을 적용한다. */
        @Override
        public Instant deadline() {
            return archive != null && archive.deadline().isBefore(lease.deadline())
                    ? archive.deadline() : lease.deadline();
        }

        /** 같은 예약과 Book 소유 세대만 현재 Core 완료 거래에 사용할 수 있다. */
        @Override
        public boolean stillValid() {
            return matches(operation.operationId(), registered)
                    && (archive == null || ownership.matchesJointCompletion(operation, archive));
        }

        /** 최초 검사와 동일한 장부 사건만 객체 검사 뒤 재확인한다. */
        @Override
        public PreparedProof refresh() {
            var refreshed = (BookProof) inspect(operation, registered, lease);
            return refreshed != null && evidence.equals(refreshed.evidence) ? refreshed : null;
        }

        /** 장부 증명의 비개인 식별자를 공용 영수증에 결합한다. */
        @Override
        public String consume() {
            return stillValid() ? evidence : null;
        }
    }
}
