-- 분리 Core가 소유하는 열람 당시의 불변 참조다. 보호 검토로 확정한 대응만 별도로 채운다.
-- 기존 FK의 열 형식과 고유성, 교차 참조를 확인하기 전에는 FK를 변경하지 않는다.
CREATE TABLE recent_site (
    id BIGINT NOT NULL PRIMARY KEY,
    code VARCHAR(32) NOT NULL UNIQUE
) ENGINE=InnoDB;
