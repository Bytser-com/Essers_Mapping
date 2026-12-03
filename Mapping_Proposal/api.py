"""HTTP API for the mapping tool (FastAPI): creates the app and registers the routers.

The endpoints themselves live in routers/ (one file per resource). Like main.py,
the routes stay thin and call the ``scripts`` package.

Run locally from the Mapping_Proposal folder:
    uvicorn api:app --reload --port 8000
Interactive documentation: http://localhost:8000/docs

In Kubernetes the service listens on port 8000 and is only reachable through the
frontend, which proxies /api/proposal/*.

While the API runs, the incoming watcher starts the AI automatically for every complete
upload in INCOMING_DIR (see services/incoming_watcher.py). WATCH_INCOMING=0 turns it off.
"""
import logging
import string
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import RedirectResponse

from routers import metrics as metrics_router
from routers import upload
from scripts.config import cors_origins, is_swagger_enabled, watch_incoming_enabled
from services import incoming_watcher

logger = logging.getLogger(__name__)
_SAFE_PREFIX_CHARS = frozenset(string.ascii_letters + string.digits + '_-')


class _ForwardedPrefixMiddleware:
    """Propagate reverse-proxy X-Forwarded-Prefix to ASGI root_path for Swagger/OpenAPI."""

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope.get('type') == 'http':
            prefix = dict(scope.get('headers', ())).get(b'x-forwarded-prefix', b'').decode('latin-1').strip().rstrip('/')
            if prefix.startswith('/') and all(seg and set(seg) <= _SAFE_PREFIX_CHARS for seg in prefix[1:].split('/')):
                scope = {**scope, 'root_path': prefix}
        await self.app(scope, receive, send)


@asynccontextmanager
async def lifespan(app: FastAPI):
    # Start watching for uploads together with the API, stop it when the API stops.
    stop = None
    if watch_incoming_enabled():
        _, stop = incoming_watcher.start_in_background()

    yield
    if stop is not None:
        stop.set()


def create_app() -> FastAPI:
    swagger_on = is_swagger_enabled()
    application = FastAPI(
        title='Mapping Proposal API',
        version='0.1.0',
        docs_url='/docs' if swagger_on else None,
        redoc_url=None,
        openapi_url='/openapi.json' if swagger_on else None,
        lifespan=lifespan,
    )

    application.add_middleware(_ForwardedPrefixMiddleware)

    # Only needed when a browser calls this API directly (local frontend development).
    # CORSMiddleware is added last so it sits outermost in Starlette's LIFO middleware stack.
    _origins = cors_origins()
    if _origins:
        application.add_middleware(CORSMiddleware, allow_origins=_origins, allow_methods=['GET', 'POST'], allow_headers=['*'])

    application.include_router(upload.router)
    application.include_router(metrics_router.router)

    if swagger_on:
        @application.get('/swagger', include_in_schema=False)
        def swagger_redirect(request: Request):
            root_path = request.scope.get('root_path', '').rstrip('/')
            return RedirectResponse(url=f'{root_path}/docs')

    @application.get('/health')
    def health() -> dict:
        return {'status': 'ok'}

    return application


app = create_app()
