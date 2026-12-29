-- Core가 PII 없이 기존 접수 지문으로 현재 탈퇴 원장을 한 행만 찾는다.
-- 기존 지문 중복은 설치 전에 대조한다. 중복을 삭제하거나 새 지문 발급으로 덮지 않는다.
CREATE UNIQUE INDEX ux_account_deletion_novel_acceptance
    ON account_deletion_operation (novel_acceptance);
