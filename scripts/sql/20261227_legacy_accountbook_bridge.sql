-- 구 가계부 보관 호출의 불확정 결과는 배수 또는 승계 상태가 확정될 때까지 영속적으로 보호한다.
CREATE TABLE core_book_bridge_binding (
    singleton TINYINT NOT NULL,
    mode ENUM('LEGACY','ARCHIVE','PAUSED','EMPTY') NOT NULL,
    generation VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
    PRIMARY KEY (singleton),
    CONSTRAINT chk_core_book_singleton CHECK (singleton=1),
    CONSTRAINT chk_core_book_generation CHECK ((mode='ARCHIVE')=(generation IS NOT NULL))
) ENGINE=InnoDB;

CREATE TABLE core_book_bridge_registration (
    operation_id VARCHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    mode ENUM('LEGACY','ARCHIVE') NOT NULL,
    generation VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
    PRIMARY KEY (operation_id),
    CONSTRAINT fk_core_book_registration_operation FOREIGN KEY (operation_id)
        REFERENCES account_deletion_operation(operation_id) ON DELETE RESTRICT,
    CONSTRAINT chk_core_book_registration_generation CHECK ((mode='ARCHIVE')=(generation IS NOT NULL))
) ENGINE=InnoDB;

CREATE TABLE core_book_bridge_flight (
    operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    phase ENUM('DATA','AUDIT') NOT NULL,
    generation VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attempt BIGINT UNSIGNED NOT NULL,
    ticket CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state ENUM('OPEN','DONE','CANCELED') NOT NULL,
    scope CHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
    accounts TEXT,
    v6_proof MEDIUMTEXT,
    audit_cutoff DATETIME(6),
    PRIMARY KEY (operation_id,phase)
) ENGINE=InnoDB;

CREATE TABLE core_book_bridge_pin (
    user_id BIGINT NOT NULL,
    operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ticket CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (user_id),
    INDEX ix_core_book_pin_owner (operation_id,ticket)
) ENGINE=InnoDB;
