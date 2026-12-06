package jp.co.translacat.infrastructure.novel.client;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import jp.co.translacat.domain.novelgateway.NovelCatalogRequest;
import jp.co.translacat.novel.application.NovelExecutionSettings;
import jp.co.translacat.novel.application.NovelPorts;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.NovelProblem;
import jp.co.translacat.novel.domain.NovelTargetLanguage;
import jp.co.translacat.novel.domain.SourceEpisode;
import jp.co.translacat.novel.domain.TranslationPolicy;
import jp.co.translacat.novel.infrastructure.japanese.NovelRubyFormatter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Go 小説の原文・翻訳・既存音声を、作品状態を保存せず既存アダプターに委譲する。 */
@RestController
@RequestMapping("/internal/v1/novel-provider")
@ConditionalOnProperty(prefix = "novel.gateway.providers", name = "enabled", havingValue = "true")
public class NovelProviderController {
    private static final String KEY = "X-API-KEY";
    private static final int BODY_LIMIT = 350_000;
    private static final int MODEL_TIMEOUT_MS = 18_000;

    private final NovelPorts.Source source;
    private final NovelCatalogSourceAdapter catalog;
    private final NovelPorts.Ai ai;
    private final NovelExecutionSettings settings;
    private final NovelRubyFormatter ruby;
    private final ObjectMapper json;
    private final String sourceKey;
    private final String translationKey;
    private final String wavKey;

    /** 依存先とサービス方向別キーを登録し、無効な設定での起動を拒否する。 */
    public NovelProviderController(NovelPorts.Source source, NovelCatalogSourceAdapter catalog, NovelPorts.Ai ai,
            NovelExecutionSettings settings, NovelRubyFormatter ruby, ObjectMapper json,
            @Value("${novel.gateway.providers.source-key}") String sourceKey,
            @Value("${novel.gateway.providers.translation-key}") String translationKey,
            @Value("${novel.gateway.providers.wav-key}") String wavKey) {
        for (String key : List.of(sourceKey, translationKey, wavKey)) {
            if (!key.matches("[A-Za-z0-9_-]{32,128}")) {
                throw new IllegalArgumentException("Invalid Novel provider key");
            }
        }
        if (new HashSet<>(List.of(sourceKey, translationKey, wavKey)).size() != 3) {
            throw new IllegalArgumentException("Novel provider keys must be distinct");
        }

        this.source = source;
        this.catalog = catalog;
        this.ai = ai;
        this.settings = settings;
        this.ruby = ruby;
        this.json = json;
        this.sourceKey = sourceKey;
        this.translationKey = translationKey;
        this.wavKey = wavKey;
    }

    /** Go と旧小説のキャッシュ比較に使う現在のモデルと翻訳設定指紋を返す。 */
    @GetMapping("/metadata")
    public ResponseEntity<Map<String, String>> metadata(@RequestHeader(name = KEY, required = false) String token) {
        authorize(sourceKey, token);
        return privateResult(Map.of("model", ai.model(), "fingerprint", settings.options(ai).fingerprint()));
    }

    /** 検証済み媒体・作品・話数の原文を取得する。原文の保存は呼び出し元が担当する。 */
    @GetMapping("/source/{platform}/{novel}/episodes/{episode}")
    public ResponseEntity<SourceEpisode> episode(@RequestHeader(name = KEY, required = false) String token,
            @PathVariable String platform, @PathVariable String novel, @PathVariable String episode) {
        authorize(sourceKey, token);
        return privateResult(source.fetch(new EpisodeKey(platform, novel, episode)));
    }

    /** ランキングの原文カードを既存のページ形式で返す。翻訳ジョブは作らない。 */
    @GetMapping("/source/{platform}/ranking/novels/{period}/{genre}")
    public ResponseEntity<JsonNode> ranking(@RequestHeader(name = KEY, required = false) String token,
            @PathVariable String platform, @PathVariable String period, @PathVariable String genre,
            @RequestParam(defaultValue = "1") int page) {
        authorize(sourceKey, token);
        var selector = new NovelCatalogRequest("RANKING", period, genre, null, page, "ja", "source-provider");
        return privateResult(catalog.fetch(platform, selector));
    }

    /** 検索の原文カードを返す。語句とページ番号は既存 DTO の上限に従う。 */
    @GetMapping("/source/{platform}/search/novels")
    public ResponseEntity<JsonNode> search(@RequestHeader(name = KEY, required = false) String token,
            @PathVariable String platform, @RequestParam String keyword, @RequestParam(defaultValue = "1") int page) {
        authorize(sourceKey, token);
        var selector = new NovelCatalogRequest("SEARCH", null, null, keyword, page, "ja", "source-provider");
        return privateResult(catalog.fetch(platform, selector));
    }

    /** 既存の小説モデルで翻訳し、依頼された区間 ID の結果だけを返す。 */
    @PostMapping(value = "/translation", consumes = "application/json")
    public ResponseEntity<Translated> translate(@RequestHeader(name = KEY, required = false) String token,
            HttpServletRequest request) throws IOException {
        authorize(translationKey, token);
        var input = command(request, Translate.class);
        var options = settings.options(ai);

        // モデル・ポリシーはサーバー設定から決め、呼び出し元による切替や任意のモデル実行を許さない。
        String language = NovelTargetLanguage.normalize(input.targetLanguage());
        String expected = TranslationPolicy.version(language);
        if (!ai.model().equals(input.model())
                || !(expected.equals(input.policyVersion()) || ("catalog-v1|" + options.fingerprint())
                        .equals(input.policyVersion()))
                || input.items() == null || input.items().isEmpty() || input.items().size() > 64
                || input.terms() == null || input.terms().size() > 128) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }

        // 同じ ID の重複と本文上限を供給者が呼ばれる前に確認する。
        var ids = new HashSet<String>();
        int characters = 0;
        for (var segment : input.items()) {
            if (segment == null || segment.id() == null || !segment.id().matches("[A-Za-z0-9_-]{1,100}")
                    || !ids.add(segment.id()) || segment.plainJa() == null || segment.plainJa().isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
            characters += segment.plainJa().length();
        }
        if (characters > 35_000 || input.terms().entrySet().stream()
                .anyMatch(entry -> !term(entry.getKey()) || !term(entry.getValue()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }

        String call = UUID.randomUUID().toString();
        var result = ai.translate(null, call, input.items(), List.of(), input.terms(), MODEL_TIMEOUT_MS,
                options.responseShape(), options.validationPolicy(), options.annotationPolicy(), language);
        if (!result.items().keySet().equals(ids)) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        }
        return privateResult(new Translated(input.items().stream()
                .map(item -> new TranslatedItem(item.id(), result.items().get(item.id()))).toList()));
    }

    /** 移行済みの個人音声が持つ従来の Marin モデルを返す。 */
    @GetMapping("/wav/profiles/{voice}")
    public ResponseEntity<WavProfile> wavProfile(@RequestHeader(name = KEY, required = false) String token,
            @PathVariable String voice) {
        authorize(wavKey, token);
        return privateResult(marinProfile(voice));
    }

    /** 固定した従来の Marin モデルで個人用音声を実行する。保存や再送は Go が管理する。 */
    @PostMapping(value = "/wav/speech", consumes = "application/json")
    public ResponseEntity<NovelPorts.Speech> wav(@RequestHeader(name = KEY, required = false) String token,
            HttpServletRequest request) throws IOException {
        authorize(wavKey, token);
        var input = command(request, Speech.class);
        if (input.profile() == null || !marinProfile(input.profile().voice()).equals(input.profile())
                || input.text() == null || input.text().isBlank() || input.text().length() > 1_200
                || input.language() == null || !List.of("ja", "ko", "en").contains(input.language())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return privateResult(ai.synthesize(UUID.randomUUID().toString(), input.text(), input.language(),
                MODEL_TIMEOUT_MS));
    }

    /** 原文にない表示用の読みを返す。元の原文、区間 ID と保存値には変更を加えない。 */
    @PostMapping(value = "/ruby", consumes = "application/json")
    public ResponseEntity<RubyResult> ruby(@RequestHeader(name = KEY, required = false) String token,
            HttpServletRequest request) throws IOException {
        authorize(sourceKey, token);
        var input = command(request, Ruby.class);
        if (input.items() == null || input.items().size() > 500
                || input.items().stream().anyMatch(item -> item == null || item.id() == null
                        || !item.id().matches("[A-Za-z0-9_-]{1,100}") || item.rawJa() == null
                        || item.rawJa().length() > 4_000)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return privateResult(new RubyResult(input.items().stream()
                .map(item -> new RubyResultItem(item.id(), ruby.tokens(item.rawJa()))).toList()));
    }

    /** 登録された上流障害は本文や資格を含まないステータスに変換する。 */
    @ExceptionHandler({NovelProblem.class, NovelGatewayException.class})
    public ResponseEntity<Void> upstreamFailure(RuntimeException failure) {
        int code = failure instanceof NovelProblem problem ? problem.status() : ((NovelGatewayException) failure).status();
        return ResponseEntity.status(code).cacheControl(CacheControl.noStore()).build();
    }

    /** 共通エラーハンドラーを経由せず、内部利用者へ検証結果の HTTP 状態だけを返す。 */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Void> requestFailure(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode()).cacheControl(CacheControl.noStore()).build();
    }

    /** 認証を先に済ませたルートに限って、上限付きの単一 JSON コマンドを読む。 */
    private <T> T command(HttpServletRequest request, Class<T> type) throws IOException {
        byte[] body = request.getInputStream().readNBytes(BODY_LIMIT + 1);
        if (body.length > BODY_LIMIT) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        }
        try {
            T input = json.readerFor(type).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(body);
            if (input == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
            return input;
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }

    /** 方向別のサービスキーを固定時間で照合し、欠落と不一致を同じ応答にする。 */
    private static void authorize(String expected, String provided) {
        if (provided == null || !provided.matches("[A-Za-z0-9_-]{32,128}")
                || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                        provided.getBytes(StandardCharsets.US_ASCII))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    /** キャッシュに残せないプロバイダー結果の応答を作る。 */
    private static <T> ResponseEntity<T> privateResult(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    /** サービスが検証済みの唯一の旧個人音声プロファイルを構成する。 */
    private WavProfile marinProfile(String voice) {
        if (!"marin".equals(voice)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return new WavProfile("marin", "openai", ai.speechModel(), "");
    }

    /** 用語の両側に空白だけの値や過大な本文を受け付けない。 */
    private static boolean term(String value) {
        return value != null && !value.isBlank() && value.length() <= 200;
    }

    private record Translate(String revision, String sourceKey, String targetLanguage, String model,
            String policyVersion, Map<String, String> terms, List<SourceEpisode.Segment> items) {}
    public record Translated(List<TranslatedItem> items) {}
    public record TranslatedItem(String id, String text) {}
    public record WavProfile(String voice, String provider, String model, String version) {}
    private record Speech(WavProfile profile, String language, String text, String traceId, String idempotencyKey) {}
    private record Ruby(String revision, List<RubyItem> items) {}
    private record RubyItem(String id, String rawJa, List<SourceEpisode.RubyToken> rubyTokens) {}
    public record RubyResult(List<RubyResultItem> items) {}
    public record RubyResultItem(String id, List<SourceEpisode.RubyToken> rubyTokens) {}
}
