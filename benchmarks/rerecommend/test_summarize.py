import unittest
from summarize import percentile, summarize


class SummaryTest(unittest.TestCase):
    def test_nearest_rank_percentile(self):
        self.assertEqual(percentile(list(range(1, 101)), .95), 95)

    def test_failed_and_warmup_requests_are_not_success_samples(self):
        base = dict(mode='async', round='1', warmup='false', http_status='204',
                    response_ms='12', completion_ms='3020', handoff_ms='3', ai_ms='3000',
                    dispatch_lag_ms='1', candidates='10', error='')
        rows = [base, dict(base, http_status='500', completion_ms='-1', error='result_timeout;'),
                dict(base, warmup='true', response_ms='999')]
        result = summarize(rows)[0]
        self.assertEqual(result['requests'], 2)
        self.assertEqual(result['valid'], 1)
        self.assertEqual(result['http_failed'], 1)
        self.assertEqual(result['incomplete'], 1)
        self.assertEqual(result['response_p95_ms'], 12)


if __name__ == '__main__':
    unittest.main()
