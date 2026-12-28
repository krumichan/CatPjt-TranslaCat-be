package jp.co.translacat.domain.novel.novel.service;

import jp.co.translacat.domain.novel.author.entity.Author;
import jp.co.translacat.domain.novel.author.service.AuthorService;
import jp.co.translacat.domain.novel.genre.entity.Genre;
import jp.co.translacat.domain.novel.genre.service.GenreService;
import jp.co.translacat.domain.novel.novel.entity.Novel;
import jp.co.translacat.domain.novel.novel.model.NovelContext;
import jp.co.translacat.domain.novel.novel.repository.NovelRepository;
import jp.co.translacat.domain.novel.platform.entity.Platform;
import jp.co.translacat.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class NovelSafeSaver {
    private final catalog.CoreCatalog data;
    private final NovelRepository novelRepository;

    private final AuthorService authorService;
    private final GenreService genreService;

    // 반드시 성공 시켜야 할 목록으로 별도 트랜잭션 처리.
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Novel saveNovel(Platform platform, NovelContext ctx) {
        return this.saveNovels(platform, List.of(ctx)).getFirst();
    }

    // 반드시 성공 시켜야 할 목록으로 별도 트랜잭션 처리.
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<Novel> saveNovels(Platform platform, List<NovelContext> contextList) {
        try {
            return this.saveNovels(platform, null, contextList).get();
        } catch (Exception e) {
            throw new BusinessException("Failed to save novel");
        }
    }

    // 반드시 성공 시켜야 할 목록으로 별도 트랜잭션 처리.
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public CompletableFuture<List<Novel>> saveNovels(
            Platform platform, String genreIdentifier, List<NovelContext> contextList) {

        data.save("books",platform.getId(),genreIdentifier,contextList);
        var keys = contextList.stream().map(NovelContext::getIdentifier).toList();
        var saved = novelRepository.findAllByPlatformIdAndIdentifierIn(platform.getId(),keys);
        var ordered = saved.stream().collect(Collectors.toMap(Novel::getIdentifier, item -> item));
        return CompletableFuture.completedFuture(keys.stream().map(k -> java.util.Objects.requireNonNull(ordered.get(k))).toList());
    }
}
