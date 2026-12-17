"""Magic-byte / file-header detection for Excel workbooks and other files.

File types are identified from their leading bytes and container structure rather than
trusting filename extensions.
"""
from __future__ import annotations

import io
import zipfile
from pathlib import Path

ZIP_LOCAL_HEADER_MAGIC = b'\x50\x4b\x03\x04'
ZIP_EMPTY_MAGIC = b'\x50\x4b\x05\x06'
ZIP_SPANNED_MAGIC = b'\x50\x4b\x07\x08'
OLE2_MAGIC = b'\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1'

_OTHER_SIGNATURES: tuple[tuple[bytes, str], ...] = (
    (b'%PDF-', 'pdf'),
    (b'\x89PNG\r\n\x1a\n', 'png'),
    (b'\xff\xd8\xff', 'jpeg'),
    (b'GIF87a', 'gif'),
    (b'GIF89a', 'gif'),
    (b'\x1f\x8b', 'gzip'),
    (b'\x7fELF', 'elf'),
)


def has_zip_magic(data: bytes) -> bool:
    """Return True when ``data`` starts with a ZIP local file header (PK\\x03\\x04)."""
    return len(data) >= 4 and data[:4] == ZIP_LOCAL_HEADER_MAGIC


def has_ole2_magic(data: bytes) -> bool:
    """Return True when ``data`` starts with the OLE2 Compound Binary header (.xls)."""
    return len(data) >= 8 and data[:8] == OLE2_MAGIC


def has_excel_magic(data: bytes) -> bool:
    """Fast prefix check: True when leading magic bytes match OOXML (.xlsx ZIP) or OLE2 (.xls)."""
    return has_zip_magic(data) or has_ole2_magic(data)


def _zip_contains_xlsx_entries(data: bytes) -> bool:
    """Return True when ZIP bytes contain OOXML Excel workbook entries (e.g. xl/workbook.xml)."""
    try:
        with zipfile.ZipFile(io.BytesIO(data)) as archive:
            names = {name.lower() for name in archive.namelist()}
            return 'xl/workbook.xml' in names or any(name.startswith('xl/') for name in names)
    except zipfile.BadZipFile:
        return False


def detect_file_type(data: bytes) -> str:
    """Identify the file type from its magic bytes / container header."""
    if not data:
        return 'unknown'

    if has_zip_magic(data):
        return 'xlsx' if _zip_contains_xlsx_entries(data) else 'zip'

    if data.startswith((ZIP_EMPTY_MAGIC, ZIP_SPANNED_MAGIC)):
        return 'zip'

    if has_ole2_magic(data):
        return 'xls'

    for signature, kind in _OTHER_SIGNATURES:
        if data.startswith(signature):
            return kind

    return 'unknown'


def is_xlsx_bytes(data: bytes) -> bool:
    """Return True when ``data`` is a valid OOXML Excel (.xlsx) container."""
    return detect_file_type(data) == 'xlsx'


def is_excel_bytes(data: bytes) -> bool:
    """Return True when ``data`` is an Excel file (.xlsx OOXML or .xls OLE2) by magic bytes."""
    return detect_file_type(data) in ('xlsx', 'xls')


def is_excel_file(path: Path) -> bool:
    """Return True when ``path`` is a regular file whose magic bytes/header identify it as Excel."""
    try:
        if not path.is_file():
            return False
        with path.open('rb') as handle:
            prefix = handle.read(8)
        if not has_excel_magic(prefix):
            return False
        if has_ole2_magic(prefix):
            return True
        return is_xlsx_bytes(path.read_bytes())
    except OSError:
        return False
