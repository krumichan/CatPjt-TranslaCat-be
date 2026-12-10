package jp.co.translacat.domain.support.service;

import jp.co.translacat.domain.support.dto.*;
import jp.co.translacat.domain.support.entity.*;
import jp.co.translacat.domain.support.enums.*;
import jp.co.translacat.domain.support.exception.SupportException;
import jp.co.translacat.domain.support.repository.*;
import jp.co.translacat.domain.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SupportInquiryService {
    private final SupportInquiryRepository inquiryRepository;
    private final SupportReplyRepository replyRepository;
    private final SupportMessageRepository messageRepository;
    private final SupportAccessService accessService;
    private final SupportNotificationService notificationService;

    /** 관리자에게는 검색된 문의를, 일반 사용자에게는 본인 문의만 페이지로 반환한다. 읽지 않은 표시에는 호출자의 알림 상태를 사용한다. */
    public SupportPageResponseDto<InquiryResponseDto> list(
            Long actorId, InquiryStatus status, String search, int page, int size) {
        // 관리자 여부를 서버에서 판정하여 조회 조건에 소유권을 포함한다.
        User actor = accessService.user(actorId);
        Page<SupportInquiry> result = inquiryRepository.search(accessService.isAdmin(actor), actorId, status,
                accessService.searchPattern(search),
                accessService.page(page, size, Sort.by(Sort.Order.desc("updatedAt"), Sort.Order.desc("id"))));

        // 페이지를 확정한 다음 포함된 ID의 알림만 가져와 검색 범위와 읽음 표시 범위를 맞춘다.
        Set<Long> unreadIds = notificationService.unreadTargets(
                actorId, SupportTargetType.INQUIRY, result.map(SupportInquiry::getId).getContent());
        return SupportPageResponseDto.from(
                result, inquiry -> InquiryResponseDto.from(inquiry, List.of(), unreadIds.contains(inquiry.getId())));
    }

    /** 본인 또는 관리자가 문의 상세와 순서대로 등록된 답변을 조회한다. 조회한 문의 알림은 호출자의 것만 읽음으로 기록한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public InquiryResponseDto detail(Long actorId, Long inquiryId) {
        // 잠금 대기 전에 생긴 DB 스냅샷을 재사용하지 않고, 잠근 뒤 확인한 답변만 읽음 처리한다.
        User actor = accessService.user(actorId);
        SupportInquiry inquiry = accessibleInquiry(actor, inquiryId);
        List<ReplyResponseDto> replies = replies(inquiryId);

        // 문의 잠금 아래 답변 목록을 읽은 뒤 현재 보이는 알림을 읽음 처리한다.
        notificationService.markTargetRead(actorId, SupportTargetType.INQUIRY, inquiryId);
        return InquiryResponseDto.from(inquiry, replies, false);
    }

    /** 문의와 운영자 알림을 함께 저장한다. 연결하려는 개인 메시지가 있으면 실제 수신 계정만 연결할 수 있다. */
    @Transactional
    public InquiryResponseDto create(Long actorId, InquiryCreateRequestDto request) {
        // 개인 메시지를 연결할 때는 문의 작성자가 실제 수신자인지 확인한다.
        User actor = accessService.user(actorId);
        if (request.relatedMessageId() != null) {
            SupportMessage message = messageRepository.findLockedById(request.relatedMessageId())
                                             .orElseThrow(SupportException::notFound);
            if (!message.getRecipient().getId().equals(actorId)) {
                throw SupportException.notFound();
            }
        }

        // 연결 권한을 확인한 뒤 문의를 먼저 기록해 알림이 새 문의 ID를 참조할 수 있게 한다.
        SupportInquiry inquiry = inquiryRepository.saveAndFlush(SupportInquiry.create(actor, request.title().strip(),
                request.content().strip(), request.category(), request.relatedMessageId()));

        notificationService.notifyAdmins(actorId, inquiry.getId(), null, inquiry.getTitle());
        return InquiryResponseDto.from(inquiry, List.of(), false);
    }

    /** 권한이 있는 열린 문의에 답변을 저장하고 수신자 알림과 문의 상태를 같은 트랜잭션에서 변경한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public InquiryResponseDto reply(Long actorId, Long inquiryId, ReplyCreateRequestDto request) {
        // 문의 잠금으로 종료/재개와 답변 상태 변경을 직렬화한다.
        User actor = accessService.user(actorId);
        SupportInquiry inquiry = accessibleInquiry(actor, inquiryId);
        boolean admin = accessService.isAdmin(actor);

        // 다른 문의의 부모 답변을 걸러낸 뒤 현재 문의의 상태와 답변수를 갱신한다.
        SupportReply parent = resolveParent(inquiryId, request.parentId());
        inquiry.addReply(admin);

        SupportReply reply = replyRepository.saveAndFlush(
                SupportReply.create(inquiry, actor, admin, request.content().strip(), parent));

        // 답변 내용과 알림을 같은 트랜잭션에서 저장한다.
        if (admin) {
            notificationService.notifyUser(inquiry.getUser(), actorId, SupportNotificationType.SUPPORT_REPLY,
                    SupportTargetType.INQUIRY, inquiryId, reply.getId(), inquiry.getTitle());
        } else {
            notificationService.notifyAdmins(actorId, inquiryId, reply.getId(), inquiry.getTitle());
        }

        // 상대방 알림을 저장한 뒤 현재 작성자의 읽음만 처리한다.
        notificationService.markTargetRead(actorId, SupportTargetType.INQUIRY, inquiryId);
        return InquiryResponseDto.from(inquiry, replies(inquiryId), false);
    }

    /** 문의 작성자 또는 관리자가 문의를 닫거나 재개한다. 재개는 관리자에게 알리고 자기 문의 알림은 읽음으로 기록한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public InquiryResponseDto changeStatus(Long actorId, Long inquiryId, InquiryStatusRequestDto request) {
        // 종료는 작성자와 관리자 모두 가능하며 재개는 CLOSED 상태에서만 가능하다.
        User actor = accessService.user(actorId);
        SupportInquiry inquiry = accessibleInquiry(actor, inquiryId);
        inquiry.changeStatus(request.status());
        inquiryRepository.flush();

        // 상태 전환을 반영한 뒤 실제 재개 요청에만 운영자 알림을 추가한다.
        if (request.status() == InquiryStatus.WAITING) {
            notificationService.notifyAdmins(actorId, inquiryId, null, inquiry.getTitle());
        }

        notificationService.markTargetRead(actorId, SupportTargetType.INQUIRY, inquiryId);
        return InquiryResponseDto.from(inquiry, replies(inquiryId), false);
    }

    // 변경과 상세 조회의 순서를 직렬화할 문의 잠금을 잡은 뒤 작성자·관리자 권한을 확인한다. 접근할 수 없으면 조회 실패로 전달한다.
    private SupportInquiry accessibleInquiry(User actor, Long inquiryId) {
        SupportInquiry inquiry = inquiryRepository.findLockedById(inquiryId).orElseThrow(SupportException::notFound);
        accessService.requireOwnerOrAdmin(actor, inquiry.getUser().getId());
        return inquiry;
    }

    private SupportReply resolveParent(Long inquiryId, Long parentId) {
        if (parentId == null) {
            return null;
        }

        // 이미 저장된 같은 문의의 답변만 연결하여 다른 문의 참조와 순환을 막는다.
        return replyRepository.findByIdAndInquiry_Id(parentId, inquiryId)
                .orElseThrow(() -> SupportException.invalid("같은 문의의 답변을 선택해 주세요."));
    }

    private List<ReplyResponseDto> replies(Long inquiryId) {
        return replyRepository.findByInquiry_IdOrderByIdAsc(inquiryId).stream().map(ReplyResponseDto::from).toList();
    }
}
