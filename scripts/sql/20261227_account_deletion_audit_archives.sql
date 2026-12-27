-- Core の既存 account_deletion_operation と同じカタログで適用する。個人値は追加しない。
-- 旧 65 表がまだすべて Core に存在する時点で登録し、既定の LOCAL 相当（generation NULL）を固定する。
-- 二表が存在しないことを事前確認する。既存定義を自動採用せず、部分適用は照合後に復旧する。
CREATE TABLE account_deletion_audit_archive_binding (
    domain VARCHAR(12) NOT NULL PRIMARY KEY,
    generation VARCHAR(40) NULL,
    CONSTRAINT chk_audit_archive_domain CHECK (
        (domain='chataudit' AND CHAR_LENGTH(domain)=9
            AND (generation IS NULL OR (generation='chataudit-20261227-v1' AND CHAR_LENGTH(generation)=21)))
        OR (domain='llaudit' AND CHAR_LENGTH(domain)=7
            AND (generation IS NULL OR (generation='llaudit-20261227-v1' AND CHAR_LENGTH(generation)=19)))
    )
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

-- 同じ Core 受付で作業・世代を保存する。処理境界の時刻だけを最初の有効な lease で設定する。
CREATE TABLE account_deletion_audit_archive_task (
    operation_id VARCHAR(36) NOT NULL,
    step VARCHAR(24) NOT NULL,
    generation VARCHAR(40) NOT NULL,
    audit_cutoff_at DATETIME(6) NULL,
    PRIMARY KEY (operation_id,step),
    CONSTRAINT fk_audit_archive_task_operation
        FOREIGN KEY (operation_id) REFERENCES account_deletion_operation (operation_id),
    CONSTRAINT chk_audit_archive_task_step CHECK (
        (step='SRC:ARCHIVE_CHATAUDIT' AND CHAR_LENGTH(step)=21
            AND generation='chataudit-20261227-v1' AND CHAR_LENGTH(generation)=21)
        OR (step='SRC:ARCHIVE_LLAUDIT' AND CHAR_LENGTH(step)=19
            AND generation='llaudit-20261227-v1' AND CHAR_LENGTH(generation)=19)
    )
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

INSERT INTO account_deletion_audit_archive_binding (domain,generation) VALUES ('chataudit',NULL),('llaudit',NULL);
