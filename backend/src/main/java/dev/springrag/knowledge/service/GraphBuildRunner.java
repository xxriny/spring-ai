package dev.springrag.knowledge.service;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 명시적인 로컬 실행에서만 문서 관계 색인을 구축한다. */
@Component
@Profile("local")
public class GraphBuildRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(GraphBuildRunner.class);
    private final GraphBuildService builder;
    private final String documentId;
    private final int maxChunks;

    /**
     * 실행 상한과 대상 문서를 구성한다.
     * @param builder 공용 문서 그래프 구축 서비스
     * @param documentId 대상 문서 UUID; 공백이면 구축하지 않음
     * @param maxChunks 최대 Ollama 호출 수
     */
    public GraphBuildRunner(GraphBuildService builder,
        @Value("${app.graph.rebuild-document-id:}") String documentId,
        @Value("${app.graph.max-chunks:20}") int maxChunks) {
        this.builder = builder;
        this.documentId = documentId;
        this.maxChunks = maxChunks;
    }

    /**
     * 대상 문서가 지정된 경우에만 관계를 다시 추출한다.
     * @param args 애플리케이션 시작 인자
     * @throws IllegalArgumentException 대상 UUID나 호출 상한이 올바르지 않은 경우
     */
    @Override public void run(ApplicationArguments args) {
        if (documentId.isBlank()) return;
        UUID id = UUID.fromString(documentId);
        int count = builder.buildShared(id, maxChunks);
        log.atInfo().addKeyValue("documentId", id).addKeyValue("relationCount", count)
            .addKeyValue("maxChunks", maxChunks).log("graph_build_completed");
    }
}
