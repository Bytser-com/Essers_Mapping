"""Central configuration: project paths and settings from ``.env``.

``.env`` is read exactly once, here. Other modules call ``load_settings()``.
"""
from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

from dotenv import load_dotenv

# ai_tool/ folder (this file lives in ai_tool/scripts/).
ROOT = Path(__file__).resolve().parent.parent

# Fixed project locations. Change them here instead of in every script.

DATA_DIR = ROOT / 'data'
SOURCE_DIR = DATA_DIR / 'source'

def _resolve_historical_dir() -> Path:
    """Resolve the historical directory using the configured fallback order."""
    configured = os.getenv('HISTORICAL_DIR')

    if configured:
        return Path(configured)

    historical = DATA_DIR / 'historical'

    if historical.is_dir() and any(historical.iterdir()):
        return historical

    fixtures = ROOT / 'tests' / 'fixtures' / 'historical'

    if fixtures.is_dir():
        return fixtures

    return historical


# Remembers whether .env was already read, so it is loaded only once per process.
_env_loaded = False


def _load_env() -> None:
    """Load the shared environment configuration from the repository root."""
    global _env_loaded

    if not _env_loaded:
        repository_root = ROOT.parent
        load_dotenv(repository_root / ".env")
        _env_loaded = True


def _resolve_output_dir() -> Path:
    _load_env()
    configured = os.getenv('OUTPUT_DIR')
    if configured and configured.strip():
        return Path(configured.strip())
    return ROOT / 'output'


HISTORICAL_DIR = _resolve_historical_dir()
OUTPUT_DIR = _resolve_output_dir()
RUNS_DIR = OUTPUT_DIR / 'runs'
TEMPLATE_PATH = ROOT / 'templates' / 'mapping_template.xlsx'
PROMPT_PATH = ROOT / 'prompt.txt'

DEFAULT_MODEL = 'gemini-3.5-flash-lite'


@dataclass(frozen=True)
class Settings:
    ai_provider: str
    ai_model: str
    ai_timeout_ms: int
    gemini_api_key: str
    gemini_model: str
    gemini_timeout_ms: int  # old attribute retained for external compatibility
    anthropic_api_key: str
    anthropic_model: str
    anthropic_max_output_tokens: int

    def model_for(self, provider: str) -> str:
        if self.ai_model:
            return self.ai_model
        if provider == 'gemini':
            return self.gemini_model
        if provider in ('claude', 'anthropic'):
            return self.anthropic_model
        return ''


def load_settings() -> Settings:
    """Read common AI settings, falling back to legacy Gemini settings."""
    _load_env()
    provider = (os.getenv('AI_PROVIDER', 'gemini').strip() or 'gemini').lower()
    legacy_timeout = _int_env('GEMINI_TIMEOUT_MS', 120000, 1)
    timeout = _int_env('AI_TIMEOUT_MS', legacy_timeout, 1)
    return Settings(
        ai_provider=provider,
        ai_model=os.getenv('AI_MODEL', '').strip(),
        ai_timeout_ms=timeout,
        gemini_api_key=os.getenv('GEMINI_API_KEY', '').strip(),
        gemini_model=os.getenv('GEMINI_MODEL', '').strip() or DEFAULT_MODEL,
        gemini_timeout_ms=legacy_timeout,
        anthropic_api_key=os.getenv('ANTHROPIC_API_KEY', '').strip(),
        anthropic_model=os.getenv('ANTHROPIC_MODEL', '').strip(),
        anthropic_max_output_tokens=_int_env('ANTHROPIC_MAX_OUTPUT_TOKENS', 8192, 1),
    )


# ---------------------------------------------------------------------------
# Shared storage: the SFTPGo server of the infrastructure (sftp-shared). This service
# connects to it directly over SFTP (services/storage.py). The SFTP_SHARED_* variables
# come from the common-config ConfigMap and the sftp-shared-credentials Secret in
# Kubernetes (Kubernetes/base/kustomization.yaml); locally put them in .env.
# Without SFTP_SHARED_HOST a local stand-in folder is used: data/sftp-shared/
# (data/ is not in Git).
# ---------------------------------------------------------------------------
LOCAL_SHARED_DIR = DATA_DIR / 'sftp-shared'


def sftp_shared_config() -> dict | None:
    """Connection settings for the shared SFTP server, or None when SFTP_SHARED_HOST is empty."""
    _load_env()
    host = os.getenv('SFTP_SHARED_HOST', '').strip()
    if not host:
        return None
    try:
        port = int(os.getenv('SFTP_SHARED_PORT', '22'))
    except ValueError:
        port = 22
    prop = os.getenv('SFTP_SHARED_PROPOSALS_DIR', '/Proposals').strip() or '/Proposals'
    if not prop.startswith('/'):
        prop = '/' + prop

    return {
        'host': host,
        'port': port,
        'user': os.getenv('SFTP_SHARED_USER', '').strip(),
        'password': os.getenv('SFTP_SHARED_PASSWORD', ''),
        # Root folder on the server where proposals are stored (default: /Proposals),
        # matching the folder the Version_Control service reads (SFTP_SHARED_PROPOSALS_DIR).
        'base_dir': prop,
        'proposals_dir': '',
    }


def sftp_shared_packages_config() -> dict | None:
    """Connection settings for packages on the shared SFTP server, or None when SFTP_SHARED_HOST is empty."""
    _load_env()
    host = os.getenv('SFTP_SHARED_HOST', '').strip()
    if not host:
        return None
    try:
        port = int(os.getenv('SFTP_SHARED_PORT', '22'))
    except ValueError:
        port = 22
    pkg = os.getenv('SFTP_SHARED_PACKAGES_DIR', '/Packages').strip() or '/Packages'
    if not pkg.startswith('/'):
        pkg = '/' + pkg

    return {
        'host': host,
        'port': port,
        'user': os.getenv('SFTP_SHARED_USER', '').strip(),
        'password': os.getenv('SFTP_SHARED_PASSWORD', ''),
        'base_dir': pkg,
        'proposals_dir': '',
    }


def shared_storage_dir() -> Path:
    """Local stand-in for the SFTP server (used when SFTP_SHARED_HOST is not set)."""
    return LOCAL_SHARED_DIR


def proposals_dir() -> Path:
    """Local folder with one subfolder per customer (layout: see services/proposals.py)."""
    return shared_storage_dir() / 'proposals'


def packages_dir() -> Path:
    """Local folder with one subfolder per customer for packages."""
    caps = shared_storage_dir() / 'Packages'
    if caps.is_dir():
        return caps
    return shared_storage_dir() / 'packages'


def cors_origins() -> list[str]:
    """Browser origins allowed to call the API directly (comma-separated CORS_ORIGINS).

    Empty by default: in Kubernetes the frontend proxies /api/proposal/*, so no CORS is
    needed. For local frontend development set e.g. CORS_ORIGINS=http://localhost:5173.
    """
    _load_env()
    return [origin.strip() for origin in os.getenv('CORS_ORIGINS', '').split(',') if origin.strip()]


def is_swagger_enabled() -> bool:
    """Whether Swagger UI and OpenAPI docs should be served.

    Enabled in development and testing. Strictly disabled in staging and production.
    """
    _load_env()
    override = os.getenv('SWAGGER_ENABLED', '').strip().lower()
    if override in {'false', '0', 'no', 'off'}:
        return False

    env = os.getenv('ENVIRONMENT', '').strip().lower()
    if env in {'staging', 'stage', 'production', 'prod'}:
        return False

    if override in {'true', '1', 'yes', 'on'}:
        return True

    return not env or env in {'development', 'dev', 'local', 'testing', 'test'}


# ---------------------------------------------------------------------------
# Incoming uploads: the AI starts automatically for every complete upload in a
# subfolder of the source folder (see services/incoming_watcher.py). Local folder,
# NOT on the SFTP share. In Kubernetes the root filesystem is read-only: set
# INCOMING_DIR to a writable folder (for example /tmp/source).
# ---------------------------------------------------------------------------
LOCAL_INCOMING_DIR = SOURCE_DIR


def incoming_dir() -> Path:
    _load_env()
    value = os.getenv('INCOMING_DIR', '').strip()
    return Path(value) if value else LOCAL_INCOMING_DIR


def watch_incoming_enabled() -> bool:
    """WATCH_INCOMING=0 turns the automatic AI start off (default: on)."""
    _load_env()
    return os.getenv('WATCH_INCOMING', '1').strip().lower() not in {'0', 'false', 'no', 'off'}


def incoming_poll_seconds() -> float:
    """How often the incoming folder is checked (INCOMING_POLL_SECONDS, default 1)."""
    _load_env()
    try:
        return max(0.5, float(os.getenv('INCOMING_POLL_SECONDS', '1')))
    except ValueError:
        return 1.0


def _int_env(name: str, default: int, minimum: int) -> int:
    """Read a bounded integer setting without breaking on invalid .env values."""
    _load_env()
    try:
        return max(minimum, int(os.getenv(name, str(default))))
    except ValueError:
        return default


def ai_limit_targets() -> int:
    """Number of target fields per frontend upload (default 0 = all)."""
    return _int_env('AI_LIMIT_TARGETS', 0, 0)


def ai_source_samples() -> int:
    """Requested complete customer XML examples per upload (default 5)."""
    return _int_env('AI_SOURCE_SAMPLES', 5, 1)


def ai_history_pairs() -> int:
    """Historical original/converted pairs per company (default 3)."""
    return _int_env('AI_HISTORY_PAIRS', 3, 0)


def ai_batch_size() -> int:
    """Number of target fields per Gemini request for uploads (default 10)."""
    return _int_env('AI_BATCH_SIZE', 10, 1)


def gemini_max_attempts() -> int:
    """Legacy setting for Gemini attempts."""
    return _int_env('GEMINI_MAX_ATTEMPTS', 20, 1)


def ai_max_attempts(provider: str) -> int:
    """Shared override; preserve Gemini's old default and use 5 for Claude."""
    default = gemini_max_attempts() if provider == 'gemini' else 5
    return _int_env('AI_MAX_ATTEMPTS', default, 1)


def upload_heartbeat_seconds() -> float:
    """How often a worker marks the uploads it is handling as still alive (UPLOAD_HEARTBEAT_SECONDS, default 15)."""
    _load_env()
    try:
        return max(1.0, float(os.getenv('UPLOAD_HEARTBEAT_SECONDS', '15')))
    except ValueError:
        return 15.0


def upload_stale_seconds() -> float:
    """After how long without a heartbeat another worker takes over an upload (UPLOAD_STALE_SECONDS,
    default 120). At least three heartbeats and at least 60 s, so a slow heartbeat or a shared volume
    that shows changes a little late (NFS caches file lookups for up to a minute) is never mistaken
    for a crash."""
    _load_env()
    try:
        value = float(os.getenv('UPLOAD_STALE_SECONDS', '120'))
    except ValueError:
        value = 120.0
    return max(value, 3 * upload_heartbeat_seconds(), 60.0)


def ai_retry_max_attempts() -> int:
    """Maximum whole-job attempts by the upload watcher (default 3)."""
    return _int_env('AI_RETRY_MAX_ATTEMPTS', 3, 1)


def ai_retry_delay_seconds() -> float:
    """Delay before first whole-job retry (default 90 seconds)."""
    _load_env()
    try:
        return max(0.0, float(os.getenv('AI_RETRY_DELAY_SECONDS', '90')))
    except ValueError:
        return 90.0


def ai_retry_max_delay_seconds() -> float:
    """Maximum whole-job retry delay (default 600 seconds)."""
    _load_env()
    try:
        return max(0.0, float(os.getenv('AI_RETRY_MAX_DELAY_SECONDS', '600')))
    except ValueError:
        return 600.0


# ---------------------------------------------------------------------------
# Limits for POST /upload (user story 292). Defaults: 50 files, 25 MiB per file (same as
# SFTP_RUNTIME_MAX_FILE_SIZE_BYTES of the Runtime) and 45 MiB per upload, below the 50 MB that
# the frontend proxy and the ingress let through (client_max_body_size / proxy-body-size).
# XML, JSON and EDI are accepted; the pipeline reads JSON and EDI once user story 278 is done.
# ---------------------------------------------------------------------------
DEFAULT_UPLOAD_EXTENSIONS = '.xml,.json,.edi'


def upload_max_files() -> int:
    """Maximum number of files in one upload (UPLOAD_MAX_FILES, default 50)."""
    return _int_env('UPLOAD_MAX_FILES', 50, 1)


def upload_max_file_bytes() -> int:
    """Maximum size of one uploaded file in bytes (UPLOAD_MAX_FILE_BYTES, default 25 MiB)."""
    return _int_env('UPLOAD_MAX_FILE_BYTES', 25 * 1024 * 1024, 1)


def upload_max_total_bytes() -> int:
    """Maximum size of all files of one upload together in bytes (UPLOAD_MAX_TOTAL_BYTES, default 45 MiB)."""
    return _int_env('UPLOAD_MAX_TOTAL_BYTES', 45 * 1024 * 1024, 1)


def upload_allowed_extensions() -> tuple[str, ...]:
    """File extensions accepted by POST /upload (comma-separated UPLOAD_ALLOWED_EXTENSIONS, default .xml,.json,.edi)."""
    _load_env()
    configured = os.getenv('UPLOAD_ALLOWED_EXTENSIONS', DEFAULT_UPLOAD_EXTENSIONS)
    extensions = []
    for value in configured.split(','):
        value = value.strip().lower()
        if value:
            extensions.append(value if value.startswith('.') else f'.{value}')
    return tuple(extensions) or tuple(DEFAULT_UPLOAD_EXTENSIONS.split(','))
