"""Unit tests for Scripts/update-deploy-badge.py (no network calls)."""

import importlib.util
from pathlib import Path
import unittest


def _load_module():
    location = Path(__file__).resolve().parents[1] / "update-deploy-badge.py"
    spec = importlib.util.spec_from_file_location("update_deploy_badge", location)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


badge = _load_module()


class UpdateDeployBadgeTests(unittest.TestCase):
    def test_build_badge_payload_for_production_digest(self):
        filename, payload = badge.build_badge_payload(
            deployment="frontend",
            deploy_env="production",
            image="ghcr.io/bytser-com/essers_mapping/frontend@sha256:8f81ae258d89bc1a1997b649f46cda09",
            source_sha="55123514e2752cc95404ebd429e69cef126e61b0",
        )
        self.assertEqual(filename, "frontend-production.json")
        self.assertEqual(payload["schemaVersion"], 1)
        self.assertEqual(payload["label"], "frontend (production)")
        self.assertEqual(payload["message"], "5512351 · sha256:8f81ae2")
        self.assertEqual(payload["color"], "brightgreen")

    def test_build_badge_payload_for_testing(self):
        filename, payload = badge.build_badge_payload(
            deployment="mapping-proposal",
            deploy_env="testing",
            image="ghcr.io/bytser-com/essers_mapping/mapping-proposal@sha256:abcdef1234567890",
            source_sha="ac40575abcdef",
        )
        self.assertEqual(filename, "mapping-proposal-testing.json")
        self.assertEqual(payload["color"], "blue")
        self.assertEqual(payload["message"], "ac40575 · sha256:abcdef1")

    def test_rejects_unknown_environment(self):
        with self.assertRaises(ValueError):
            badge.build_badge_payload("frontend", "staging", "img@sha256:1234567", "abcdef1")

    def test_main_skips_cleanly_without_gist_config(self):
        rc = badge.main({"DEPLOYMENT": "frontend", "DEPLOY_ENV": "testing", "IMAGE": "img", "SOURCE_SHA": "abc"})
        self.assertEqual(rc, 0)


if __name__ == "__main__":
    unittest.main()
