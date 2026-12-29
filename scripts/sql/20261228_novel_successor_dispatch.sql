-- Core reads the closed-by-default handover barrier. The application has SELECT only.
CREATE TABLE novel_successor_dispatch (
    singleton TINYINT UNSIGNED NOT NULL PRIMARY KEY,
    parent_generation CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    child_generation CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    instance_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state ENUM('HOLD', 'OPEN') CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'HOLD',
    CONSTRAINT novel_successor_dispatch_singleton CHECK (singleton = 1)
) ENGINE=InnoDB;
