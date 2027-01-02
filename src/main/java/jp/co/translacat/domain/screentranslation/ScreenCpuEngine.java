package jp.co.translacat.domain.screentranslation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.management.OperatingSystemMXBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Core가 직접 기동한 루프백 전용 llama-server만 호출한다. 모든 작업은 ScreenModelRuntime의 잠금 안에서 수행한다. */
@Component
@ConditionalOnProperty(prefix = "translacat.screen-server", name = "enabled", havingValue = "true")
class ScreenCpuEngine {
    private static final String HOST = "127.0.0.1";
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2)).proxy(HttpClient.Builder.NO_PROXY)
            .version(HttpClient.Version.HTTP_1_1).build();
    private final ObjectMapper json;
    private final String executable;
    private final String directory;
    private final int threads;
    private final long reserveBytes;
    private Process child;
    private String url;
    private String token;
    private String model;

    // 검증한 두 파일만 허용한다. 파일 크기와 SHA-256은 FE의 배포 카탈로그와 일치해야 한다.
    private record Weight(String file, long bytes, String sha256) {
    }

    private static final Map<String, Weight> WEIGHTS = Map.of(
            "basic", new Weight("Hy-MT3-1.8B-Q4_K_M.gguf", 1348432160L,
                    "bae6e591103654ff43ef0de7d1492f6e6df1f955505f6bb2cc52e86fc399a942"),
            "game", new Weight("anyder-e2b-v0.1.Q5_K_M.gguf", 3011133152L,
                    "85c827ba8e36d4c7a2be12ce37d63084031af6232b69a8d84fe52cf26874cc31"));

    // 두 절대 경로가 설정되지 않은 서버에서는 외부 프로그램을 실행하지 않는다.
    ScreenCpuEngine(ObjectMapper json, @Value("${translacat.screen-server.executable:}") String executable,
            @Value("${translacat.screen-server.directory:}") String directory,
            @Value("${translacat.screen-server.threads:2}") int threads,
            @Value("${translacat.screen-server.reserve-mib:1024}") int reserveMiB) {
        this.json = json;
        this.executable = executable;
        this.directory = directory;
        this.threads = Math.clamp(threads, 1, 4);
        this.reserveBytes = Math.max(512L, reserveMiB) * 1024 * 1024;
    }

    boolean alive() {
        return child != null && child.isAlive();
    }

    // 바이너리와 가중치를 확인한 뒤 인증된 전용 포트에서 이 프로세스의 준비 응답을 기다린다.
    void start(String id) {
        if (alive() || !WEIGHTS.containsKey(id) || executable.isBlank() || directory.isBlank()) {
            throw ScreenProblem.unavailable();
        }

        try {
            Path bin = Path.of(executable);
            Path file = Path.of(directory).resolve(WEIGHTS.get(id).file());
            if (!bin.isAbsolute() || !file.isAbsolute() || !Files.isRegularFile(bin) || !Files.isExecutable(bin)) {
                throw ScreenProblem.unavailable();
            }
            verify(file, WEIGHTS.get(id));

            // 인증 키는 명령행에 두지 않는다. DB와 외부 AI 비밀값을 자식 환경에 상속하지 않는다.
            String alias = UUID.randomUUID().toString();
            token = UUID.randomUUID().toString();
            model = id;
            int port;
            try (var socket = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
                port = socket.getLocalPort();
            }
            url = "http://" + HOST + ":" + port;
            var builder = new ProcessBuilder(bin.toString(), "--model", file.toString(),
                    "--host", HOST, "--port", Integer.toString(port), "--alias", alias,
                    "--threads", Integer.toString(threads), "--threads-batch", Integer.toString(threads),
                    "--gpu-layers", "0", "--parallel", "1", "--ctx-size", "2048",
                    "--no-webui", "--no-slots", "--cache-ram", "0", "--no-cache-prompt", "--log-disable");
            builder.environment().keySet().removeIf(key -> !List.of("SystemRoot", "SYSTEMROOT", "TEMP", "TMP",
                    "LANG", "LC_ALL").contains(key));
            builder.environment().put("LLAMA_API_KEY", token);
            child = builder.directory(bin.getParent().toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            awaitReady(alias);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw ScreenProblem.unavailable();
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw ScreenProblem.unavailable();
        }
    }

    // 파일 전체를 힙에 복사하지 않는다. 여유 메모리가 부족하면 프로세스를 시작하지 않는다.
    private void verify(Path file, Weight weight) throws IOException, NoSuchAlgorithmException {
        var os = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != weight.bytes()
                || os == null || os.getFreeMemorySize() < weight.bytes() + reserveBytes) {
            throw ScreenProblem.unavailable();
        }

        // 파일명만 같은 다른 양자화본이나 손상 파일은 모델 실행 전에 거부한다.
        var digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(file)) {
            byte[] buffer = new byte[1024 * 1024];
            int length;
            while ((length = input.read(buffer)) != -1) digest.update(buffer, 0, length);
        }
        if (!weight.sha256().equals(HexFormat.of().formatHex(digest.digest()))) {
            throw ScreenProblem.unavailable();
        }
    }

    // 로딩 중의 503과 포트 준비 전 연결 실패만 재시도한다. 다른 서버에는 원문을 보내지 않는다.
    private void awaitReady(String alias) throws InterruptedException {
        long start = System.nanoTime();
        while (alive() && System.nanoTime() - start < Duration.ofSeconds(60).toNanos()) {
            try {
                var response = client.send(request("/v1/models", 2).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() == 200) {
                    String served = json.readTree(response.body()).path("data").path(0).path("id").asText();
                    if (!alias.equals(served)) {
                        throw ScreenProblem.unavailable();
                    }
                    var health = client.send(request("/health", 2).GET().build(), HttpResponse.BodyHandlers.discarding());
                    if (health.statusCode() == 200 && alive()) {
                        return;
                    }
                } else if (response.statusCode() != 503) {
                    throw ScreenProblem.unavailable();
                }
            } catch (IOException waiting) {
                if (!alive()) {
                    break;
                }
            }
            Thread.sleep(200);
        }
        throw ScreenProblem.unavailable();
    }

    // 모델별 입력 계약을 구분하고 외부 API, 공용 프록시, 서버측 대화 기록을 사용하지 않는다.
    String translate(String source, String text) {
        if (!alive()) {
            throw ScreenProblem.unavailable();
        }
        boolean game = "game".equals(model);
        String prompt = ScreenTranslationPrompt.build(game, source, text);
        var body = json.createObjectNode().put("stream", false).put("cache_prompt", false)
                .put("temperature", 0).put("top_k", 1)
                .put("max_tokens", Math.clamp(text.codePointCount(0, text.length()) * 3, 96, 512));
        if (game) {
            body.put("prompt", prompt);
            body.put("repeat_penalty", 1.0).put("frequency_penalty", 0.30).put("repeat_last_n", 16);
            body.putArray("stop").add("<end_of_turn>").add("<eos>").add("</s>");
        } else {
            body.put("repeat_penalty", 1.05);
            body.putArray("messages").addObject().put("role", "user").put("content", prompt);
        }

        // 실패한 요청은 자동 재전송하지 않는다. 예외에는 응답이나 원문을 포함하지 않는다.
        try {
            String path = game ? "/v1/completions" : "/v1/chat/completions";
            var input = HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body));
            var response = client.send(request(path, 45).POST(input).build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw ScreenProblem.unavailable();
            }
            JsonNode choice = json.readTree(response.body()).path("choices").path(0);
            JsonNode answer = game ? choice.path("text") : choice.path("message").path("content");
            if (!answer.isTextual() || "length".equals(choice.path("finish_reason").asText())) {
                throw ScreenProblem.unavailable();
            }
            return answer.asText().strip();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw ScreenProblem.unavailable();
        } catch (IOException failure) {
            throw ScreenProblem.unavailable();
        }
    }

    // 이 프로세스 전용 주소와 키를 항상 함께 사용한다.
    private HttpRequest.Builder request(String path, int seconds) {
        return HttpRequest.newBuilder(URI.create(url + path)).timeout(Duration.ofSeconds(seconds))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + token);
    }

    // 종료 확인이 불가능하면 참조를 유지해 다음 프로세스와 중복 실행하지 않는다.
    void stop() {
        if (child == null) {
            return;
        }
        child.destroy();
        try {
            if (!child.waitFor(3, TimeUnit.SECONDS)) {
                child.destroyForcibly();
                if (!child.waitFor(3, TimeUnit.SECONDS)) {
                    throw ScreenProblem.unavailable();
                }
            }
            child = null;
            token = null;
            url = null;
            model = null;
        } catch (InterruptedException failure) {
            child.destroyForcibly();
            Thread.currentThread().interrupt();
            throw ScreenProblem.unavailable();
        }
    }
}
