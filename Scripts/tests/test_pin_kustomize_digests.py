"""Unit tests for Scripts/pin-kustomize-digests.py."""

import importlib.util
from pathlib import Path
import unittest


def _load_module():
    location = Path(__file__).resolve().parents[1] / "pin-kustomize-digests.py"
    spec = importlib.util.spec_from_file_location("pin_kustomize_digests", location)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


pinner = _load_module()
DIGEST_A = "sha256:" + "a" * 64
DIGEST_B = "sha256:" + "b" * 64

SAMPLE_KUSTOMIZATION = """apiVersion: kustomize.config.k8s.io/v1beta1
kind: Kustomization

images:
  # Frontend
  - name: ghcr.io/bytser-com/essers_mapping/frontend
    newTag: v1.0.0

  # Runtime
  - name: ghcr.io/bytser-com/essers_mapping/runtime-backend
    digest: sha256:0000000000000000000000000000000000000000000000000000000000000000
"""


class PinKustomizeDigestsTests(unittest.TestCase):
    def test_replaces_new_tag_and_existing_digest(self):
        updated = pinner.pin_digests_in_text(
            SAMPLE_KUSTOMIZATION,
            {
                "ghcr.io/bytser-com/essers_mapping/frontend": DIGEST_A,
                "ghcr.io/bytser-com/essers_mapping/runtime-backend": DIGEST_B,
            },
        )
        self.assertIn(f"    digest: {DIGEST_A}\n", updated)
        self.assertIn(f"    digest: {DIGEST_B}\n", updated)
        self.assertNotIn("newTag: v1.0.0", updated)
        self.assertIn("# Frontend", updated)

    def test_rejects_invalid_digest(self):
        with self.assertRaises(ValueError):
            pinner.parse_assignments(["ghcr.io/bytser-com/essers_mapping/frontend=latest"])

    def test_rejects_unknown_image(self):
        with self.assertRaises(ValueError):
            pinner.pin_digests_in_text(
                SAMPLE_KUSTOMIZATION,
                {"ghcr.io/bytser-com/essers_mapping/does-not-exist": DIGEST_A},
            )


if __name__ == "__main__":
    unittest.main()
