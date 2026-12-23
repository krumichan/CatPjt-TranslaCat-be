package jp.co.translacat.novel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import jp.co.translacat.novel.domain.*;
import jp.co.translacat.novel.infrastructure.ai.NovelAiProfile;
import jp.co.translacat.novel.infrastructure.ai.OpenAiExecutionAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

class ProgressiveAiTransportTest {
    private HttpServer server;
    private final ObjectMapper json = new ObjectMapper();
    private final List<SourceEpisode.Segment> items =
            new SentenceSegmenter()
                    .segment(new EpisodeKey("syosyetu", "n123aa", "1"), "題", List.of("猫。犬。"), null, null)
                    .segments();

    @AfterEach
    void stop() {
        if (server != null)
            server.stop(0);
    }

    // 최종 응답이 보류돼도 첫 완성 문장을 즉시 전달하고 나중에 같은 결과로 완료하는지 확인한다.
    @Test
    void completedSentenceArrivesBeforeProviderResultAndMatchesFinal() throws Exception {
        CountDownLatch firstReceived = new CountDownLatch(1);
        CountDownLatch releaseFinal = new CountDownLatch(1);
        start(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var output = exchange.getResponseBody();
            output.write(field("s0", "고양이").getBytes(StandardCharsets.UTF_8));
            // 첫 문장을 실제로 전송한 뒤 클라이언트 콜백이 호출되기 전에는 최종 이벤트를 보류한다.
            output.flush();
            if (!releaseFinal.await(2, TimeUnit.SECONDS))
                throw new AssertionError("field callback blocked");
            output.write(field("s1", "개").getBytes(StandardCharsets.UTF_8));
            output.write(result(Map.of("s0", "고양이", "s1", "개")).getBytes(StandardCharsets.UTF_8));
            output.close();
        });
        var published = new ArrayList<String>();
        var pool = Executors.newSingleThreadExecutor();
        try {
            var running = pool.submit(()
                                              -> adapter().translateProgressive(null, "call:0:0", items, List.of(),
                                                      Map.of(), 10_000, TranslationOptions.ResponseShape.KEYED_V4,
                                                      TranslationOptions.ValidationPolicy.MINIMUM_LETTER_DIGIT_V2,
                                                      TranslationOptions.AnnotationPolicy.NONE, (segment, text) -> {
                                                          published.add(text);
                                                          if (published.size() == 1)
                                                              firstReceived.countDown();
                                                      }));

            // 최종 이벤트를 보내기 전에 첫 문장이 관측되었음을 확인한다.
            assertThat(firstReceived.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(published).containsExactly("고양이");
            assertThat(running.isDone()).isFalse();

            // 완성 콜백과 미완료 상태를 확인한 다음 나머지 결과를 전송하게 한다.
            releaseFinal.countDown();
            assertThat(running.get(3, TimeUnit.SECONDS).items())
                    .containsExactlyInAnyOrderEntriesOf(Map.of(items.get(0).id(), "고양이", items.get(1).id(), "개"));
        } finally {
            releaseFinal.countDown();
            pool.shutdownNow();
        }
    }

    // 이미 전달한 문장과 최종 응답이 다르면 최종 번역을 검증 완료로 반환하지 않아야 한다.
    @Test
    void lateFinalMismatchNeverReturnsVerifiedTranslation() throws Exception {
        start(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var output = exchange.getResponseBody();
            output.write(field("s0", "고양이").getBytes(StandardCharsets.UTF_8));
            output.write(field("s1", "개").getBytes(StandardCharsets.UTF_8));

            // 문장 이벤트 두 개를 먼저 보낸 뒤 첫 문장 값이 달라진 최종 이벤트를 전송한다.
            output.write(result(Map.of("s0", "바뀐 고양이", "s1", "개")).getBytes(StandardCharsets.UTF_8));
            output.close();
        });
        var published = new ArrayList<String>();
        assertThatThrownBy(
                ()
                        -> adapter().translateProgressive(null, "call:0:0", items, List.of(), Map.of(), 10_000,
                                TranslationOptions.ResponseShape.KEYED_V4,
                                TranslationOptions.ValidationPolicy.MINIMUM_LETTER_DIGIT_V2,
                                TranslationOptions.AnnotationPolicy.NONE, (segment, text) -> published.add(text)))
                .hasMessage("PROGRESSIVE_FINAL_MISMATCH");

        // 최종 검증 실패와 별도로 이미 전달한 정상 문장 값이 바뀌지 않았음을 확인한다.
        assertThat(published).containsExactly("고양이", "개");
    }

    // 잘못 인코딩된 본문은 대체 문자로 조용히 변환해 전달하지 않고 전송 오류로 마무리한다.
    @Test
    void malformedUtf8CannotBePublishedAsReplacementCharacters() throws Exception {
        start(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var output = exchange.getResponseBody();
            output.write("data: {\"type\":\"field\",\"key\":\"s0\",\"value\":\"".getBytes(StandardCharsets.UTF_8));
            // SSE 필드 경계 안에 UTF-8 규칙에 맞지 않는 바이트를 한 번 흘려보낸다.
            output.write(new byte[] {(byte) 0xC3, (byte) 0x28});
            output.write("\"}\n\n".getBytes(StandardCharsets.UTF_8));
            output.close();
        });
        var published = new ArrayList<String>();
        assertThatThrownBy(
                ()
                        -> adapter().translateProgressive(null, "call:0:0", items, List.of(), Map.of(), 10_000,
                                TranslationOptions.ResponseShape.KEYED_V4,
                                TranslationOptions.ValidationPolicy.MINIMUM_LETTER_DIGIT_V2,
                                TranslationOptions.AnnotationPolicy.NONE, (segment, text) -> published.add(text)))
                .hasMessage("AI_TRANSPORT_UNAVAILABLE");
        assertThat(published).isEmpty();
    }

    // 루프백 서버의 프로필 스트림만 사용하는 어댑터를 생성한다. 합성 설정과 원문 포트 외에는 외부 연결을 설정하지 않는다.
    private OpenAiExecutionAdapter adapter() {
        var adapter = new OpenAiExecutionAdapter(json, "http://127.0.0.1:" + server.getAddress().getPort(),
                "synthetic-novel-key", "expected-model", "speech-model", "LUNA");
        adapter.configureProfile(new NovelAiProfile("sol-6.1-low-v1", "2026-10-04.1", "low", "default", 32768));
        // 테스트 프로필을 고정한 뒤 점진 전송 계약을 활성화한다.
        adapter.configureProgressiveA(true);
        return adapter;
    }

    // 공백으로 실패한 대상을 독립적으로 표시하고 정상 문장의 이벤트와 최종 결과는 그대로 보존한다.
    @Test
    void identifiedBlankDoesNotDiscardLaterNormalFields() throws Exception {
        start(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, 0);
            var output = exchange.getResponseBody();
            output.write((field("s1", "개")
                    + "data: {\"type\":\"field-error\",\"key\":\"s0\",\"code\":\"PROGRESSIVE_VALUE_BLANK\"}\n\n"
                    + result(Map.of("s0", " ", "s1", "개")))
                            .getBytes(StandardCharsets.UTF_8));
            output.close();
        });

        // 같은 스트림에서 수락 받은 문장 및 실패 조각을 별도 목록에 기록한다.
        var failed = new ArrayList<String>();
        var accepted = new ArrayList<String>();
        var translation = adapter().translateProgressive(null, "call", items, List.of(), Map.of(), 2000,
                TranslationOptions.ResponseShape.KEYED_V4, TranslationOptions.ValidationPolicy.MINIMUM_LETTER_DIGIT_V2,
                TranslationOptions.AnnotationPolicy.NONE,
                (segment, value) -> accepted.add(value), (segment, code) -> failed.add(segment.id()));
        assertThat(accepted).containsExactly("개");
        assertThat(failed).containsExactly(items.getFirst().id());
        assertThat(translation.items()).containsOnlyKeys(items.getLast().id());
    }

    // 응답 헤더와 연결 신호만 도착한 스트림도 본문 전체 기한을 넘기면 종료된다.
    @Test
    void stalledBodyHonorsWholeDeadlineAfterHeaders() throws Exception {
        start(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(": connected\n\n".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();

            // 헤더와 연결 신호를 먼저 보내고 본문 완료는 설정한 요청 기한보다 오래 지연한다.
            Thread.sleep(1500);
            exchange.close();
        });
        long started = System.nanoTime();
        assertThatThrownBy(()
                                   -> adapter().translateProgressive(null, "call", items, List.of(), Map.of(), 150,
                                           TranslationOptions.ResponseShape.KEYED_V4,
                                           TranslationOptions.ValidationPolicy.MINIMUM_LETTER_DIGIT_V2,
                                           TranslationOptions.AnnotationPolicy.NONE, (segment, value) -> {}))
                .isInstanceOf(NovelProblem.class);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(1000);
    }

    // 루프백에 테스트별 SSE 처리기를 연결하고 임의 포트에서 시작한다. 케이스 종료 시 호출자가 닫는다.
    private void start(ExchangeHandler handler) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/model/execute-profile-stream", exchange -> {
            try {
                // 실제 HTTP 교환을 케이스에 맡기고 실패하면 해당 연결을 종료한다.
                handler.handle(exchange);
            } catch (Exception error) {
                exchange.close();
            }
        });
        server.start();
    }

    private String field(String key, String value) throws Exception {
        return "data: " + json.writeValueAsString(Map.of("type", "field", "key", key, "value", value)) + "\n\n";
    }

    private String result(Map<String, String> translated) throws Exception {
        Map<String, Object> response = Map.ofEntries(Map.entry("output", translated), Map.entry("inputTokens", 10),
                Map.entry("outputTokens", 10), Map.entry("provider", "openai"), Map.entry("model", "expected-model"),
                Map.entry("providerCalls", 1), Map.entry("profileId", "sol-6.1-low-v1"),
                Map.entry("profileVersion", "2026-10-04.1"), Map.entry("reasoningEffort", "low"),
                Map.entry("serviceTier", "default"), Map.entry("cachedInputTokens", 0), Map.entry("reasoningTokens", 0),
                Map.entry("metadata", Map.of()));
        return "data: " + json.writeValueAsString(Map.of("type", "result", "result", response)) + "\n\n";
    }

    private interface ExchangeHandler {
        void handle(com.sun.net.httpserver.HttpExchange exchange) throws Exception;
    }
}
