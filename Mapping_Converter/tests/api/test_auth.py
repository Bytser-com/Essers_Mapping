"""Authentication & authorization API tests for Mapping_Converter (story 322)."""
from __future__ import annotations

import json
import time
from types import SimpleNamespace

import jwt
import pytest
from cryptography.hazmat.primitives.asymmetric import rsa
from fastapi.testclient import TestClient

import api as api_module
from routers import approve as approve_router
from services import auth as auth_service
from services.storage import LocalStorage
from tests.conftest import make_v7_workbook

ISSUER = "http://keycloak.test/realms/essers-mapping"
AUDIENCE = "essers-frontend"


@pytest.fixture(scope="module")
def rsa_keypair():
    private_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    return private_key, private_key.public_key()


def _sign_token(
    private_key,
    *,
    sub: str = "user-1",
    name: str = "Jan Janssens",
    username: str = "jan.janssens",
    roles: list[str] | None = None,
    issuer: str = ISSUER,
    audience: str = AUDIENCE,
    exp_offset: int = 300,
) -> str:
    now = int(time.time())
    payload = {
        "sub": sub,
        "name": name,
        "preferred_username": username,
        "email": f"{username}@essers.com",
        "iss": issuer,
        "azp": audience,
        "iat": now,
        "exp": now + exp_offset,
        "realm_access": {"roles": roles if roles is not None else ["analyst"]},
    }
    return jwt.encode(payload, private_key, algorithm="RS256", headers={"kid": "test-kid"})


@pytest.fixture
def auth_client(tmp_path, monkeypatch, rsa_keypair):
    _, public_key = rsa_keypair
    proposals_dir = tmp_path / "proposals"
    packages_dir = tmp_path / "packages"
    proposals_dir.mkdir()
    packages_dir.mkdir()

    # Seed one IN_REVIEW proposal with a valid v7 Excel workbook
    prop_folder = proposals_dir / "nouryon" / "v1" / "inbound"
    prop_folder.mkdir(parents=True)
    workbook_bytes = make_v7_workbook([
        ["M1", "Order", "Header", "OrderNo", "Order", "Header", "OrderNumber", "Direct", ""],
    ])
    (prop_folder / "Nouryon_v1_mapping.xlsx").write_bytes(workbook_bytes)
    (prop_folder / "proposal.json").write_text(
        json.dumps({
            "company": "Nouryon",
            "version": "v1",
            "proposalType": "inbound",
            "filename": "Nouryon_v1_mapping.xlsx",
            "status": "IN_REVIEW",
            "createdBy": "Legacy User",
        }),
        encoding="utf-8",
    )

    monkeypatch.setenv("AUTH_ENABLED", "true")
    monkeypatch.setenv("OIDC_ISSUER_URI", ISSUER)
    monkeypatch.setenv("OIDC_JWKS_URI", f"{ISSUER}/protocol/openid-connect/certs")
    monkeypatch.setenv("OIDC_AUDIENCE", AUDIENCE)
    monkeypatch.setenv("OIDC_REQUIRED_ROLE", "analyst")

    fake_jwk_client = SimpleNamespace(
        get_signing_key_from_jwt=lambda _token: SimpleNamespace(key=public_key),
    )
    monkeypatch.setattr(auth_service, "_jwk_client", lambda _uri: fake_jwk_client)

    prop_storage = LocalStorage(proposals_dir)
    pkg_storage = LocalStorage(packages_dir)

    monkeypatch.setattr(approve_router, "get_packages_storage", lambda: pkg_storage)
    monkeypatch.setattr(
        "scripts.pipeline.run_review",
        lambda _contents: {"decision": "ACCEPTED", "summary": "OK", "findings": []},
    )

    app = api_module.create_app()
    app.dependency_overrides[approve_router.get_proposal_storage] = lambda: prop_storage

    with TestClient(app) as client:
        yield client, packages_dir


def test_health_and_metrics_remain_public(auth_client):
    client, _ = auth_client
    assert client.get("/health").status_code == 200
    assert client.get("/metrics").status_code == 200


def test_unauthenticated_requests_return_401(auth_client):
    client, _ = auth_client
    resp = client.post(
        "/approve?company=nouryon&version=v1&proposalType=inbound",
        json={"description": "Goedgekeurd"},
    )
    assert resp.status_code == 401
    assert resp.headers.get("www-authenticate") == "Bearer"

    assert client.post("/ai-retry").status_code == 401
    assert client.post("/review-excel?companyName=nouryon&type=inbound&versionNumber=v1").status_code == 401


def test_expired_token_returns_401(auth_client, rsa_keypair):
    client, _ = auth_client
    private_key, _ = rsa_keypair
    expired_token = _sign_token(private_key, exp_offset=-120)

    resp = client.post(
        "/approve?company=nouryon&version=v1&proposalType=inbound",
        json={"description": "Goedgekeurd"},
        headers={"Authorization": f"Bearer {expired_token}"},
    )
    assert resp.status_code == 401


def test_authenticated_user_without_analyst_role_returns_403(auth_client, rsa_keypair):
    client, _ = auth_client
    private_key, _ = rsa_keypair
    viewer_token = _sign_token(private_key, name="Bezoeker B", username="bezoeker.b", roles=["viewer"])

    resp = client.post(
        "/approve?company=nouryon&version=v1&proposalType=inbound",
        json={"description": "Goedgekeurd"},
        headers={"Authorization": f"Bearer {viewer_token}"},
    )
    assert resp.status_code == 403


def test_authorized_analyst_approves_and_records_real_user(auth_client, rsa_keypair):
    client, packages_dir = auth_client
    private_key, _ = rsa_keypair
    analyst_token = _sign_token(private_key, name="Jan Janssens", username="jan.janssens", roles=["analyst"])

    resp = client.post(
        "/approve?company=nouryon&version=v1&proposalType=inbound",
        json={"description": "Goedgekeurd door analist"},
        headers={"Authorization": f"Bearer {analyst_token}"},
    )
    assert resp.status_code == 200

    pkg = json.loads((packages_dir / "nouryon" / "v1" / "inbound" / "MPackage.json").read_text(encoding="utf-8"))
    assert pkg["meta"]["user_created"] == "Jan Janssens"

    active = json.loads((packages_dir / "nouryon" / "active.json").read_text(encoding="utf-8"))
    assert active["inbound"]["updated_by"] == "Jan Janssens"
