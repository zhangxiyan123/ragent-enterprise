"""Same-Chat judge transport is verified offline with HTTP stubs, never live model calls."""
import io
import json
import unittest
import urllib.error
from unittest.mock import patch

from scripts.ragent_eval.judge import (JudgeError, OpenAICompatibleJudge,
                                      PROMPT_SHA256, PROMPT_VERSION, SYSTEM_PROMPT)


class FakeResponse(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *args):
        self.close()


class JudgeTests(unittest.TestCase):
    def test_http_payload_pins_prompt_model_and_structure(self):
        judge = OpenAICompatibleJudge("https://fixture.invalid/v1", "fixture-model", "secret")
        response = FakeResponse(json.dumps({"choices": [{"message": {"content": '{"facts":[]}'}}]}).encode())
        with patch("scripts.ragent_eval.judge._OPENER.open", return_value=response) as transport:
            self.assertEqual(judge.evaluate({"answer": "20000元", "raw": "2万元"}), {"facts": []})
        request = transport.call_args.args[0]
        self.assertEqual(request.full_url, "https://fixture.invalid/v1/chat/completions")
        payload = json.loads(request.data)
        self.assertEqual(payload["model"], "fixture-model")
        self.assertEqual(payload["temperature"], 0)
        self.assertEqual(payload["response_format"], {"type": "json_object"})
        self.assertEqual(payload["messages"][0]["content"], SYSTEM_PROMPT)
        self.assertNotIn("secret", json.dumps(judge.configuration))
        self.assertEqual(judge.configuration["prompt_version"], PROMPT_VERSION)
        self.assertEqual(judge.configuration["prompt_sha256"], PROMPT_SHA256)

    def test_non_json_or_wrong_outer_schema_fails(self):
        for content in ["```json\n{}\n```", "[]", "not json"]:
            response = FakeResponse(json.dumps({"choices": [{"message": {"content": content}}]}).encode())
            with patch("scripts.ragent_eval.judge._OPENER.open", return_value=response):
                with self.assertRaises(JudgeError):
                    OpenAICompatibleJudge("https://fixture.invalid/v1", "fixture").evaluate({})

    def test_http_error_does_not_persist_provider_body_or_key(self):
        error = urllib.error.HTTPError("url", 401, "secret-key", {}, None)
        with patch("scripts.ragent_eval.judge._OPENER.open", side_effect=error):
            with self.assertRaisesRegex(JudgeError, "judge HTTP 401") as caught:
                OpenAICompatibleJudge("https://fixture.invalid/v1", "fixture", "secret-key").evaluate({})
        self.assertNotIn("secret-key", str(caught.exception))

    def test_timeout_is_explicit_failure(self):
        with patch("scripts.ragent_eval.judge._OPENER.open", side_effect=TimeoutError()):
            with self.assertRaisesRegex(JudgeError, "TimeoutError"):
                OpenAICompatibleJudge("https://fixture.invalid/v1", "fixture").evaluate({})

    def test_unsafe_urls_rejected_before_network_or_report(self):
        for url in ["https://user:secret@fixture.invalid/v1", "https://fixture.invalid/v1?token=secret",
                    "https://fixture.invalid/v1#secret", "http://fixture.invalid/v1", "file:///secret"]:
            with self.subTest(url=url), patch("scripts.ragent_eval.judge._OPENER.open") as transport:
                with self.assertRaises(ValueError):
                    OpenAICompatibleJudge(url, "fixture").evaluate({})
                transport.assert_not_called()

    def test_loopback_http_allowed(self):
        for url in ["http://localhost:1234/v1", "http://127.0.0.1:1234/v1", "http://[::1]:1234/v1"]:
            self.assertEqual(OpenAICompatibleJudge(url, "fixture").configuration["base_url"], url)

    def test_redirect_handler_refuses_to_forward_gold_or_key(self):
        from scripts.ragent_eval.judge import NoRedirect
        import urllib.request
        req = urllib.request.Request("https://fixture.invalid/v1", headers={"Authorization": "Bearer secret"})
        with self.assertRaises(urllib.error.HTTPError):
            NoRedirect().redirect_request(req, None, 302, "redirect", {}, "https://other.invalid")


if __name__ == "__main__":
    unittest.main()
