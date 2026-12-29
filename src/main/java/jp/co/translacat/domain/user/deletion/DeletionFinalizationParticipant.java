package jp.co.translacat.domain.user.deletion;

import java.time.Instant;
import java.util.List;

/** 접수할 때 선택된 모듈이 기존 삭제 계약의 등록, 자체 임대, 완료 증명을 담당한다. */
interface DeletionFinalizationParticipant {
    /** 다른 모듈과 겹치지 않는 버전이 고정된 식별자다. */
    String id();

    /** Core 접수 거래에서 자기 단계를 고정한다. 이 설치에 등록할 의무가 없으면 null을 돌려준다. */
    Registration register(String operation, Instant now);

    /** Core가 잠근 작업에서 당시 등록과 현재 세대가 일치하는지 로컬 원장으로 확인한다. */
    boolean matches(String operation, Registration registered);

    /** 일반 선행 단계 직전에만 동작한다. 이미 등록한 모듈에만 호출되고 외부 처리는 잠금 밖이다. */
    default boolean beforeOrdinary(AccountDeletionStore.Operation operation, String step) {
        return true;
    }

    /** 공용 임대 거래에서 도메인 전용 challenge를 결속하고 외부 호출 준비값을 반환한다. */
    PendingProof claim(AccountDeletionStore.Operation operation, Registration registered, Lease lease);

    record Registration(String module, String generation, List<String> steps) {
        public Registration {
            steps = List.copyOf(steps);
        }
    }

    record Lease(String token, Instant deadline) {}

    interface PendingProof {
        /** 외부 효과와 영수증을 확인한다. 불확실하면 null, 늦은 응답은 조정자가 폐기한다. */
        PreparedProof inspect();
    }

    interface PreparedProof {
        /** 이 영수증의 도메인별 마감 시각이다. */
        Instant deadline();

        /** 같은 로컬 권한과 외부 효과의 식별자를 가진 지금의 증명인지 검사한다. */
        boolean stillValid();

        /** 별도 로컬 객체 정리 뒤에도 외부 효과가 현재인지 다시 확인한다. DB 잠금 밖에서 호출한다. */
        default PreparedProof refresh() {
            return this;
        }

        /** Core 완료 거래에서 자신의 증거만 소비하고 비개인 지문을 반환한다. */
        String consume();

        /** 외부 소비 승인에 필요한 검증된 결속이다. 직접 확인하는 모듈은 null을 반환한다. */
        default NovelConsumeWire.Binding externalBinding(String registry) {
            return null;
        }
    }
}
