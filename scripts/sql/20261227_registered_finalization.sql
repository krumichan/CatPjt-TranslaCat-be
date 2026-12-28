-- 새 형식의 고정 등록과 영수증을 구 완료 원장에 추가한다. 과거 작업의 NULL은 그대로 둔다.
ALTER TABLE account_deletion_operation
    ADD COLUMN finalization_version TINYINT NULL,
    ADD COLUMN finalization_plan TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL,
    ADD COLUMN finalization_plan_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN finalization_evidence TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL,
    ADD CONSTRAINT chk_core_registry_version CHECK (
        (finalization_version IS NULL AND finalization_plan IS NULL
            AND finalization_plan_digest IS NULL AND finalization_evidence IS NULL)
        OR (finalization_version IS NOT NULL AND finalization_version=2
            AND finalization_plan IS NOT NULL AND finalization_plan_digest IS NOT NULL)
    );
