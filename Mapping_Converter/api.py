"""HTTP API for the Mapping Converter (FastAPI): creates the app and registers the routers.

Covers the flow from approving a reviewed proposal up to storing the mapping package
on the shared SFTP server, as well as AI review of Excel mapping proposals.

The endpoints live in routers/ (one file per resource):

    routers/approve.py   POST /approve              approve a reviewed proposal (story 185)
    routers/convert.py   POST /convert              Excel proposal -> JSON mapping package (story 54)
                         POST /convert-and-upload   ... and store it as MPackage.json
    routers/review.py    POST /review-excel         AI review of Excel proposal via SFTP

Run locally from the Mapping_Converter folder:
    uvicorn api:app --reload --port 8001
Interactive documentation: http://localhost:8001/docs

In Kubernetes the service listens on port 8000 and is only reachable through the
frontend, which proxies /api/converter/*.
"""
from __future__ import annotations

import logging
import string

from fastapi import FastAPI, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import RedirectResponse

from routers import approve, convert, metrics, review
from scripts.config import cors_origins, is_swagger_enabled

# Re-exported for backward compatibility and test patching:
from sftp_service import download_proposal_excel_from_sftp

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)

logger = logging.getLogger(__name__)
_SAFE_PREFIX_CHARS = frozenset(string.ascii_letters + string.digits + "_-")


class _ForwardedPrefixMiddleware:
    """Propagate reverse-proxy X-Forwarded-Prefix to ASGI root_path for Swagger/OpenAPI."""

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope.get("type") == "http":
            prefix = dict(scope.get("headers", ())).get(b"x-forwarded-prefix", b"").decode("latin-1").strip().rstrip("/")
            if prefix.startswith("/") and all(seg and set(seg) <= _SAFE_PREFIX_CHARS for seg in prefix[1:].split("/")):
                scope = {**scope, "root_path": prefix}
        await self.app(scope, receive, send)


def create_app() -> FastAPI:
    swagger_on = is_swagger_enabled()
    application = FastAPI(
        title="Mapping Converter API",
        version="1.1.0",
        docs_url="/docs" if swagger_on else None,
        redoc_url=None,
        openapi_url="/openapi.json" if swagger_on else None,
    )

    application.add_middleware(_ForwardedPrefixMiddleware)

    # Only needed when a browser calls this API directly (local frontend development).
    # CORSMiddleware is added last so it sits outermost in Starlette's LIFO middleware stack.
    _origins = cors_origins()
    if _origins:
        application.add_middleware(
            CORSMiddleware,
            allow_origins=_origins,
            allow_methods=["GET", "POST"],
            allow_headers=["*"],
        )

    application.include_router(approve.router)
    application.include_router(convert.router)
    application.include_router(review.router)
    application.include_router(metrics.router)

    if swagger_on:
        @application.get("/swagger", include_in_schema=False)
        def swagger_redirect(request: Request):
            root_path = request.scope.get("root_path", "").rstrip("/")
            return RedirectResponse(url=f"{root_path}/docs")

    @application.get("/health")
    def health() -> dict:
        return {"status": "ok", "service": "mapping-converter"}

    return application


app = create_app()


__all__ = ["app", "download_proposal_excel_from_sftp"]
