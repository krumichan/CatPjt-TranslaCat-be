package jp.co.translacat.novel.application;

import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.SourceEpisode;
import jp.co.translacat.novel.infrastructure.japanese.NovelRubyFormatter;

import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

public record ReaderSnapshot(String revision, String segmentationVersion, Title title, Pager pagerInfo,
        List<Segment> segments, int totalSegments, long completedSegments, String state, String jobId,
        long eventSequence, boolean durableComplete, String policyVersion, String glossaryVersion, String traceId,
        String runTraceId, String audioPolicyVersion, Progress progress, Map<String, Object> execution,
        Map<String, Object> timings, Recovery recovery, String initialAttemptState, String targetLanguage) {
    public record Recovery(String repairId, String state, List<String> targetIds, List<String> committedIds,
            String errorCode, String traceId, Map<String, Object> diagnostics) {}
    public record Progress(long sourceCodePoints, long completedSourceCodePoints, long contiguousPrefixCodePoints,
            long totalTargetSegments, long completedTargetSegments) {}
    public record Title(String rawJa, String ja, String ko, String translatedText) {
        public Title(String rawJa, String ja, String ko) {
            this(rawJa, ja, ko, ko);
        }
    }
    public record Pager(String prevEpisodeId, String nextEpisodeId, String indexUrl, String prevIdentifier,
            String nextIdentifier, String listIdentifier) {}
    public record Segment(String id, String paragraphId, int order, int paragraphIndex, int startOffset, int endOffset,
            String rawJa, String plainJa, String ko, String status, String errorCode,
            List<SourceEpisode.RubyToken> rubyTokens, String translatedText) {}

    public static ReaderSnapshot of(EpisodeKey key, SourceEpisode source, NovelRepository.Job job) {
        return of(key, source, job, jp.co.translacat.novel.domain.TranslationPolicy.GLOSSARY_VERSION);
    }

    public static ReaderSnapshot of(
            EpisodeKey key, SourceEpisode source, NovelRepository.Job job, String glossaryVersion) {
        return of(key, source, job, glossaryVersion, job == null ? "ko" : job.targetLanguage());
    }

    /**
     * 원문 순서를 따라 읽기 응답의 문단, 완료 상태와 공개 이동 정보를 구성한다.
     * @param job 계정의 동일 대상 언어 번역 작업. 없으면 원문 준비 상태를 반환한다.
     * @return 원문과 작업의 일치 여부를 확인한 응답
     * @throws jp.co.translacat.novel.domain.NovelProblem 작업의 목표 언어가 요청과 다를 때
     */
    public static ReaderSnapshot of(EpisodeKey key, SourceEpisode source, NovelRepository.Job job,
            String glossaryVersion, String targetLanguage) {
        String target = jp.co.translacat.novel.domain.NovelTargetLanguage.normalize(targetLanguage);
        if (job != null && !target.equals(job.targetLanguage()))
            throw new jp.co.translacat.novel.domain.NovelProblem("TRANSLATION_TARGET_MISMATCH", 409);
        // 번역 언어를 확인한 뒤 원문 순서로 상태를 만든다. 공백은 외부 결과를 기다리지 않는 완료 조각으로 둔다.
        List<Segment> segments =
                source.segments()
                        .stream()
                        .map(segment -> {
                            // 조각 ID에 저장된 결과와 오류를 찾는다. 한국어 필드는 같은 번역 언어일 때만 채운다.
                            String translated = jp.co.translacat.novel.domain.SourceText.isBlank(segment.plainJa()) ? ""
                                    : job == null ? null
                                                  : job.results().get(segment.id());
                            String error = job == null ? null : job.errors().get(segment.id());
                            return new Segment(segment.id(), segment.paragraphId(), segment.order(),
                                    segment.paragraphIndex(), segment.startOffset(), segment.endOffset(),
                                    segment.rawJa(), segment.plainJa(), "ko".equals(target) ? translated : null,
                                    translated != null      ? "SUCCEEDED"
                                            : error != null ? "FAILED"
                                                            : "PENDING",
                                    error, segment.rubyTokens(), translated);
                        })
                        .toList();
        // 조각별 상태를 구성한 다음 같은 순서로 완료 수와 연속 접두부 진행을 계산한다.
        return new ReaderSnapshot(source.revision(), source.segmentationVersion(),
                new Title(source.title(), source.title(), null),
                new Pager(source.prevEpisodeId(), source.nextEpisodeId(), key.indexUrl(), source.prevEpisodeId(),
                        source.nextEpisodeId(), key.novel()),
                segments, segments.size(),
                segments.stream().filter(segment -> segment.status().equals("SUCCEEDED")).count(),
                job == null ? "SOURCE_READY" : job.state(), job == null ? null : job.id(),
                job == null ? 0 : job.eventSequence(), job != null && job.state().equals("SUCCEEDED"),
                jp.co.translacat.novel.domain.TranslationPolicy.version(target), glossaryVersion, null, null,
                NovelAudioService.POLICY_VERSION, progress(segments), Map.of(), Map.of(), null,
                job == null ? null : job.state(), target);
    }

    // 전체·완료 문자와 완료가 끊기기 전의 연속 분량을 따로 집계한다. 공백은 번역 대상 수에서 제외한다.
    private static Progress progress(List<Segment> segments) {
        long total = 0, completed = 0, prefix = 0, targets = 0, completedTargets = 0;

        // 원문 순서가 중요하므로 첫 미완료 이후 조각은 전체 완료 수에만 포함한다.
        boolean contiguous = true;
        for (Segment segment : segments) {
            int size = jp.co.translacat.novel.domain.SourceText.eligibleCodePoints(segment.plainJa());
            total += size;
            if (!jp.co.translacat.novel.domain.SourceText.isBlank(segment.plainJa()))
                targets++;
            if (segment.status().equals("SUCCEEDED")) {
                completed += size;
                if (!jp.co.translacat.novel.domain.SourceText.isBlank(segment.plainJa()))
                    completedTargets++;
                if (contiguous)
                    prefix += size;
            } else
                contiguous = false;
        }
        return new Progress(total, completed, prefix, targets, completedTargets);
    }

    public ReaderSnapshot withDiagnostics(Map<String, Object> diagnostics) {
        String run = diagnostics.get("traceId") instanceof String value ? value : null;
        return new ReaderSnapshot(revision, segmentationVersion, title, pagerInfo, segments, totalSegments,
                completedSegments, state, jobId, eventSequence, durableComplete, policyVersion, glossaryVersion,
                traceId, run, audioPolicyVersion, progress, diagnostics, timings, recovery, initialAttemptState,
                targetLanguage);
    }

    public ReaderSnapshot observed() {
        RequestTrace current = RequestTrace.current();
        return new ReaderSnapshot(revision, segmentationVersion, title, pagerInfo, segments, totalSegments,
                completedSegments, state, jobId, eventSequence, durableComplete, policyVersion, glossaryVersion,
                current == null ? null : current.id(), runTraceId, audioPolicyVersion, progress, execution,
                current == null ? Map.of() : current.snapshot(), recovery, initialAttemptState, targetLanguage);
    }

    public ReaderSnapshot withAudioPolicy(String value) {
        return new ReaderSnapshot(revision, segmentationVersion, title, pagerInfo, segments, totalSegments,
                completedSegments, state, jobId, eventSequence, durableComplete, policyVersion, glossaryVersion,
                traceId, runTraceId, value, progress, execution, timings, recovery, initialAttemptState,
                targetLanguage);
    }

    /**
     * 현재 응답의 제목과 본문에 원문 읽기 표기를 보강한다.
     * @return 원문 범위, 번역, 작업 상태를 보존하고 읽기만 채운 응답 사본
     */
    public ReaderSnapshot withRuby(NovelRubyFormatter ruby) {
        // 원문 출처의 ruby는 먼저 보존하고, 비어 있는 범위에만 Sudachi 발음을 보충한다.
        List<Segment> displayed =
                segments.stream()
                        .map(segment
                                -> new Segment(segment.id(), segment.paragraphId(), segment.order(),
                                        segment.paragraphIndex(), segment.startOffset(), segment.endOffset(),
                                        segment.rawJa(), segment.plainJa(), segment.ko(), segment.status(),
                                        segment.errorCode(), ruby.tokens(segment.plainJa(), segment.rubyTokens()),
                                        segment.translatedText()))
                        .toList();

        // 문단별 읽기와 제목 표시를 같은 응답에 담되 스냅샷의 작업·진행 상태를 유지한다.
        return new ReaderSnapshot(revision, segmentationVersion,
                new Title(title.rawJa(), ruby.markup(title.rawJa()), title.ko(), title.translatedText()), pagerInfo,
                displayed, totalSegments, completedSegments, state, jobId, eventSequence, durableComplete,
                policyVersion, glossaryVersion, traceId, runTraceId, audioPolicyVersion, progress, execution, timings,
                recovery, initialAttemptState, targetLanguage);
    }

    public ReaderSnapshot withRecovery(NovelRepository.Repair repair, String initial, Map<String, Object> diagnostics) {
        Recovery value = repair == null
                ? null
                : new Recovery(repair.id(), repair.state(), repair.targetIds(),
                          repair.targetIds().stream().filter(repair.results()::containsKey).toList(),
                          repair.errors().values().stream().findFirst().orElse(null), repair.traceId(), diagnostics);
        return new ReaderSnapshot(revision, segmentationVersion, title, pagerInfo, segments, totalSegments,
                completedSegments, state, jobId, eventSequence, durableComplete, policyVersion, glossaryVersion,
                traceId, runTraceId, audioPolicyVersion, progress, execution, timings, value, initial, targetLanguage);
    }
}
