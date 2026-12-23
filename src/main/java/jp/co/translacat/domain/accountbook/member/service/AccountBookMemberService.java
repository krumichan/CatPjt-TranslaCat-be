package jp.co.translacat.domain.accountbook.member.service;

import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.member.dto.AccountBookMemberInviteRequestDto;
import jp.co.translacat.domain.accountbook.member.dto.AccountBookMemberResponseDto;
import jp.co.translacat.domain.accountbook.member.entity.AccountBookMember;
import jp.co.translacat.domain.accountbook.member.repository.AccountBookMemberRepository;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.service.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookMemberService {
    private final AccountBookAccessService accountBookAccessService;
    private final AccountBookMemberRepository accountBookMemberRepository;
    private final UserService userService;

    public List<AccountBookMemberResponseDto> getMembers(Long accountBookId, Long userId) {
        accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        return accountBookMemberRepository.findByAccountBook_IdAndDeletedFalseOrderByRoleAscIdAsc(accountBookId)
                .stream()
                .map(AccountBookMemberResponseDto::from)
                .toList();
    }

    /**
     * 가계부 소유자가 대상 공개 ID의 계정을 멤버로 직접 등록한다.
     * 기존 삭제 관계는 복원하고 활성 관계 또는 자기 자신에 대한 요청은 거절한다.
     */
    @Transactional
    public AccountBookMemberResponseDto inviteMember(
            Long accountBookId, AccountBookMemberInviteRequestDto request, Long ownerUserId) {
        AccountBook accountBook = accountBookAccessService.getOwnerAccountBook(accountBookId, ownerUserId);

        // 소유자 확인을 마친 뒤 공개 ID로 대상을 찾고 자기 자신에 대한 요청을 거절한다.
        User invitedUser = userService.findByPublicId(request.publicId());

        if (invitedUser == null) {
            throw new IllegalArgumentException("초대할 사용자를 찾을 수 없습니다.");
        }

        if (invitedUser.getId().equals(ownerUserId)) {
            throw new IllegalArgumentException("자기 자신은 초대할 수 없습니다.");
        }

        // 같은 사용자와 가계부의 기존 관계를 먼저 찾아 기존 행 복원과 신규 저장을 분리한다.
        Optional<AccountBookMember> existingMember =
                accountBookMemberRepository.findByAccountBook_IdAndUser_Id(accountBookId, invitedUser.getId());

        if (existingMember.isPresent()) {
            AccountBookMember member = existingMember.get();

            if (!member.isDeleted()) {
                throw new IllegalArgumentException("이미 가계부 멤버입니다.");
            }

            member.restoreAsMember();

            return AccountBookMemberResponseDto.from(member);
        }


        // 복원할 행이 없는 경우에만 새로운 멤버 행을 등록한다.
        AccountBookMember member = AccountBookMember.createMember(accountBook, invitedUser);

        return AccountBookMemberResponseDto.from(accountBookMemberRepository.save(member));
    }

    /**
     * 활성 멤버가 자신의 가계부 멤버십을 삭제하면 true를 반환한다.
     * 소유자는 이 경로로 나갈 수 없으며 조회 조건을 충족하는 멤버십이 없으면 예외가 발생한다.
     */
    @Transactional
    public boolean leaveAccountBook(Long accountBookId, Long userId) {
        AccountBookMember member =
                accountBookMemberRepository.findByAccountBook_IdAndUser_IdAndDeletedFalse(accountBookId, userId)
                        .filter(accountBookMember -> !accountBookMember.isOwner())
                        .orElseThrow(() -> new IllegalArgumentException("나갈 수 있는 멤버를 찾을 수 없습니다."));

        // 호출자의 활성 멤버십을 읽어 소유자가 아님을 확인한 뒤 탈퇴를 표시한다.
        member.delete();

        return true;
    }

    /**
     * 가계부 소유자가 삭제되지 않은 일반 멤버를 제외하고 true를 반환한다.
     * 소유자나 삭제된 관계를 대상으로 하면 멤버 조회 오류를 반환한다.
     */
    @Transactional
    public boolean removeMember(Long accountBookId, Long targetUserId, Long ownerUserId) {
        accountBookAccessService.getOwnerAccountBook(accountBookId, ownerUserId);

        // 삭제 대상을 찾기 전에 호출자 관리 권한을 확인하고 소유자나 이미 제거된 멤버를 필터링한다.
        AccountBookMember member =
                accountBookMemberRepository.findByAccountBook_IdAndUser_Id(accountBookId, targetUserId)
                        .filter(accountBookMember -> !accountBookMember.isOwner())
                        .filter(accountBookMember -> !accountBookMember.isDeleted())
                        .orElseThrow(() -> new IllegalArgumentException("멤버를 찾을 수 없습니다."));

        member.delete();

        return true;
    }
}