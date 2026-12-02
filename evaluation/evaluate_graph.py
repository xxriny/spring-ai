"""Opt-in local search comparison for relation questions; no ingestion or generation calls."""

import argparse
import datetime as dt
import json
import os
import time
from pathlib import Path
from urllib.parse import urlencode

from evaluate import request


QUESTIONS = Path(__file__).with_name('graph_questions.json')
STAGES = ('candidates', 'reranked', 'passages')


def completion_rank(hits, evidence):
    """Return the first prefix containing all distinct evidence requirements."""
    ranks = []
    for requirement in evidence:
        rank = next((i for i, hit in enumerate(hits, 1)
                     if hit.get('url') == requirement['url']
                     and any(phrase.casefold() in hit.get('text', '').casefold()
                             for phrase in requirement['phrases'])), None)
        if rank is None:
            return None
        ranks.append(rank)
    return max(ranks)


def summarize(records):
    result = {'n': len(records), 'errors': sum('error' in row for row in records)}
    successful = [row for row in records if 'error' not in row]
    for stage in STAGES:
        ranks = [row['ranks'][stage] for row in successful]
        result[stage] = {'hit@3': sum(rank is not None and rank <= 3 for rank in ranks) / len(successful)
                         if successful else 0,
                         'mrr': sum(1 / rank for rank in ranks if rank is not None) / len(successful)
                         if successful else 0}
    result['meanSearchMs'] = sum(row['searchMs'] for row in successful) / len(successful) if successful else None
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--execute', action='store_true', help='run six searches against the local app')
    parser.add_argument('--variant', choices=('baseline', 'graph'), required=True)
    parser.add_argument('--base-url', default='http://127.0.0.1:8080')
    parser.add_argument('--embedding-model', default='qwen3-embedding:8b/1536')
    parser.add_argument('--chat-model', default='qwen3.5:9b')
    args = parser.parse_args()
    questions = json.loads(QUESTIONS.read_text())
    if len(questions) != 6 or len({q['id'] for q in questions}) != 6 or any(
        not q['query'].strip() or len(q['evidence']) < 2 or any(
            not e['url'].startswith('https://') or not e['phrases'] for e in q['evidence'])
        for q in questions):
        parser.error('invalid graph question fixture')
    if not args.execute:
        print(json.dumps({'variant': args.variant, 'questions': len(questions), 'quality': '미측정'}, ensure_ascii=False))
        return
    if args.base_url not in ('http://127.0.0.1:8080', 'http://localhost:8080'):
        parser.error('graph pilot only accepts a local app on port 8080')
    password = os.environ.get('EVAL_ADMIN_PASSWORD')
    if not password:
        parser.error('EVAL_ADMIN_PASSWORD is required for --execute')
    now = dt.datetime.now(dt.timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    output = Path(__file__).parent / 'results' / f'graph-{args.variant}-{now}'
    output.mkdir(parents=True, exist_ok=False)
    metadata = {'variantDeclaredByOperator': args.variant, 'embeddingModel': args.embedding_model,
                'chatModel': args.chat_model, 'rerankerModel': 'Qwen/Qwen3-Reranker-0.6B',
                'questionCount': len(questions), 'ingestionPerformed': False, 'generationPerformed': False}
    (output / 'config.json').write_text(json.dumps(metadata, ensure_ascii=False, indent=2))
    records = []
    with (output / 'search.jsonl').open('w') as raw:
        for question in questions:
            started = time.perf_counter()
            try:
                path = '/api/search?' + urlencode({'query': question['query'], 'scope': 'SHARED'})
                response = request(args.base_url, path, password)
                record = {'id': question['id'], 'searchMs': round((time.perf_counter() - started) * 1000),
                          'ranks': {stage: completion_rank(response.get(stage, []), question['evidence'])
                                    for stage in STAGES}, 'response': response}
            except Exception as error:
                record = {'id': question['id'], 'error': str(error)}
            records.append(record)
            raw.write(json.dumps(record, ensure_ascii=False) + '\n')
            raw.flush()
    report = summarize(records)
    (output / 'summary.json').write_text(json.dumps(report, ensure_ascii=False, indent=2))
    print(json.dumps({'output': str(output), 'summary': report}, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
