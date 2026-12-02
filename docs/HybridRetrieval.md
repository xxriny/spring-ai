# 하이브리드 검색 명세 (v0.1.0)

## API와 권한

실행 중인 명세는 인증 후 `/v3/api-docs`(JSON) 또는 `/swagger-ui.html`(Swagger UI)에서 확인할 수 있다. 전체 엔드포인트·DTO·오류 계약은 [HTTP API 계약](ApiContract.md)에, 아래에는 검색 단계와 평가 기준을 정리한다.

`GET /api/search?query=<질문>&scope=SHARED|PRIVATE`는 HTTP Basic 인증이 필요하다. `scope` 기본값은 `SHARED`이며 `PRIVATE`의 소유자는 요청자가 지정할 수 없고 인증 주체로 결정한다. 질문은 공백만 있는 문자열을 허용하지 않으며 길이는 1~4,000자다. 잘못된 질문·범위는 `400 {"error":"..."}`, 인증 실패는 `401`, 리랭커 장애는 `503 {"error":"리랭커를 사용할 수 없습니다."}`다. 응답 헤더 `X-Trace-Id`에는 요청 UUID를 돌려준다.

응답의 다섯 배열은 모두 순위가 높은 순이다.

| 필드 | 의미 | 최대 건수 |
| --- | --- | ---: |
| `vectorCandidates` | 코사인 유사도 0.3 이상인 pgvector 결과 | 10 |
| `bm25Candidates` | `pg_search` BM25 결과 | 10 |
| `candidates` | 청크 ID로 합치고 RRF(k=60) 점수 순으로 정렬한 후보. 로컬 그래프 실험을 켜면 공용 관계 근거 최대 2건을 포함 | 로컬 10, GCP 5 |
| `reranked` | 같은 후보를 Qwen 점수 순으로 정렬 | 로컬 10, GCP 5 |
| `passages` | 재정렬 상위 3개 앵커와 같은 문서·페이지의 인접 청크를 추출식으로 압축한 근거 | 3 |

각 항목은 `chunkId`, `documentId`, `title`, `url`, `section`, `category`, `text`, `page`, `rank`, `vectorScore`, `rerankerScore`, `sourceChunkIds`를 가진다. `vectorScore`는 벡터 검색에서 온 경우에만 있고, `rerankerScore`는 `reranked`와 `passages`에만 있다. BM25 점수와 RRF 점수는 현재 응답에 노출하지 않는다. `sourceChunkIds`는 passage 구성에 사용한 청크 ID 목록이다. 검색 결과가 없으면 모든 배열이 비고 리랭커를 호출하지 않는다.

`POST /api/conversations/{id}/messages`의 요청은 `{"text":"질문"}`이며, 대화의 범위와 소유권으로 검색한 **최종 `passages`**를 Ollama `qwen3.5:9b` 답변의 근거로 사용한다. 이전 메시지가 있으면 생성 모델이 후속 질문을 독립 검색어로 바꾼다. JDBC chat memory는 이전 대화 저장을 담당한다. 검색 후보가 없으면 근거 없음 답변을 저장한다. 리랭커 장애나 생성 모델 Bean 부재는 `503`이며 Ollama 호출 장애는 현재 서버 오류로 전파된다. MultiQueryExpander와 모델 기반 압축은 아직 연결하지 않았다. 독립 검색 API는 질문 원문 하나만 사용한다.

`POST /api/conversations/{id}/messages/stream`은 같은 인증·소유권·범위와 `{"text":"질문"}` 요청을 사용하고, `200 application/x-ndjson`으로 한 줄에 JSON 이벤트 하나를 전송한다. 첫 이벤트는 `{"type":"sources","text":null,"sources":[...]}`, 이후 생성된 글자마다 `{"type":"delta","text":"...","sources":null}`, 저장이 끝난 마지막 이벤트는 `{"type":"done","text":null,"sources":null}`이다. 출처 배열은 기존 `SourceDto` 형식이다. 근거가 없으면 같은 형식으로 근거 없음 문구를 보낸다. 완료 전 연결이 끊기거나 생성이 실패하면 `done`이 없고 화면용 답변은 저장하지 않는다. 화면은 NDJSON과 JSON을 모두 수락해 스트림 시작 전 `400`·`401`·`503` 오류 본문을 표시한다. 시작 뒤 오류는 HTTP 상태를 바꿀 수 없으므로 클라이언트가 `done` 누락을 실패로 처리한다. 기존 JSON 질문 API도 유지한다.

## 검색 순서

1. 인증 범위로 pgvector Top-10(유사도 기준 0.3)과 BM25 Top-10을 각각 검색한다. `0.3`은 BM25·RRF·Qwen 점수에 적용하지 않는다.
2. 청크 ID가 같은 결과는 하나로 합친다. 각 목록의 1부터 시작하는 순위에 `1/(60+rank)`를 부여하고 합한 RRF 순위 상위 10개를 로컬에서, 상위 5개를 GCP에서 Qwen에 전달한다. 로컬에서 `app.graph.enabled=true`를 설정한 공용 검색은 RRF 상위 3개 청크에서 최대 2홉까지 관계를 따라 가까운 근거 20개를 읽고, 질문 단어가 본문에 많이 나타나는 순서로 최대 2건을 골라 기존 후보 상한 안에 넣는다. 개인 문서 검색과 기본 설정(`false`)은 그래프를 조회하지 않는다. 이 실험은 RRF 순위의 아래쪽 후보를 관계 근거로 바꿀 수 있다. GCP 제한은 CPU 리랭커의 지연 시간을 줄이기 위한 것이며 16문항 검색 품질은 재측정 전까지 미검증이다. 현재 로컬 리랭커는 macOS Metal 충돌을 피하려고 CPU에서 각 입력을 최대 256토큰으로 잘라 점수를 계산한다. 본문 청크는 최대 800토큰이므로 뒷부분에만 있는 근거가 순위에서 불리할 수 있다.
3. Qwen이 준 점수로 정렬하고 상위 3개 앵커의 앞뒤 `chunkOrder` 청크를 조회한다. 이웃 청크는 같은 `documentId`, `contentType`, PDF 페이지, HTML 섹션이어야 하며 표 행은 `tableIndex`도 같아야 한다. 긴 표 셀에는 같은 `columnIndex`의 제목 조각도 조회한다. SQL에서 같은 범위와 소유자만 조회한다.
4. 이웃 청크는 각 최대 200토큰으로 자른다. 본문 청크는 오버랩을 제거하고, Markdown 표 행은 행 경계를 유지하도록 줄바꿈으로 잇는다. 긴 표 셀은 질문 단어와 가장 많이 겹치는 제목 조각의 최대 200토큰을 셀 뒤에 둔다. 최종 passage는 1,200토큰, 3개 passage의 총합은 3,600토큰으로 제한한다. 이는 결정적 추출식 절단이며 생성 모델의 요약은 아니다.

구조화 로그에는 `traceId`, 범위, 각 단계의 건수와 소요 시간(`graphCount`, `graphMs` 포함)만 기록한다. 질문, 문서 본문, 인증값은 기록하지 않는다.

## 데이터 모델·색인

`knowledge_document(id, scope, owner_id, title, category, source_url, stored_path, sha256, status, created_at, updated_at)`가 문서 카탈로그다. `knowledge_chunk(document_id, chunk_id)`는 문서와 검색 청크의 관계이며 문서 삭제 시 같이 삭제된다. Spring AI가 관리하는 `vector_store(id, content, metadata, embedding)`는 검색 본문·JSON 메타데이터·1536차원 임베딩을 저장한다. 로컬은 Ollama `qwen3-embedding:8b`, GCP 프로필은 Vertex AI `gemini-embedding-001`을 쓰고 각 환경의 DB를 분리한다. 이 테이블에 pgvector HNSW 인덱스와 `vector_store_bm25_idx` (`USING paradedb (id, content)`)가 있다. 앱 시작 시 `pg_search` 확장과 BM25 인덱스를 생성하므로 기존 행도 색인된다. 문서 등록·갱신·삭제는 기존 VectorStore 저장 경로를 따른다. 모델이 다른 기존 1536차원 벡터는 서로 검색할 수 없으므로 `embeddingModel`이 현재 값과 다른 행이 있으면 시작을 중단한다.

메타데이터에는 `documentId`, `scope`, `ownerId`, `title`, `source`, `category`, `chunkOrder`, `embeddingModel`이 들어간다. `embeddingModel`은 로컬에서 `qwen3-embedding:8b/1536`, GCP 프로필에서 `gemini-embedding-001/1536`이다. `PRIVATE`의 `ownerId`는 인증 계정이며 `SHARED`는 공용이다. PDF에는 `page_number`, `contentType=BODY|TABLE_ROW`, 표 행에는 `tableIndex`, `rowIndex`, `tableExtractionStatus`가 추가된다. 긴 표 열 제목은 페이지·표·열마다 한 번만 색인하고, 제목·셀 청크에 `columnIndex`와 `tablePart=HEADER|CELL`을 붙인다. 벡터 필터와 BM25·이웃·제목 청크 SQL에서 모두 `scope`와 `ownerId`를 제한한다. DB 전환과 복구 절차는 [로컬 런북](../runbooks/SpringRagLocalV0_1_0.md), GCP 신규 색인 절차는 [GCP 런북](../runbooks/SpringRagGcpV0_1_0.md)을 따른다.

HTML 수집에서는 선택한 블록 요소의 중첩 자식 텍스트를 다시 읽지 않고, 같은 HTML 문서 안에서 `section` 제목과 본문이 모두 동일한 절은 한 번만 색인한다. 내용이 다른 동명 절은 유지한다. 기존 색인에는 자동 적용되지 않는다.

### 로컬 GraphRAG 실험 색인

`graph_relation(id, document_id, evidence_chunk_id, source_key, predicate, target_key, evidence_quote, extractor_model, created_at)`는 공용 문서 청크에서 추출한 관계를 저장한다. `document_id`와 `evidence_chunk_id`는 `knowledge_chunk`를 함께 참조하며, 문서를 갱신·삭제하면 관계가 자동으로 삭제된다. 추출 모델은 로컬 Ollama `qwen3.5:9b`이고 모델 ID와 프롬프트 버전(`/graph-v1`)을 각 관계에 남긴다. 출처 인용문은 실제 청크의 연속 문자열이어야 하며, 인용문이 전부 검증에 실패하거나 모델이 빈 목록을 반환하면 기존 그래프를 유지한다. 개인 문서는 구축 대상이 아니고 검색 확장에도 사용하지 않는다. 엔터티 이름은 NFKC·소문자로 맞추며 허용 관계는 `USES`, `DEPENDS_ON`, `PROVIDES`, `CONFIGURES`, `STORES`, `RELATED_TO`다. 이는 원문 근거가 있는 작은 관계 그래프 실험이며, 커뮤니티 요약이나 전체 문서 그래프 구축은 포함하지 않는다.

그래프 구축은 로컬 프로필에서 대상 문서 UUID를 명시해 앱을 시작할 때만 수행한다. 최대 청크 수를 넘으면 Ollama를 호출하기 전에 중단한다. 기본 검색은 그래프를 사용하지 않는다. 실행과 복구는 [로컬 런북](../runbooks/SpringRagLocalV0_1_0.md)의 GraphRAG 절차를 따른다.

인용문 검사는 원문에 해당 문자열이 실제로 있는지만 확인한다. 그 문장이 관계를 의미상 뒷받침하는지, 같은 이름이 다른 개체를 뜻하지 않는지는 자동 검증하지 못한다. 그래프를 켜기 전에 추출 관계를 표본 검토하고 6문항의 근거·지연 결과를 비교해야 한다.

## 평가

`evaluation/questions.json`의 공식 Spring AI 문서 4쪽·질문 16개에 대해 `vectorCandidates`, `bm25Candidates`, `candidates`, `reranked`, `passages` 각각 문서·근거 문구 Hit@1/3/5/10과 MRR을 동일한 기대 URL·문구 기준으로 산출한다. `python3 evaluation/evaluate.py`는 입력 검사만 수행하고 품질은 **미측정**으로 표시한다. 실제 수집·검색 `--execute`는 로컬 Ollama 임베딩을 사용한다. 결과는 `evaluation/results/<UTC>/`에 저장하며 오류 사례는 성공 지표에서 제외한다.

최초 로컬 실측과 누락 사례는 [2026-10-23 평가 기록](LocalRetrievalEvaluation2026-10-23.md)에, HTML 중복 제거 후 재색인한 결과는 [2026-10-26 To-Be 평가](LocalRetrievalEvaluation2026-10-26-ToBe.md)에 정리했다.

이후 검색 품질 변경 기준은 [ADR 0001](adr/0001-measure-retrieval-before-tuning.md)을 따른다.

그래프 실험용 [6문항](../evaluation/graph_questions.json)은 두 개 이상의 근거 조건을 요구한다. `evaluation/evaluate_graph.py`는 기존 공식 문서 색인에 대해 후보·재정렬·최종 passage가 모든 조건을 충족하는 첫 순위, Hit@3, MRR, 검색 지연을 측정한다. 기본 16문항 평가와 분리해 그래프 비활성/활성 두 번 실행한다. 이 스크립트는 문서 수집과 답변 생성을 하지 않는다. 그래프 추출과 6문항의 실측 품질은 아직 미검증이다.
`summary.json`의 분모는 HTTP 오류가 없는 질문 수이며 오류 건수는 별도 `errors`로 남긴다. `meanSearchMs`는 클라이언트에서 본 HTTP 왕복 시간이다. 답변 사실성·인용 구조와 서버 내부 단계 지연은 이 스크립트만으로 판정하지 않는다.
