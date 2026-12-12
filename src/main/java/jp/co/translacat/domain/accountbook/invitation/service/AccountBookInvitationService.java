package jp.co.translacat.domain.accountbook.invitation.service;

import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.invitation.dto.AccountBookInvitationCreateRequestDto;
import jp.co.translacat.domain.accountbook.invitation.dto.AccountBookInvitationResponseDto;
import jp.co.translacat.domain.accountbook.invitation.entity.AccountBookInvitation;
import jp.co.translacat.domain.accountbook.invitation.enums.AccountBookInvitationStatus;
import jp.co.translacat.domain.accountbook.invitation.repository.AccountBookInvitationRepository;
import jp.co.translacat.domain.accountbook.member.entity.AccountBookMember;
import jp.co.translacat.domain.accountbook.member.enums.AccountBookMemberRole;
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
public class AccountBookInvitationService {
    private final AccountBookAccessService accountBookAccessService;
    private final AccountBookInvitationRepository accountBookInvitationRepository;
    private final AccountBookMemberRepository accountBookMemberRepository;
    private final UserService userService;

    /**
     * 가계부 소유자가 공개 ID로 다른 계정을 MEMBER 역할에 초대하고 대기 상태를 반환한다.
     * 자기 자신의 계정·기존 멤버·이미 대기 중인 초대는 입력 오류로 처리한다.
     */
    @Transactional
    public AccountBookInvitationResponseDto createInvitation(
            Long accountBookId, AccountBookInvitationCreateRequestDto request, Long inviterUserId) {
        AccountBook accountBook = accountBookAccessService.getOwnerAccountBook(accountBookId, inviterUserId);

        // 소유자 권한 검사를 마친 뒤 실제 초대자와 공개 ID가 가리키는 계정을 확인한다.
        User inviter = userService.getById(inviterUserId);
        User invitee = userService.findByPublicId(request.publicId());

        if (invitee == null) {
            throw new IllegalArgumentException("초대할 사용자를 찾을 수 없습니다.");
        }

        if (invitee.getId().equals(inviterUserId)) {
            throw new IllegalArgumentException("자기 자신은 초대할 수 없습니다.");
        }

        // 멤버와 대기 초대는 서로 다른 제약이므로 두 조건을 모두 통과해야 새 초대를 기록한다.
        boolean alreadyMember = accountBookMemberRepository.existsByAccountBook_IdAndUser_IdAndDeletedFalse(
                accountBookId, invitee.getId());

        if (alreadyMember) {
            throw new IllegalArgumentException("이미 가계부 멤버입니다.");
        }

        boolean alreadyPending = accountBookInvitationRepository.existsByAccountBook_IdAndInvitee_IdAndStatus(
                accountBookId, invitee.getId(), AccountBookInvitationStatus.PENDING);

        if (alreadyPending) {
            throw new IllegalArgumentException("이미 대기 중인 초대가 있습니다.");
        }

        // 입력과 중복 상태를 확인한 뒤 아직 멤버 관계를 만들지 않고 대기 초대만 저장한다.
        AccountBookInvitation invitation =
                AccountBookInvitation.createPending(accountBook, inviter, invitee, AccountBookMemberRole.MEMBER);

        return AccountBookInvitationResponseDto.from(accountBookInvitationRepository.save(invitation));
    }

    /**
     * 가계부 소유자가 지정한 가계부에 있는 대기 초대를 취소하면 true를 반환한다.
     * 초대가 없거나 이미 처리됐다면 예외가 전달된다.
     */
    @Transactional
    public Boolean cancelInvitation(Long accountBookId, Long invitationId, Long ownerUserId) {
        accountBookAccessService.getOwnerAccountBook(accountBookId, ownerUserId);

        AccountBookInvitation invitation =
                accountBookInvitationRepository.findByIdAndAccountBook_Id(invitationId, accountBookId)
                        .orElseThrow(() -> new IllegalArgumentException("초대를 찾을 수 없습니다."));


        // 소유권과 초대의 가계부가 일치할 때만 대기 상태를 취소하도록 엔티티에 위임한다.
        invitation.cancel();

        return true;
    }

    public List<AccountBookInvitationResponseDto> getPendingInvitationsByAccountBook(
            Long accountBookId, Long ownerUserId) {
        accountBookAccessService.getOwnerAccountBook(accountBookId, ownerUserId);

        return accountBookInvitationRepository
                .findByAccountBook_IdAndStatusOrderByIdDesc(accountBookId, AccountBookInvitationStatus.PENDING)
                .stream()
                .map(AccountBookInvitationResponseDto::from)
                .toList();
    }

    public List<AccountBookInvitationResponseDto> getReceivedPendingInvitations(Long inviteeUserId) {
        return accountBookInvitationRepository
                .findByInvitee_IdAndStatusOrderByIdDesc(inviteeUserId, AccountBookInvitationStatus.PENDING)
                .stream()
                .map(AccountBookInvitationResponseDto::from)
                .toList();
    }

    /**
     * 초대받은 계정이 대기 중인 초대를 수락한다. 삭제 멤버 관계는 복원하고 없으면 새 멤버를 등록한다.
     * 원래 초대의 역할을 유지하며 멤버 반영과 초대 수락은 같은 트랜잭션에서 이루어진다.
     */
    @Transactional
    public AccountBookInvitationResponseDto acceptInvitation(Long invitationId, Long inviteeUserId) {
        AccountBookInvitation invitation =
                accountBookInvitationRepository
                        .findByIdAndInvitee_IdAndStatus(
                                invitationId, inviteeUserId, AccountBookInvitationStatus.PENDING)
                        .orElseThrow(() -> new IllegalArgumentException("수락 가능한 초대를 찾을 수 없습니다."));

        // 인증 계정의 대기 초대를 조회한 뒤 같은 가계부에 삭제된 멤버 행이 남아 있는지 확인한다.
        Optional<AccountBookMember> existingMember = accountBookMemberRepository.findByAccountBook_IdAndUser_Id(
                invitation.getAccountBook().getId(), inviteeUserId);

        if (existingMember.isPresent()) {
            AccountBookMember member = existingMember.get();

            if (!member.isDeleted()) {
                throw new IllegalArgumentException("이미 가계부 멤버입니다.");
            }

            member.restoreAsRole(invitation.getRole());
        } else {
            accountBookMemberRepository.save(AccountBookMember.createMember(
                    invitation.getAccountBook(), invitation.getInvitee(), invitation.getRole()));
        }

        // 동일 관계의 복원 또는 새 멤버 저장을 마친 후 초대를 수락으로 표시한다.
        invitation.accept();

        return AccountBookInvitationResponseDto.from(invitation);
    }

    /**
     * 초대받은 계정이 자신의 대기 초대를 거절하고 상태가 반영된 응답을 받는다.
     * 초대를 찾을 수 없거나 이미 처리됐다면 조회 오류를 전달한다.
     */
    @Transactional
    public AccountBookInvitationResponseDto rejectInvitation(Long invitationId, Long inviteeUserId) {
        AccountBookInvitation invitation =
                accountBookInvitationRepository
                        .findByIdAndInvitee_IdAndStatus(
                                invitationId, inviteeUserId, AccountBookInvitationStatus.PENDING)
                        .orElseThrow(() -> new IllegalArgumentException("거절 가능한 초대를 찾을 수 없습니다."));

        // 해당 초대의 수신자와 대기 상태를 확인한 후에만 거절 상태를 기록한다.
        invitation.reject();

        return AccountBookInvitationResponseDto.from(invitation);
    }
}