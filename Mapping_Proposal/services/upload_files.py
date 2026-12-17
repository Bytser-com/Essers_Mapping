"""Checks and storage for the files of POST /upload (user story 292).

- Only the allowed file types (XML, JSON and EDI) are accepted, and the content must match the
  type: well-formed XML, valid JSON, or an EDIFACT or X12 interchange.
- Limits for the number of files, the size per file and the total size (scripts/config.py).
- File names are checked for invalid and duplicate names.
- Files are copied to disk in small chunks, so an upload is never held in memory at once.
The caller removes the folder when an upload is rejected or fails halfway.
"""
from __future__ import annotations

import asyncio
import json
import re
import shutil
import time
from dataclasses import dataclass
from pathlib import Path, PureWindowsPath

from defusedxml import ElementTree as SafeET
from defusedxml.common import DefusedXmlException
from fastapi import UploadFile

from scripts.config import (
    upload_allowed_extensions,
    upload_max_file_bytes,
    upload_max_files,
    upload_max_total_bytes,
)
from scripts.file_type import is_xml_file

CHUNK_BYTES = 64 * 1024
STAGING_PREFIX = '.upload-'
# A staging folder older than this is left over from a crash; no upload takes an hour
STALE_STAGING_SECONDS = 60 * 60
# Most file systems allow 255 bytes per name; this leaves room for the suffixes of the watcher
MAX_NAME_BYTES = 200
# Characters that are not allowed in file names on Windows, SFTP servers or in URLs of the app
_INVALID_CHARACTERS = re.compile(r'[<>:"|?*\x00-\x1f\x7f]')
# Names Windows reserves for devices; a file with such a name cannot be opened there
_RESERVED_NAMES = {'con', 'prn', 'aux', 'nul', *(f'com{n}' for n in range(1, 10)), *(f'lpt{n}' for n in range(1, 10))}
# Control files written by routers/upload.py and services/incoming_watcher.py in the upload folder
_INTERNAL_FILES = {'upload.json', 'proposal_ref.json', 'retry_state.json', 'worker_heartbeat.json'}


class UploadRejected(Exception):
    """The upload breaks one of the rules; ``detail`` is the message for the analist."""

    def __init__(self, detail: str, status_code: int = 400) -> None:
        super().__init__(detail)
        self.detail = detail
        self.status_code = status_code


@dataclass(frozen=True)
class UploadLimits:
    max_files: int
    max_file_bytes: int
    max_total_bytes: int
    allowed_extensions: tuple[str, ...]

    @classmethod
    def from_config(cls) -> UploadLimits:
        return cls(upload_max_files(), upload_max_file_bytes(), upload_max_total_bytes(), upload_allowed_extensions())

    @property
    def file_type_label(self) -> str:
        """"XML-bestand", or "XML-, JSON- of EDI-bestand" when more types are allowed."""
        types = [extension.lstrip('.').upper() for extension in self.allowed_extensions]
        if len(types) == 1:
            return f'{types[0]}-bestand'
        return ', '.join(f'{name}-' for name in types[:-1]) + f' of {types[-1]}-bestand'


def _megabytes(size: int) -> str:
    value = size / (1024 * 1024)
    return f'{value:g} MB' if value >= 1 else f'{size} bytes'


def _is_invalid_name(name: str) -> bool:
    return (
        not name
        or len(name.encode('utf-8')) > MAX_NAME_BYTES
        or name != name.strip()
        or name.startswith('.')
        or name.endswith('.')
        or _INVALID_CHARACTERS.search(name) is not None
        or name.split('.')[0].lower() in _RESERVED_NAMES
        or name.lower() in _INTERNAL_FILES
    )


def _lower_suffix(name: str) -> str:
    suffix = Path(name).suffix
    return name[:-len(suffix)] + suffix.lower() if suffix else name


def checked_file_names(
    raw_names: list[str | None],
    limits: UploadLimits,
    *,
    check_extensions: bool = True,
) -> list[str]:
    """The file names to store, or UploadRejected when the names break a rule.

    Only the last part of a name is kept (also with backslashes), so "../x.xml" cannot
    leave the upload folder. The extension is stored in lower case ("ORDER.XML" becomes
    "ORDER.xml"), because the pipeline looks for "*.xml" and Linux is case-sensitive.
    """
    names = [_lower_suffix(PureWindowsPath(raw or '').name) for raw in raw_names]
    if not names:
        raise UploadRejected(f'Upload mislukt: kies eerst een {limits.file_type_label}.')
    if len(names) > limits.max_files:
        raise UploadRejected(f'Upload mislukt: kies maximaal {limits.max_files} bestanden per upload.')

    seen: set[str] = set()
    for name in names:
        if _is_invalid_name(name):
            raise UploadRejected(f'Upload mislukt: de bestandsnaam "{name}" is ongeldig.')
        if check_extensions and Path(name).suffix.lower() not in limits.allowed_extensions:
            raise UploadRejected(f'Upload mislukt: dit is geen {limits.file_type_label}.')
        # Windows and most SFTP servers ignore upper and lower case, so Order.xml and order.xml clash
        key = name.lower()
        if key in seen:
            raise UploadRejected(f'Upload mislukt: het bestand "{name}" is meer dan één keer gekozen.')
        seen.add(key)
    return names


def _check_xml(path: Path, name: str) -> None:
    """Read the XML once without keeping the tree, so a large file does not fill the memory."""
    if not is_xml_file(path):
        raise UploadRejected(f'Upload mislukt: "{name}" is geen geldig XML-bestand.')
    try:
        for _event, element in SafeET.iterparse(path, events=('end',)):
            element.clear()
    except (SafeET.ParseError, DefusedXmlException, ValueError):
        raise UploadRejected(f'Upload mislukt: "{name}" is geen geldig XML-bestand.') from None


def _check_json(path: Path, name: str) -> None:
    try:
        with path.open(encoding='utf-8-sig') as file:
            parsed = json.load(file)
    except (ValueError, RecursionError):
        raise UploadRejected(f'Upload mislukt: "{name}" is geen geldig JSON-bestand.') from None
    if not isinstance(parsed, (dict, list)):
        raise UploadRejected(f'Upload mislukt: "{name}" is geen geldig JSON-bestand.')


# An EDI interchange starts with UNA or UNB (EDIFACT) or ISA (X12), possibly after a BOM or spaces
_EDI_START = re.compile(rb'^(?:\xef\xbb\xbf)?\s*(?:UNA|UNB|ISA)')


def _check_edi(path: Path, name: str) -> None:
    with path.open('rb') as file:
        start = file.read(1024)
    if b'\x00' in start or not _EDI_START.match(start):
        raise UploadRejected(f'Upload mislukt: "{name}" is geen geldig EDI-bestand (EDIFACT of X12).')


_CONTENT_CHECKS = {'.xml': _check_xml, '.json': _check_json, '.edi': _check_edi}


def remove_stale_staging(incoming: Path, now: float | None = None) -> None:
    """Remove staging folders that a crashed upload left behind (older than one hour)."""
    if not incoming.is_dir():
        return
    limit = (time.time() if now is None else now) - STALE_STAGING_SECONDS
    for folder in incoming.glob(f'{STAGING_PREFIX}*'):
        try:
            if folder.is_dir() and folder.stat().st_mtime < limit:
                shutil.rmtree(folder, ignore_errors=True)
        except OSError:
            continue


async def save_uploaded_files(files: list[UploadFile], names: list[str], folder: Path, limits: UploadLimits) -> None:
    """Copy the files to ``folder`` in chunks and check their size and content."""
    folder.mkdir(parents=True)
    total = 0
    for file, name in zip(files, names):
        path = folder / name
        size = 0
        with path.open('wb') as target:
            while chunk := await file.read(CHUNK_BYTES):
                size += len(chunk)
                total += len(chunk)
                if size > limits.max_file_bytes:
                    raise UploadRejected(
                        f'Upload mislukt: "{name}" is groter dan {_megabytes(limits.max_file_bytes)}.', status_code=413)
                if total > limits.max_total_bytes:
                    raise UploadRejected(
                        f'Upload mislukt: de bestanden zijn samen groter dan {_megabytes(limits.max_total_bytes)}.',
                        status_code=413)
                target.write(chunk)
        if size == 0:
            raise UploadRejected(f'Upload mislukt: "{name}" is leeg.')
        suffix = path.suffix.lower()
        if suffix in limits.allowed_extensions:
            check = _CONTENT_CHECKS.get(suffix)
            if check:
                # Parsing a large file takes a moment; do it outside the event loop so other requests go on
                await asyncio.to_thread(check, path, name)
        elif '.xml' in limits.allowed_extensions and await asyncio.to_thread(is_xml_file, path):
            await asyncio.to_thread(_check_xml, path, name)
        else:
            raise UploadRejected(f'Upload mislukt: dit is geen {limits.file_type_label}.')
