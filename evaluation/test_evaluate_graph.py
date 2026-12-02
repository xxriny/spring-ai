import unittest

from evaluate_graph import completion_rank, summarize


class GraphEvaluationTest(unittest.TestCase):
    def test_all_evidence_groups_must_appear_in_a_prefix(self):
        evidence = [{'url': 'https://a', 'phrases': ['alpha']},
                    {'url': 'https://b', 'phrases': ['beta']}]
        hits = [{'url': 'https://a', 'text': 'alpha'},
                {'url': 'https://b', 'text': 'beta'}]
        self.assertEqual(2, completion_rank(hits, evidence))
        self.assertIsNone(completion_rank(hits[:1], evidence))
        self.assertEqual(0.5, summarize([{'searchMs': 10, 'ranks':
                                          {stage: 2 for stage in ('candidates', 'reranked', 'passages')}}])
                         ['passages']['mrr'])


if __name__ == '__main__':
    unittest.main()
