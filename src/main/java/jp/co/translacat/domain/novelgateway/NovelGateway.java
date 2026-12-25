package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.function.Supplier;

/** 인증과 경로 검증을 마친 요청은 기동 시 선택한 한 서비스에서만 처리한다. */
public interface NovelGateway {
    /** 원문과 기본 대상 언어의 번역을 조회한다. */
    JsonNode reader(long actor, NovelReaderAddress address);

    /** 지정 언어의 원문과 번역을 조회한다. */
    JsonNode reader(long actor, NovelReaderAddress address, String targetLanguage);

    /** 현재 계정이 시작한 번역 상태를 읽는다. */
    JsonNode status(long actor, NovelReaderAddress address, String jobId);

    /** 회차와 멱등 키를 고정해 번역을 시작한다. */
    JsonNode start(long actor, NovelReaderAddress address, NovelReaderCommandService.TranslationStart request);

    /** 원래 작업에서 실패한 구간을 복구한다. */
    JsonNode repair(
            long actor, NovelReaderAddress address, String jobId, NovelReaderCommandService.RepairRequest request);

    /** 선택한 계정의 번역을 취소한다. */
    JsonNode cancel(long actor, NovelReaderAddress address, String jobId);

    /** 기본 대상 언어의 사용자 사전을 읽는다. */
    JsonNode glossary(long actor, NovelReaderAddress address);

    /** 지정 언어의 사용자 사전을 읽는다. */
    JsonNode glossary(long actor, NovelReaderAddress address, String targetLanguage);

    /** 예상 버전과 일치하는 사용자 사전만 갱신한다. */
    JsonNode glossary(long actor, NovelReaderAddress address, NovelReaderCommandService.GlossaryUpdate request);

    /** 해당 계정과 회차의 음성 재생 결과를 반환한다. */
    JsonNode audio(long actor, NovelReaderAddress address, NovelReaderCommandService.AudioRequest request);

    /** 카탈로그를 시작한다. 내장 경로만 원문 공급자를 호출한다. */
    JsonNode catalogStart(long actor, String platform, NovelCatalogRequest request, Supplier<JsonNode> source);

    /** 계정에 속하는 카탈로그 상태를 읽는다. */
    JsonNode catalogStatus(long actor, String platform, String id);

    /** 실패한 항목을 같은 카탈로그에서 재시도한다. */
    JsonNode catalogRetry(
            long actor, String platform, String id, String item, NovelCatalogRequest.Retry request);

    /** 현재 계정의 카탈로그 작업을 취소한다. */
    JsonNode catalogCancel(long actor, String platform, String id);
}
