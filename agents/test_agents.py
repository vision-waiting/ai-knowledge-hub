import unittest
from unittest.mock import AsyncMock, patch
from uuid import uuid4
import json
import httpx

from service import app, Evidence, validate_claims, finish_qa, Decision, Claim


class GroundingTests(unittest.TestCase):
    def setUp(self):
        self.sources = [Evidence(index=1, document=10, text="保留期限为七天。"),
                        Evidence(index=2, document=20, text="保留期限为三十天。")]

    def test_quote_from_wrong_document_is_rejected(self):
        claim = Claim(index=2, quote="保留期限为三十天。", statement="三十天")
        with self.assertRaises(ValueError):
            validate_claims([claim], self.sources, document=10)

    def test_fabricated_quote_is_rejected(self):
        claim = Claim(index=1, quote="永久保留", statement="永久")
        with self.assertRaises(ValueError):
            validate_claims([claim], self.sources)

    def test_search_budget_stops_after_one_retry(self):
        step = Decision(action="search", query="保留期限", claims=[])
        self.assertEqual(finish_qa(step, self.sources, 0)["action"], "search")
        self.assertEqual(finish_qa(step, self.sources, 1)["action"], "refuse")


class WireTests(unittest.IsolatedAsyncioTestCase):
    async def test_run_stream_has_ordered_frames_and_explicit_terminal(self):
        run = str(uuid4())
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
            with patch("service.question_agent", new=AsyncMock(return_value={"action": "refuse", "claims": []})):
                response = await client.post("/v1/qa", json={"runId": run, "question": "问题",
                    "sources": [], "history": [], "attempt": 1})
        self.assertTrue(response.headers["content-type"].startswith("application/x-ndjson"))
        frames = [json.loads(line) for line in response.text.splitlines()]
        self.assertEqual([e["type"] for e in frames], ["status", "result", "done"])
        self.assertEqual([e["seq"] for e in frames], [0, 1, 2])
        self.assertTrue(all(e["runId"] == run for e in frames))
