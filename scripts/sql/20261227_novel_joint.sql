-- #102 위 별도 승인 전용. 설정 없는 기존 경로는 이 열의 존재를 요구하지 않는다.
ALTER TABLE account_deletion_operation
    ADD COLUMN novel_acceptance CHAR(64) NULL;
ALTER TABLE account_deletion_operation
    ADD COLUMN novel_authority CHAR(64) NULL;
ALTER TABLE account_deletion_operation
    ADD COLUMN novel_lease BIGINT NOT NULL DEFAULT 0;
ALTER TABLE account_deletion_operation
    ADD COLUMN novel_nonce CHAR(64) NULL;
ALTER TABLE account_deletion_operation
    ADD COLUMN novel_evidence CHAR(64) NULL;
ALTER TABLE account_deletion_operation
    ADD COLUMN novel_manifest CHAR(64) NULL;
