"""Exercise both agents through a running Java server using an isolated test account."""
import argparse
import json
import secrets
import time
import uuid

import httpx


def verify(base):
    with httpx.Client(base_url=base.rstrip("/") + "/api/", timeout=180, trust_env=False) as client:
        def data(method, path, **kwargs):
            response = client.request(method, path, **kwargs)
            response.raise_for_status()
            return response.json()["data"]

        password = secrets.token_urlsafe(18)
        account = data("POST", "auth/register", json=dict(username="agent_" + uuid.uuid4().hex[:12],
                       password=password, confirmPassword=password))
        client.headers["Authorization"] = "Bearer " + account["token"]
        kb = data("POST", "knowledge-bases", json={"name": "Agent 验收资料", "shared": False})["id"]
        home = f"knowledge-bases/{kb}"
        try:
            docs = []
            for name, content in [
                ("旧规范.txt", "旧规范规定，蓝桥项目的备份保留期限为 7 天。"),
                ("新规范.txt", "新规范规定，蓝桥项目的备份保留期限为 30 天。到期后由运维组删除。"),
                ("值班手册.txt", "值班交接在周五下午进行，由当班人员签名。"),
            ]:
                docs.append(data("POST", home + "/documents",
                                 files={"file": (name, content.encode(), "text/plain")})["id"])
            deadline = time.monotonic() + 60
            while True:
                states = [data("GET", f"documents/{d}")["status"] for d in docs]
                if states == ["SUCCESS"] * len(docs):
                    break
                assert "FAILED" not in states and time.monotonic() < deadline, states
                time.sleep(.25)

            def chat(question, session=None, request_id=None):
                params = {"knowledgeBaseId": kb, "question": question, "provider": "python",
                          "requestId": request_id or str(uuid.uuid4())}
                if session:
                    params["sessionId"] = session
                frames = client.post("chat/stream", json=params, timeout=245).raise_for_status().text
                assert "event:done" in frames and "event:error" not in frames, frames
                blocks = frames.replace("\r\n", "\n").split("\n\n")
                fragments = [json.loads(block.split("data:", 1)[1])["text"] for block in blocks
                             if block.startswith("event:message\n")]
                sid = data("GET", "chat/sessions")[0]["id"]
                history = data("GET", f"chat/sessions/{sid}/messages")
                assert "".join(fragments) == history[-1]["content"], "Stream and saved answer differ"
                return sid, history

            first_id = str(uuid.uuid4())
            question = "新规范规定蓝桥项目的备份保留期限是多少天？"
            sid, first = chat(question, request_id=first_id)
            assert first[-1]["mode"] == "PYTHON_AGENT" and "30" in first[-1]["content"], first[-1]
            saved = data("GET", "chat/agent-runs/" + first_id)
            assert saved["state"] == "SUCCEEDED" and saved["messageId"] == first[-1]["id"], saved
            replay_sid, replay = chat(question, request_id=first_id)
            assert replay_sid == sid and [m["id"] for m in replay] == [m["id"] for m in first]
            _, second = chat("那到期后由谁删除？", sid)
            assert len(second) == 4 and "运维组" in second[-1]["content"], second[-1]
            assert docs[1] in [c["documentId"] for c in second[-1]["citations"]]
            print("两轮问答", first[-1]["content"], second[-1]["content"], sep="\n")
            _, refused = chat("火星表面平均气压是多少？", sid)
            assert refused[-1]["mode"] == "INSUFFICIENT_CONTEXT" and not refused[-1]["citations"]
            print("无依据问题已拒答")

            result = data("POST", home + "/analysis", json={"type": "COMPARE", "documentIds": docs,
                          "focus": "备份保留期限"})
            content = result["content"]
            assert result["mode"] == "PYTHON_AGENT" and all(s in content for s in
                ["旧规范", "新规范", "值班手册", "7", "30", "[1]", "[2]", "未找到"]), content
            assert content.count("## ") == 1 and content.startswith("## 备份保留期限"), content
            assert "未找到" in content.split("**值班手册.txt**")[1] and "周五" not in content, content
            saved_result = data("GET", home + "/analysis")[0]
            assert saved_result["content"] == content
            assert saved_result["sources"] == result["sources"] and saved_result["sourceNotice"] == result["sourceNotice"]
            assert all(0 < s["includedCharacters"] <= s["totalCharacters"] for s in result["sources"])
            print("三份资料对比及历史回读", content, sep="\n")
        finally:
            data("DELETE", home)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base_url", help="Dedicated local verification server, e.g. http://127.0.0.1:18261")
    verify(parser.parse_args().base_url)
