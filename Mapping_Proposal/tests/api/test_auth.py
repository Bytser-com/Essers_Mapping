"""Authentication & authorization API tests for Mapping_Proposal (story 322)."""
from __future__ import annotations

import json
import time
from types import SimpleNamespace

import jwt
import pytest
from cryptography.hazmat.primitives.asymmetric import rsa
from fastapi.testclient import TestClient

import api as api_module
from routers import upload as upload_router
from services import auth as auth_service
from services.proposals import ProposalStore
from services.storage import LocalStorage

ISSUER = 'http://keycloak.test/realms/essers-mapping'
AUDIENCE = 'essers-frontend'


@pytest.fixture(scope='module')
def rsa_keypair():
    private_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    return private_key, private_key.public_key()


def _sign_token(
    private_key,
    *,
    sub: str = 'user-1',
    name: str = 'Lotte Verhoeven',
    username: str = 'lotte.verhoeven',
    roles: list[str] | None = None,
    issuer: str = ISSUER,
    audience: str = AUDIENCE,
    exp_offset: int = 300,
) -> str:
    now = int(time.time())
    payload = {
        'sub': sub,
        'name': name,
        'preferred_username': username,
        'email': f'{username}@essers.com',
        'iss': issuer,
        'azp': audience,
        'iat': now,
        'exp': now + exp_offset,
        'realm_access': {'roles': roles if roles is not None else ['analyst']},
    }
    return jwt.encode(payload, private_key, algorithm='RS256', headers={'kid': 'test-kid'})


@pytest.fixture
def auth_client(tmp_path, monkeypatch, rsa_keypair):
    _, public_key = rsa_keypair
    incoming = tmp_path / 'incoming'
    incoming.mkdir()
    sftp_root = tmp_path / 'sftp'
    sftp_root.mkdir()

    monkeypatch.setenv('AUTH_ENABLED', 'true')
    monkeypatch.setenv('OIDC_ISSUER_URI', ISSUER)
    monkeypatch.setenv('OIDC_JWKS_URI', f'{ISSUER}/protocol/openid-connect/certs')
    monkeypatch.setenv('OIDC_AUDIENCE', AUDIENCE)
    monkeypatch.setenv('OIDC_REQUIRED_ROLE', 'analyst')
    monkeypatch.setenv('INCOMING_DIR', str(incoming))
    monkeypatch.setenv('WATCH_INCOMING', '0')

    fake_jwk_client = SimpleNamespace(
        get_signing_key_from_jwt=lambda _token: SimpleNamespace(key=public_key),
    )
    monkeypatch.setattr(auth_service, '_jwk_client', lambda _uri: fake_jwk_client)

    store = ProposalStore(LocalStorage(sftp_root))
    app = api_module.create_app()
    app.dependency_overrides[upload_router.get_proposal_store] = lambda: store

    with TestClient(app) as client:
        yield client, store


def _upload_payload():
    return {
        'data': {'customer_name': 'Nouryon', 'proposal_type': 'inbound'},
        'files': [('files', ('order.xml', b'<order><id>1</id></order>', 'text/xml'))],
    }


def test_health_and_metrics_remain_public(auth_client):
    client, _ = auth_client
    assert client.get('/health').status_code == 200
    assert client.get('/metrics').status_code == 200


def test_unauthenticated_request_returns_401(auth_client):
    client, _ = auth_client
    payload = _upload_payload()
    resp = client.post('/upload', data=payload['data'], files=payload['files'])
    assert resp.status_code == 401
    assert resp.headers.get('www-authenticate') == 'Bearer'

    retry_resp = client.post('/ai-retry')
    assert retry_resp.status_code == 401


def test_expired_token_returns_401(auth_client, rsa_keypair):
    client, _ = auth_client
    private_key, _ = rsa_keypair
    expired_token = _sign_token(private_key, exp_offset=-60)

    payload = _upload_payload()
    resp = client.post(
        '/upload',
        data=payload['data'],
        files=payload['files'],
        headers={'Authorization': f'Bearer {expired_token}'},
    )
    assert resp.status_code == 401


def test_wrong_issuer_token_returns_401(auth_client, rsa_keypair):
    client, _ = auth_client
    private_key, _ = rsa_keypair
    bad_issuer_token = _sign_token(private_key, issuer='http://evil.example/realms/other')

    resp = client.post('/ai-retry', headers={'Authorization': f'Bearer {bad_issuer_token}'})
    assert resp.status_code == 401


def test_authenticated_user_without_analyst_role_returns_403(auth_client, rsa_keypair):
    client, _ = auth_client
    private_key, _ = rsa_keypair
    viewer_token = _sign_token(private_key, name='Bezoeker B', username='bezoeker.b', roles=['viewer'])

    payload = _upload_payload()
    resp = client.post(
        '/upload',
        data=payload['data'],
        files=payload['files'],
        headers={'Authorization': f'Bearer {viewer_token}'},
    )
    assert resp.status_code == 403


def test_authorized_analyst_succeeds_and_records_real_user(auth_client, rsa_keypair):
    client, store = auth_client
    private_key, _ = rsa_keypair
    analyst_token = _sign_token(private_key, name='Lotte Verhoeven', username='lotte.verhoeven', roles=['analyst'])

    payload = _upload_payload()
    resp = client.post(
        '/upload',
        data=payload['data'],
        files=payload['files'],
        headers={'Authorization': f'Bearer {analyst_token}'},
    )
    assert resp.status_code == 201

    proposals = store.list_proposals()
    assert len(proposals) == 1
    meta = json.loads(store.storage.read_text('nouryon/v1/inbound/proposal.json'))
    assert meta['createdBy'] == 'Lotte Verhoeven'
