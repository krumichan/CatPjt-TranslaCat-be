package jp.co.translacat.domain.novel.episode.service;

import jp.co.translacat.domain.novel.episode.entity.Episode;
import jp.co.translacat.domain.novel.episode.entity.EpisodeContent;
import jp.co.translacat.domain.novel.episode.respository.EpisodeContentRepository;
import jp.co.translacat.domain.novel.episode.respository.EpisodeRepository;
import jp.co.translacat.infrastructure.japanese.FuriganaProcessor;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class EpisodeContentSafeSaver {

    private final catalog.CoreCatalog data;
    private final FuriganaProcessor processor;

    /** 표면형과 읽기로 만든 동일한 루비를 한 번에 교체한다. */
    public void updateAllEpisodeContentsWithNewQuery(String surface, String reading) {
        data.ruby(surface,processor.resolveDetailedRuby(surface,reading));
    }
}
