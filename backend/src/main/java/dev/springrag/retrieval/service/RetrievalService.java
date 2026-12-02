package dev.springrag.retrieval.service;

import dev.springrag.retrieval.port.RetrievalDao;
import dev.springrag.retrieval.port.Reranker;
import dev.springrag.retrieval.dto.SearchHitDto;
import dev.springrag.retrieval.dto.SearchResultDto;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.ai.document.Document;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import dev.springrag.common.port.VectorIndex;
import dev.springrag.common.port.GraphIndex;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class RetrievalService {
    private static final Logger log = LoggerFactory.getLogger(RetrievalService.class);
    private static final int TOP_K = 10;
    private static final int PASSAGE_K = 3;
    private static final int GRAPH_POOL_K = 20;
    private static final int RRF_K = 60;
    private final VectorIndex vectors;
    private final Reranker reranker;
    private final RetrievalDao dao;
    private final GraphIndex graph;
    private final boolean graphEnabled;
    private final int rerankCandidates;
    private final JTokkitTokenCountEstimator tokens = new JTokkitTokenCountEstimator();

    /**
     * 의미 검색·BM25 조회·재정렬 포트를 결합한다.
     * @param vectors 권한 필터를 적용하는 벡터 검색 포트
     * @param reranker 후보 재정렬 포트
     * @param dao BM25와 인접 청크 조회 포트
     */
    public RetrievalService(VectorIndex vectors, Reranker reranker, RetrievalDao dao) {
        this(vectors, reranker, dao, null, TOP_K, false);
    }

    /**
     * 실행 환경의 리랭킹 후보 상한을 적용한다.
     * @param vectors 권한 필터를 적용하는 벡터 검색 포트
     * @param reranker 후보 재정렬 포트
     * @param dao BM25와 인접 청크 조회 포트
     * @param rerankCandidates RRF 상위 후보 중 재정렬할 개수
     * @throws IllegalArgumentException 후보 상한이 최종 passage 수보다 작거나 검색 상한보다 큰 경우
     */
    public RetrievalService(VectorIndex vectors, Reranker reranker, RetrievalDao dao,
                            int rerankCandidates) {
        this(vectors, reranker, dao, null, rerankCandidates, false);
    }

    /**
     * 공용 문서 그래프 확장을 실험 설정에 따라 적용한다.
     * @param vectors 권한 필터를 적용하는 벡터 검색 포트
     * @param reranker 후보 재정렬 포트
     * @param dao BM25와 인접 청크 조회 포트
     * @param graph 공용 문서 관계 그래프
     * @param rerankCandidates 재정렬 후보 상한
     * @param graphEnabled 공용 검색의 그래프 확장 여부
     * @throws IllegalArgumentException 후보 상한이 유효하지 않은 경우
     */
    @Autowired
    public RetrievalService(VectorIndex vectors, Reranker reranker, RetrievalDao dao, GraphIndex graph,
                            @Value("${app.retrieval.rerank-candidates:10}") int rerankCandidates,
                            @Value("${app.graph.enabled:false}") boolean graphEnabled) {
        if (rerankCandidates < PASSAGE_K || rerankCandidates > TOP_K)
            throw new IllegalArgumentException("리랭킹 후보 수는 3~10개여야 합니다");
        this.vectors = vectors;
        this.reranker = reranker;
        this.dao = dao;
        this.graph = graph;
        this.graphEnabled = graphEnabled;
        this.rerankCandidates = rerankCandidates;
    }

    /**
     * 지정한 문서 범위에서 후보를 결합·재정렬하고 최종 passage를 만든다.
     * @param question 원 질문
     * @param scope 공용 또는 개인 문서 범위
     * @param owner 인증된 계정; 개인 범위 검색 시 필수
     * @return 단계별 후보와 최종 passage
     * @throws IllegalArgumentException 질문·범위·소유자 형식이 유효하지 않은 경우
     * @throws Reranker.RerankerUnavailableException 재정렬 점수가 유효하지 않은 경우
     */
    public SearchResultDto search(String question, String scope, String owner) {
        if (question == null || question.isBlank() || question.length() > 4000)
            throw new IllegalArgumentException("질문은 1~4000자여야 합니다");
        if (!"SHARED".equals(scope) && !"PRIVATE".equals(scope)) throw new IllegalArgumentException("범위가 올바르지 않습니다");
        if ("PRIVATE".equals(scope) && (owner == null || !owner.matches("[A-Za-z0-9._-]{1,100}")))
            throw new IllegalArgumentException("사용자 ID가 올바르지 않습니다");
        String query = question.trim();
        String filter = "PRIVATE".equals(scope) ? "scope == 'PRIVATE' && ownerId == '" + owner + "'" : "scope == 'SHARED'";
        long start = System.nanoTime();
        List<Document> semantic = vectors.search(query, TOP_K, 0.3, filter);
        long vectorDone = System.nanoTime();
        List<Document> lexical = dao.bm25(query, scope, owner, TOP_K);
        long bm25Done = System.nanoTime();
        List<Document> fused = fuse(semantic, lexical);
        int graphCount = 0;
        if (graphEnabled && graph != null && "SHARED".equals(scope) && !fused.isEmpty()) {
            List<String> baselineIds = fused.stream().map(Document::getId).toList();
            Map<String, Document> eligible = new LinkedHashMap<>();
            for (Document doc : graph.expandShared(fused.stream().limit(3).map(Document::getId).toList(), 2, GRAPH_POOL_K)) {
                if ("SHARED".equals(doc.getMetadata().get("scope")) && !baselineIds.contains(doc.getId()))
                    eligible.putIfAbsent(doc.getId(), doc);
            }
            List<Document> expanded = eligible.values().stream()
                .sorted(Comparator.comparingInt((Document d) -> headerScore(d.getText(), query)).reversed()
                    .thenComparing(Document::getId))
                .limit(2).toList();
            fused = withGraph(fused, expanded);
            graphCount = expanded.size();
        }
        long graphDone = System.nanoTime();
        List<SearchHitDto> vectorHits = hits(semantic);
        List<SearchHitDto> bm25Hits = hits(lexical);
        List<SearchHitDto> candidates = hits(fused);
        if (fused.isEmpty()) {
            logSearch(scope, semantic.size(), lexical.size(), 0, 0, graphCount, start, vectorDone, bm25Done, graphDone, graphDone, graphDone);
            return new SearchResultDto(vectorHits, bm25Hits, candidates, List.of(), List.of());
        }
        List<Double> scores = reranker.scores(query, fused.stream().map(Document::getText).toList());
        long rerankDone = System.nanoTime();
        if (scores.size() != fused.size() || scores.stream().anyMatch(s -> s == null || !Double.isFinite(s)))
            throw new Reranker.RerankerUnavailableException("리랭커 점수가 올바르지 않습니다", null);
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < fused.size(); i++) order.add(i);
        order.sort(Comparator.comparingDouble((Integer i) -> scores.get(i)).reversed());
        List<SearchHitDto> reranked = new ArrayList<>();
        List<SearchHitDto> passages = new ArrayList<>();
        for (int rank = 0; rank < order.size(); rank++) {
            int index = order.get(rank);
            Document anchor = fused.get(index);
            reranked.add(hit(anchor, rank + 1, scores.get(index)));
            if (rank < PASSAGE_K) passages.add(passage(anchor, rank + 1, scores.get(index), scope, owner, query));
        }
        logSearch(scope, semantic.size(), lexical.size(), fused.size(), passages.size(), graphCount,
            start, vectorDone, bm25Done, graphDone, rerankDone, System.nanoTime());
        return new SearchResultDto(vectorHits, bm25Hits, candidates, reranked, passages);
    }

    private static void logSearch(String scope, int vectorCount, int bm25Count, int fusedCount, int passageCount,
                                  int graphCount, long start, long vectorDone, long bm25Done, long graphDone,
                                  long rerankDone, long end) {
        log.atInfo().addKeyValue("scope", scope).addKeyValue("vectorCount", vectorCount)
            .addKeyValue("bm25Count", bm25Count).addKeyValue("fusedCount", fusedCount)
            .addKeyValue("passageCount", passageCount).addKeyValue("graphCount", graphCount)
            .addKeyValue("vectorMs", (vectorDone - start) / 1_000_000)
            .addKeyValue("bm25Ms", (bm25Done - vectorDone) / 1_000_000)
            .addKeyValue("graphMs", (graphDone - bm25Done) / 1_000_000)
            .addKeyValue("rerankMs", (rerankDone - graphDone) / 1_000_000)
            .addKeyValue("passageMs", (end - rerankDone) / 1_000_000)
            .log("retrieval_completed");
    }

    private List<Document> fuse(List<Document> semantic, List<Document> lexical) {
        Map<String, Document> byId = new LinkedHashMap<>();
        Map<String, Double> scores = new LinkedHashMap<>();
        addRanks(semantic, byId, scores);
        addRanks(lexical, byId, scores);
        return byId.keySet().stream().sorted(Comparator.<String>comparingDouble(scores::get).reversed())
            .limit(rerankCandidates).map(byId::get).toList();
    }

    private List<Document> withGraph(List<Document> baseline, List<Document> expanded) {
        Map<String, Document> selected = new LinkedHashMap<>();
        int reserved = Math.min(2, expanded.size());
        baseline.stream().limit(rerankCandidates - reserved).forEach(d -> selected.put(d.getId(), d));
        for (Document doc : expanded) {
            if (selected.size() >= rerankCandidates) break;
            if ("SHARED".equals(doc.getMetadata().get("scope"))) selected.putIfAbsent(doc.getId(), doc);
        }
        for (Document doc : baseline) {
            if (selected.size() >= rerankCandidates) break;
            selected.putIfAbsent(doc.getId(), doc);
        }
        return List.copyOf(selected.values());
    }

    private static void addRanks(List<Document> docs, Map<String, Document> byId, Map<String, Double> scores) {
        for (int i = 0; i < docs.size(); i++) {
            Document doc = docs.get(i);
            byId.putIfAbsent(doc.getId(), doc);
            scores.merge(doc.getId(), 1.0 / (RRF_K + i + 1), Double::sum);
        }
    }

    private SearchHitDto passage(Document anchor, int rank, double score, String scope, String owner, String query) {
        List<Document> context = new ArrayList<>();
        for (Document neighbor : dao.neighbors(anchor, scope, owner)) {
            if (sameBoundary(anchor, neighbor)) context.add(neighbor);
        }
        if ("CELL".equals(anchor.getMetadata().get("tablePart"))) {
            Document header = context.stream().filter(d -> "HEADER".equals(d.getMetadata().get("tablePart")))
                .max(Comparator.comparingInt(d -> headerScore(d.getText(), query))).orElse(null);
            if (header != null) {
                StringBuilder text = new StringBuilder(anchor.getText()).append("\n열 ")
                    .append(anchor.getMetadata().get("columnIndex")).append(" 제목: ")
                    .append(headerExcerpt(header.getText(), query));
                List<String> ids = new ArrayList<>(List.of(anchor.getId(), header.getId()));
                for (Document neighbor : context) {
                    if ("HEADER".equals(neighbor.getMetadata().get("tablePart"))) continue;
                    text.append('\n').append(chunkOrder(neighbor.getMetadata()) < chunkOrder(anchor.getMetadata())
                        ? tail(neighbor.getText(), 200) : head(neighbor.getText(), 200));
                    ids.add(neighbor.getId());
                }
                SearchHitDto original = hit(anchor, rank, score);
                return new SearchHitDto(original.chunkId(), original.documentId(), original.title(), original.url(),
                    original.section(), original.category(), head(text.toString(), 1200), original.page(), rank,
                    original.vectorScore(), score, ids);
            }
        }
        context.add(anchor);
        context.sort(Comparator.comparingInt(d -> chunkOrder(d.getMetadata())));
        String content = "";
        List<String> sourceIds = new ArrayList<>();
        for (Document chunk : context) {
            String text = chunk.getText();
            if (chunkOrder(chunk.getMetadata()) < chunkOrder(anchor.getMetadata())) text = tail(text, 200);
            if (chunkOrder(chunk.getMetadata()) > chunkOrder(anchor.getMetadata())) text = head(text, 200);
            content = "TABLE_ROW".equals(anchor.getMetadata().get("contentType"))
                ? content + (content.isEmpty() ? "" : "\n") + text
                : joinWithoutOverlap(content, text);
            sourceIds.add(chunk.getId());
        }
        SearchHitDto original = hit(anchor, rank, score);
        return new SearchHitDto(original.chunkId(), original.documentId(), original.title(), original.url(),
            original.section(), original.category(), head(content, 1200), original.page(), rank,
            original.vectorScore(), score, sourceIds);
    }

    private static boolean sameBoundary(Document anchor, Document neighbor) {
        Map<String, Object> a = anchor.getMetadata();
        Map<String, Object> b = neighbor.getMetadata();
        if (!String.valueOf(a.get("documentId")).equals(String.valueOf(b.get("documentId")))) return false;
        if (!String.valueOf(a.get("contentType")).equals(String.valueOf(b.get("contentType")))) return false;
        if (!Objects.equals(a.get("section"), b.get("section"))) return false;
        if (!Objects.equals(a.get("page_number"), b.get("page_number"))) return false;
        if ("TABLE_ROW".equals(a.get("contentType")) && !String.valueOf(a.get("tableIndex")).equals(String.valueOf(b.get("tableIndex")))) return false;
        if ("CELL".equals(a.get("tablePart")) && "HEADER".equals(b.get("tablePart")))
            return Objects.equals(a.get("columnIndex"), b.get("columnIndex"));
        return Math.abs(chunkOrder(a) - chunkOrder(b)) == 1;
    }

    private static int headerScore(String text, String query) {
        String lower = text.toLowerCase(Locale.ROOT);
        int score = 0;
        for (String term : query.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (term.length() > 1 && lower.contains(term)) score++;
        }
        return score;
    }

    private String headerExcerpt(String text, String query) {
        String lower = text.toLowerCase(Locale.ROOT);
        int match = -1;
        for (String term : query.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (term.length() > 1) {
                int found = lower.indexOf(term);
                if (found >= 0 && (match < 0 || found < match)) match = found;
            }
        }
        return head(text.substring(Math.max(0, match - 80)), 200);
    }

    private static int chunkOrder(Map<String, Object> metadata) {
        Object value = metadata.get("chunkOrder");
        return value instanceof Number number ? number.intValue() : value == null ? 0 : Integer.parseInt(value.toString());
    }

    private String head(String text, int limit) {
        if (tokens.estimate(text) <= limit) return text;
        int low = 0, high = text.codePointCount(0, text.length());
        while (low < high) {
            int mid = (low + high + 1) / 2;
            if (tokens.estimate(text.substring(0, text.offsetByCodePoints(0, mid))) <= limit) low = mid;
            else high = mid - 1;
        }
        return text.substring(0, text.offsetByCodePoints(0, low));
    }

    private String tail(String text, int limit) {
        if (tokens.estimate(text) <= limit) return text;
        int low = 0, high = text.codePointCount(0, text.length());
        int total = high;
        while (low < high) {
            int mid = (low + high + 1) / 2;
            if (tokens.estimate(text.substring(text.offsetByCodePoints(0, total - mid))) <= limit) low = mid;
            else high = mid - 1;
        }
        return text.substring(text.offsetByCodePoints(0, total - low));
    }

    private static String joinWithoutOverlap(String before, String after) {
        if (before.isEmpty()) return after;
        int overlap = 0;
        int max = Math.min(before.length(), after.length());
        for (int size = 1; size <= max; size++) {
            if (before.regionMatches(before.length() - size, after, 0, size)) overlap = size;
        }
        return before + (overlap == 0 ? "\n" : "") + after.substring(overlap);
    }

    private static List<SearchHitDto> hits(List<Document> docs) {
        List<SearchHitDto> result = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) result.add(hit(docs.get(i), i + 1, null));
        return result;
    }

    private static SearchHitDto hit(Document doc, int rank, Double rerankerScore) {
        var metadata = doc.getMetadata();
        return new SearchHitDto(doc.getId(), String.valueOf(metadata.getOrDefault("documentId", "")),
            String.valueOf(metadata.getOrDefault("title", "문서")), String.valueOf(metadata.getOrDefault("source", "")),
            String.valueOf(metadata.getOrDefault("section", "")), String.valueOf(metadata.getOrDefault("category", "uncategorized")),
            doc.getText(), metadata.getOrDefault("page_number", metadata.get("start_page_number")), rank,
            doc.getScore(), rerankerScore);
    }
}
