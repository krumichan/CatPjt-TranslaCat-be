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
    }

    record Frames(List<NovelRangeProofVerifier.Receipt> freeze, List<NovelRangeProofVerifier.Receipt> confirm,
                  String goCompletion) {}
}
