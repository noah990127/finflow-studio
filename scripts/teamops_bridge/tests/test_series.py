"""Local Ed25519 interoperability and fail-closed checks for the enterprise signer."""
from base64 import urlsafe_b64decode
from hashlib import sha256
from importlib.util import find_spec
import json
import traceback
import unittest

from teamops_bridge import BridgeError, transcript_fields
from teamops_bridge.series import sign_series


def decode(part):
    return urlsafe_b64decode(part + "=" * (-len(part) % 4))


class SeriesSignerTests(unittest.TestCase):
    def setUp(self):
        self.fields = dict(tenant="dept", host="mgr", job_id="job-1", meeting_id="m1",
                           series_id="s1", held_at="2026-11-04T10:00:00+08:00", title="周会",
                           transcript="\ufeff会议纪要\r\n\r\n主持人：李四跟进接口联调。\r\n",
                           participants=["peer"], verified_host_lines=[3])

    @unittest.skipUnless(find_spec("cryptography"), "cryptography required for Ed25519 round trip")
    def test_real_ed25519_covers_first_component_and_binding(self):
        from cryptography.exceptions import InvalidSignature
        from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

        key = Ed25519PrivateKey.generate()
        token = sign_series(sign=key.sign, **self.fields)
        self.assertRegex(token, r"^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]{86}$")
        payload, signature = token.split(".")
        key.public_key().verify(decode(signature), payload.encode("ascii"))
        for wrong in (decode(payload), payload.encode("ascii") + b"="):
            with self.assertRaises(InvalidSignature):
                key.public_key().verify(decode(signature), wrong)
        self.assertNotIn("李四", decode(payload).decode())
        self.assertEqual(json.loads(decode(payload)), dict(
            version=1, tenant="dept", host="mgr", jobId="job-1", meetingId="m1",
            seriesId="s1", heldAt=self.fields["held_at"], title="周会",
            transcriptSha256=sha256(self.fields["transcript"].encode()).hexdigest(),
            participants=["peer"], verifiedHostLines=[3]))
        for change in ({"job_id": "job-2"}, {"transcript": self.fields["transcript"].strip()},
                       {"participants": ["other"]}, {"series_id": "s2"}):
            self.assertNotEqual(token, sign_series(sign=key.sign, **(self.fields | change)))

    @unittest.skipUnless(find_spec("cryptography"), "cryptography required for Ed25519 round trip")
    def test_matching_transcript_fields_and_exact_size_limit(self):
        from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

        key = Ed25519PrivateKey.generate()
        spoken = transcript_fields("E1", [(None, "主持人：没有核实。"), ("E1", "\r\n确认。")])
        self.fields.update(transcript=spoken["transcript"], verified_host_lines=spoken["verifiedHostLines"],
                           held_at="2026-11-04T02:00:00.123456789Z")
        token = sign_series(sign=key.sign, **self.fields)
        self.assertEqual(json.loads(decode(token.split(".")[0]))["verifiedHostLines"], [3])
        self.fields.update(transcript="😀" * 30_000, verified_host_lines=[1], title="😀" * 100)
        self.assertTrue(sign_series(sign=key.sign, **self.fields))

    @unittest.skipUnless(find_spec("cryptography"), "cryptography required for Ed25519 round trip")
    def test_version_two_only_for_disjoint_verified_speakers_and_project(self):
        from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

        key = Ed25519PrivateKey.generate()
        event = transcript_fields("e1", [(None, "leader：未知"), ("e2", "\r\n请张三跟进成本。")],
                                  speaker_employee_ids=["e2"])
        self.assertEqual(event["verifiedSpeakerLines"], {"e2": [3]})
        self.fields.update(transcript=event["transcript"], participants=["leader", "peer"], verified_host_lines=[],
                           verified_speaker_lines={"leader": [3]}, project_id="p1")
        payload, signature = sign_series(sign=key.sign, **self.fields).split(".")
        key.public_key().verify(decode(signature), payload.encode("ascii"))
        data = json.loads(decode(payload))
        self.assertEqual(data["version"], 2)
        self.assertEqual(data["projectId"], "p1")
        self.assertEqual(data["verifiedSpeakerLines"], {"leader": [3]})
        for bad in ({"project_id": None}, {"verified_host_lines": [3]}, {"verified_speaker_lines": {}},
                    {"verified_speaker_lines": {"peer": [1], "leader": [1]}}, {"verified_speaker_lines": {"mgr": [1]}},
                    {"verified_speaker_lines": {"other": [1]}}, {"verified_speaker_lines": {"peer": [True]}},
                    {"verified_speaker_lines": {"peer": [2]}}):
            with self.assertRaises(BridgeError):
                sign_series(sign=key.sign, **(self.fields | bad))

    def test_reject_malformed_values_before_signing(self):
        calls = []

        def count(data):
            calls.append(len(data))

        cases = {
            "tenant": [None, "", "bad/tenant"], "host": ["", "mgr ", "A" * 65],
            "job_id": ["", "job\n1", False], "meeting_id": [".", "a/b", 1], "series_id": ["..", "s" * 129],
            "held_at": ["2026-02-29T13:14:15Z", "2026-02-28T13:14:15", "2026-02-28T13:14:15+18:01",
                        "2026-02-28T13:14:15.1234567890Z", None],
            "title": ["😀" * 101, "x\r", " ", "\ud800"],
            "transcript": ["", "  ", "\ufeff\r\n", "x\0y", "😀" * 30_000 + "\r\n\r\nz", "x\n\ny\udc00"],
            "verified_host_lines": [[], [0], [2], [4], [5], [3, 3], [True], [3.0], ["3"], [[3]],
                                    [None], [3] * 5001, "1", None],
            "participants": [[], "peer", [None], [1], ["peer"] * 2, ["名字"], ["a/b"], ["p "],
                             ["p" + str(i) for i in range(1001)], ["p" * 60 + str(i) for i in range(1000)]],
        }
        for field, values in cases.items():
            for i, value in enumerate(values):
                with self.subTest(field=field, index=i), self.assertRaises(BridgeError):
                    sign_series(sign=count, **(self.fields | {field: value}))
        self.assertEqual(len(calls), 0)

    def test_reject_invalid_signer_and_sanitize_provider_errors(self):
        def provider(data):
            raise RuntimeError("private-provider-detail")

        for sign in (None, provider, lambda _: b"x" * 63, lambda _: "x" * 64, lambda _: None):
            with self.assertRaises(BridgeError) as error:
                sign_series(sign=sign, **self.fields)
            rendered = "".join(traceback.format_exception(error.exception))
            self.assertNotIn("private-provider-detail", rendered)
            self.assertNotIn("李四", rendered)
