"""Keycloak / OIDC Bearer JWT authentication and role authorization (story 322).

Validates incoming ``Authorization: Bearer <token>`` headers statelessly against
Keycloak's JWKS endpoint (cached in memory). Enforces:
- 401 Unauthorized when the token is missing, malformed, expired, or has an invalid
  signature/issuer/audience.
- 403 Forbidden when the token is valid but lacks the required realm/client role.
"""
from __future__ import annotations

import logging
import os
from dataclasses import dataclass
from functools import lru_cache
from typing import Any

import jwt
from fastapi import Depends, HTTPException, status
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from jwt import InvalidTokenError, PyJWKClient

logger = logging.getLogger(__name__)
_ALLOWED_ALGORITHMS = ["RS256", "RS384", "RS512", "ES256"]
_bearer_scheme = HTTPBearer(auto_error=False)


@dataclass(frozen=True)
class OidcSettings:
    enabled: bool
    issuer_uri: str
    jwks_uri: str
    audience: str
    required_role: str


@dataclass(frozen=True)
class AuthenticatedUser:
    sub: str
    username: str
    name: str
    email: str | None
    roles: tuple[str, ...]

    @property
    def display_name(self) -> str:
        for candidate in (self.name, self.username, self.email, self.sub):
            if candidate and candidate.strip():
                return candidate.strip()
        return "unknown"


def load_oidc_settings() -> OidcSettings:
    enabled = os.getenv("AUTH_ENABLED", "true").strip().lower() not in {"0", "false", "no", "off"}
    issuer_uri = os.getenv("OIDC_ISSUER_URI", "http://localhost:8090/realms/essers-mapping").strip().rstrip("/")
    jwks_uri = os.getenv("OIDC_JWKS_URI", "").strip() or f"{issuer_uri}/protocol/openid-connect/certs"
    audience = os.getenv("OIDC_AUDIENCE", "essers-frontend").strip()
    required_role = os.getenv("OIDC_REQUIRED_ROLE", "analyst").strip()
    return OidcSettings(
        enabled=enabled,
        issuer_uri=issuer_uri,
        jwks_uri=jwks_uri,
        audience=audience,
        required_role=required_role,
    )


@lru_cache(maxsize=8)
def _jwk_client(jwks_uri: str) -> PyJWKClient:
    return PyJWKClient(jwks_uri, cache_keys=True, lifespan=300)


def _unauthorized(detail: str) -> HTTPException:
    return HTTPException(
        status_code=status.HTTP_401_UNAUTHORIZED,
        detail=detail,
        headers={"WWW-Authenticate": "Bearer"},
    )


def _extract_roles(claims: dict[str, Any], audience: str) -> tuple[str, ...]:
    roles: list[str] = []
    realm_roles = (claims.get("realm_access") or {}).get("roles")
    if isinstance(realm_roles, list):
        roles.extend(r for r in realm_roles if isinstance(r, str) and r.strip())

    if audience:
        client_roles = ((claims.get("resource_access") or {}).get(audience) or {}).get("roles")
        if isinstance(client_roles, list):
            roles.extend(r for r in client_roles if isinstance(r, str) and r.strip())

    return tuple(dict.fromkeys(roles))


def _verify_audience(claims: dict[str, Any], expected_audience: str) -> bool:
    if not expected_audience:
        return True
    aud = claims.get("aud")
    azp = claims.get("azp")
    if isinstance(aud, str) and aud == expected_audience:
        return True
    if isinstance(aud, list) and expected_audience in aud:
        return True
    return isinstance(azp, str) and azp == expected_audience


def verify_bearer_token(token: str, settings: OidcSettings | None = None) -> AuthenticatedUser:
    cfg = settings or load_oidc_settings()
    try:
        signing_key = _jwk_client(cfg.jwks_uri).get_signing_key_from_jwt(token)
        claims = jwt.decode(
            token,
            signing_key.key,
            algorithms=_ALLOWED_ALGORITHMS,
            issuer=cfg.issuer_uri,
            options={"verify_aud": False, "require": ["exp", "sub"]},
        )
    except InvalidTokenError as exc:
        logger.warning("JWT validation failed: %s", exc)
        raise _unauthorized("Invalid or expired authentication token.") from None
    except Exception as exc:
        logger.warning("Unable to validate authentication token: %s", exc)
        raise _unauthorized("Unable to validate authentication token.") from None

    if not _verify_audience(claims, cfg.audience):
        raise _unauthorized("Token audience does not match this application.")

    sub = str(claims.get("sub") or "").strip()
    username = str(claims.get("preferred_username") or "").strip()
    name = str(claims.get("name") or "").strip()
    email = str(claims.get("email") or "").strip() or None
    roles = _extract_roles(claims, cfg.audience)

    return AuthenticatedUser(
        sub=sub,
        username=username or email or sub,
        name=name or username or email or sub,
        email=email,
        roles=roles,
    )


def require_authorized_user(
    credentials: HTTPAuthorizationCredentials | None = Depends(_bearer_scheme),
) -> AuthenticatedUser:
    cfg = load_oidc_settings()
    if not cfg.enabled:
        return AuthenticatedUser(
            sub="auth-disabled",
            username="analist",
            name="Analist A",
            email=None,
            roles=(cfg.required_role,) if cfg.required_role else (),
        )

    if credentials is None or credentials.scheme.lower() != "bearer" or not credentials.credentials.strip():
        raise _unauthorized("Authentication credentials were not provided.")

    user = verify_bearer_token(credentials.credentials.strip(), cfg)

    if cfg.required_role and not any(role.lower() == cfg.required_role.lower() for role in user.roles):
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail="Insufficient permissions: required role is missing.",
        )

    return user
