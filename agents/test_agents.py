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
    async def test_model_read_timeout_does_not_cut_short_the_run(self):
        from service import Question, events
        async def inspect_budget(client, run):
            self.assertGreaterEqual(client.timeout.read, run.timeoutMs / 1000)
            return {"action": "refuse"}
        run = Question(runId=uuid4(), question="问题", sources=[], history=[], attempt=0, timeoutMs=100000)
        frames = [json.loads(frame) async for frame in events(run, inspect_budget)]
        self.assertEqual(frames[-1]["type"], "done")

    async def test_comparison_reports_only_read_prefixes_and_expands_the_missing_document(self):
        from service import Comparison, comparison_agent, ColumnEvidence, Cell
        sources = [Evidence(index=i + 1, document=i // 4 + 1, text="文" * 800) for i in range(8)]
        run = Comparison(runId=uuid4(), focus="期限", sources=sources, documents={1: "A", 2: "B"})
        first = ColumnEvidence(cells=[Cell(document=1, claims=[Claim(statement="有", quote="文", index=1)])])
        with patch("service.infer", new=AsyncMock(side_effect=[first, ColumnEvidence(cells=[])])):
            result = await comparison_agent(None, run)
        self.assertEqual(result.get("readLengths"), [600, 600, 600, 0, 800, 800, 800, 800])

    async def test_budget_cancels_slow_inference(self):
        import asyncio
        from service import Question, events
        async def slow(client, run):
            await asyncio.sleep(.15)
            return {"action": "refuse"}
        run = Question(runId=uuid4(), question="问题", sources=[], history=[], attempt=1, timeoutMs=10)
        frames = [json.loads(frame) async for frame in events(run, slow)]
        self.assertEqual([frame["type"] for frame in frames], ["status", "error"])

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
