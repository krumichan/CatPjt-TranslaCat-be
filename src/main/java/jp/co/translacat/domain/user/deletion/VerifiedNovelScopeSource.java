package jp.co.translacat.domain.user.deletion;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.security.PublicKey;
import java.time.Clock;
import java.util.List;
import java.util.Map;

/** 소유자별 전송에서 받은 원문을 Core의 고정 권한과 현재 요청으로 검증한다. */
@Component
@ConditionalOnProperty(name = "novel.settlement.enabled", havingValue = "true")
final class VerifiedNovelScopeSource implements ScopedNovelEvidence {
    private final NovelSettlement settlement;
    private final ObjectProvider<Channel> channels;

    /** 별도 승인된 wire 경계는 다른 담당의 확정 후보가 설치됐을 때만 사용한다. */
    VerifiedNovelScopeSource(NovelSettlement settlement, ObjectProvider<Channel> channels) {
        this.settlement = settlement;
        this.channels = channels;
    }

    /** 준비 검사에서는 소유자의 자료를 호출하지 않고 하나의 고정 서명 검증 제공만 확인한다. */
    boolean hasChannel() {
        Channel channel = channels.getIfUnique();
        if (channel == null) {
            return false;
        }
        try {
            new NovelRangeProofVerifier(channel.rangeAuthorities(), channel.goCompletionAuthority(), Clock.systemUTC());
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    /** 신규 접수의 잠금 밖에서만 현재 소유자의 인증된 준비를 대조한다. 이 호출은 증명을 소비하지 않는다. */
    boolean readyForAdmission() {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            return false;
        }
        Channel channel = channels.getIfUnique();
        try {
            return channel != null && channel.readyForAdmission();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Core의 기존 상관 키에서 범위 토큰을 도출하고, 역할별 range 및 Go 완료를 각각 검증한다. */
    @Override
    public Result confirmed(NovelSettlement.Claim claim) {
        Channel channel = channels.getIfAvailable();
        if (channel == null) {
            return null;
        }
        String scope = settlement.rangeScope(claim);
        // 공개키는 응답과 함께 읽지 않는다. 설치에 승인해 고정한 공개키만 양쪽 단계에 재사용한다.
        var verifier = new NovelRangeProofVerifier(channel.rangeAuthorities(), channel.goCompletionAuthority(),
                Clock.systemUTC());
        Frames frames = channel.read(claim, scope);
        if (frames == null) {
            return null;
        }
        return verifier.verify(claim, scope, frames.freeze(), frames.confirm(), frames.goCompletion());
    }

    /** 운영자 인증·역할별 소유자 주소·HTTP 전달은 이 슬롯을 구현하는 승인된 전송이 관리한다. */
    interface Channel {
        /** 각 소유자가 자신의 전용 range 메시지에 사용하는 고정 공개키다. */
        Map<Owner, PublicKey> rangeAuthorities();

        /** Go가 실제 확정 헤더에 사용하는 별도 용도의 공개키다. */
        PublicKey goCompletionAuthority();

        /** 동일 요청의 동결과 확인을 실제 소유처에 한정해 조회하고 원래 헤더를 회수한다. */
        Frames read(NovelSettlement.Claim claim, String scope);

        /** 승인된 역할·세대의 현재 읽기 전용 준비 응답을 받은 실제 전송만 접수를 열 수 있다. */
        default boolean readyForAdmission() {
            return false;
        }
    }

    record Frames(List<NovelRangeProofVerifier.Receipt> freeze, List<NovelRangeProofVerifier.Receipt> confirm,
                  String goCompletion) {}
}
