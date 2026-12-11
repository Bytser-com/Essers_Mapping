"""Names of upload folders in the incoming folder (see services/incoming_watcher.py)."""
from __future__ import annotations

import re

PROCESSING_SUFFIX = '.processing'
RETRY_SUFFIX = '.retry'
_CLAIM_TOKEN = re.compile(r'^(?P<base>.+)\.[0-9a-f]{8}$')


def upload_base_name(name: str) -> str:
    """The upload id without the state of the folder.

    "upload-1.1a2b3c4d.processing", "upload-1.retry", "upload-1.processing" -> "upload-1".
    """
    if name.endswith(PROCESSING_SUFFIX):
        stem = name[:-len(PROCESSING_SUFFIX)]
        match = _CLAIM_TOKEN.match(stem)
        return match.group('base') if match else stem
    if name.endswith(RETRY_SUFFIX):
        return name[:-len(RETRY_SUFFIX)]
    return name
