-- 공개용 음성은 본문 전체의 준비를 확인한 원문 버전과 보이스만 재생한다.
CREATE TABLE IF NOT EXISTS novel_shared_audio_publication (
  source_key VARCHAR(160) NOT NULL,
  source_revision CHAR(64) NOT NULL,
  voice_name VARCHAR(40) NOT NULL,
  published_at BIGINT NOT NULL,
  PRIMARY KEY (source_key, source_revision, voice_name)
);
