-- 동일 Core 완료 거래의 소비 예약과 결과만 보관한다. 만료되거나 불확실한 예약은 자동 삭제하지 않는다.
CREATE TABLE account_deletion_novel_consume (
    operation_id VARCHAR(36) NOT NULL,
    intent CHAR(64) NOT NULL,
    registry CHAR(64) NOT NULL,
    proof_until BIGINT NOT NULL,
    receipt CHAR(64) NULL,
    PRIMARY KEY (operation_id),
    UNIQUE KEY account_deletion_novel_consume_intent (intent),
    CONSTRAINT account_deletion_novel_consume_operation FOREIGN KEY (operation_id)
        REFERENCES account_deletion_operation (operation_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
