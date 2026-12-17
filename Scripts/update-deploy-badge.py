#!/usr/bin/env python3
"""Update a Shields.io endpoint JSON file inside a GitHub Gist after a CD rollout."""

from __future__ import annotations

import json
import os
import sys
import urllib.error
import urllib.request


def build_badge_payload(deployment: str, deploy_env: str, image: str, source_sha: str) -> tuple[str, dict]:
    """Return (gist_filename, shields_endpoint_payload) for a deployed service."""
    env_key = deploy_env.strip().lower()
    if env_key not in {"testing", "production"}:
        raise ValueError(f"Unsupported DEPLOY_ENV: {deploy_env!r}")

    short_sha = source_sha.strip()[:7] if source_sha.strip() else "unknown"
    digest_part = ""
    if "@sha256:" in image:
        digest_hex = image.split("@sha256:", 1)[1][:7]
        digest_part = f" · sha256:{digest_hex}"

    filename = f"{deployment}-{env_key}.json"
    payload = {
        "schemaVersion": 1,
        "label": f"{deployment} ({env_key})",
        "message": f"{short_sha}{digest_part}",
        "color": "brightgreen" if env_key == "production" else "blue",
    }
    return filename, payload


def update_gist(gist_id: str, token: str, filename: str, badge_payload: dict) -> None:
    """Patch a single JSON file in the target GitHub Gist."""
    url = f"https://api.github.com/gists/{gist_id}"
    body = json.dumps({"files": {filename: {"content": json.dumps(badge_payload, indent=2) + "\n"}}}).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=body,
        method="PATCH",
        headers={
            "Accept": "application/vnd.github+json",
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/json",
            "User-Agent": "essers-mapping-cd-badges",
            "X-GitHub-Api-Version": "2022-11-28",
        },
    )
    with urllib.request.urlopen(req, timeout=15) as resp:
        if resp.status < 200 or resp.status >= 300:
            raise RuntimeError(f"Unexpected Gist API status: {resp.status}")


def main(env: dict[str, str] | None = None) -> int:
    values = env if env is not None else os.environ
    gist_id = values.get("DEPLOY_BADGES_GIST_ID", "").strip()
    token = values.get("GIST_TOKEN", "").strip()
    if not gist_id or not token:
        print("Skipping deploy badge update: DEPLOY_BADGES_GIST_ID or GIST_TOKEN is not configured.")
        return 0

    deployment = values["DEPLOYMENT"].strip()
    deploy_env = values["DEPLOY_ENV"].strip()
    image = values["IMAGE"].strip()
    source_sha = values.get("IMAGE_SOURCE_SHA", values.get("SOURCE_SHA", "")).strip()

    filename, badge_payload = build_badge_payload(deployment, deploy_env, image, source_sha)
    try:
        update_gist(gist_id, token, filename, badge_payload)
    except (urllib.error.URLError, RuntimeError) as exc:
        print(f"::warning::Failed to update deploy badge {filename} in Gist {gist_id}: {exc}")
        return 0

    print(f"Updated deploy badge {filename}: {badge_payload['message']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
