"""Make sure only one upload reuses the version of a failed proposal, also across replicas.

When the latest proposal of a customer failed, the next upload reuses that version number
(story IT2627T06-157). With several replicas, two uploads could both read "failed" and both reuse
the same version, so two AI runs would write into one proposal (story IT2627T06-288).

The first upload to reuse a failed attempt leaves a marker in the incoming folder, which all
replicas share. Creating a folder is atomic: only one upload can create the marker, the others get
a new version number. The marker names that specific failed attempt (its upload time), so when the
reused version fails again, the next upload can reuse it again.
"""
from __future__ import annotations

import hashlib
import logging
import os
import time
from pathlib import Path

from scripts.config import incoming_dir

logger = logging.getLogger(__name__)

CLAIMS_DIR = '.reuse-claims'           # starts with a dot: the watcher and the metrics ignore it
KEEP_SECONDS = 7 * 24 * 3600           # a failed attempt is reused within minutes; a week is plenty


def claim_failed_version(key: str, root: Path | None = None) -> bool:
    """True when this caller may reuse the failed attempt ``key``; False when another one already did."""
    claims = (root or incoming_dir()) / CLAIMS_DIR
    marker = claims / hashlib.sha256(key.encode('utf-8')).hexdigest()[:32]
    try:
        claims.mkdir(parents=True, exist_ok=True)
        marker.mkdir()
    except FileExistsError:
        logger.info('Failed proposal %s is already reused by another upload; using a new version.', key)
        return False
    except OSError as error:
        # Without the shared folder there is no way to coordinate; keep the old behaviour
        logger.warning('Cannot record the reuse of failed proposal %s: %s', key, error)
        return True
    _prune(claims)
    return True


def _prune(claims: Path) -> None:
    cutoff = time.time() - KEEP_SECONDS
    try:
        entries = list(claims.iterdir())
    except OSError:
        return
    for entry in entries:
        try:
            if entry.stat().st_mtime < cutoff:
                os.rmdir(entry)
        except OSError:
            continue  # e.g. removed by another replica at the same moment
