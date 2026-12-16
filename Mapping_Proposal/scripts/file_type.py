"""Magic-byte / file-header detection for uploaded and incoming files.

File types are identified from their leading bytes rather than trusting filename extensions.
"""
from __future__ import annotations

import re
from pathlib import Path

HEADER_READ_BYTES = 1024

_BINARY_SIGNATURES: tuple[tuple[bytes, str], ...] = (
    (b'\x50\x4b\x03\x04', 'zip'),
    (b'\x50\x4b\x05\x06', 'zip'),
    (b'\x50\x4b\x07\x08', 'zip'),
    (b'\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1', 'xls'),
    (b'%PDF-', 'pdf'),
    (b'\x89PNG\r\n\x1a\n', 'png'),
    (b'\xff\xd8\xff', 'jpeg'),
    (b'GIF87a', 'gif'),
    (b'GIF89a', 'gif'),
    (b'\x1f\x8b', 'gzip'),
    (b'\x7fELF', 'elf'),
)

_XML_DECL_RE = re.compile(r'^<\?xml(?=[\s?])', re.IGNORECASE)
_XML_TAG_RE = re.compile(r'^<[A-Za-z_:]')
_HTML_START_RE = re.compile(r'^<(?:!doctype\s+html|html(?=[\s>/]))', re.IGNORECASE)


def _decode_header_text(data: bytes) -> str | None:
    """Decode the leading header bytes into text, honoring Unicode BOMs and rejecting binary NULs."""
    if not data:
        return None
    sample = data[:HEADER_READ_BYTES]

    if sample.startswith(b'\x00\x00\xfe\xff'):
        raw = sample[4:]
        raw = raw[: len(raw) - (len(raw) % 4)]
        try:
            return raw.decode('utf-32-be')
        except UnicodeDecodeError:
            return None
    if sample.startswith(b'\xff\xfe\x00\x00'):
        raw = sample[4:]
        raw = raw[: len(raw) - (len(raw) % 4)]
        try:
            return raw.decode('utf-32-le')
        except UnicodeDecodeError:
            return None
    if sample.startswith(b'\xfe\xff'):
        raw = sample[2:]
        raw = raw[: len(raw) - (len(raw) % 2)]
        try:
            return raw.decode('utf-16-be')
        except UnicodeDecodeError:
            return None
    if sample.startswith(b'\xff\xfe'):
        raw = sample[2:]
        raw = raw[: len(raw) - (len(raw) % 2)]
        try:
            return raw.decode('utf-16-le')
        except UnicodeDecodeError:
            return None
    if sample.startswith(b'\xef\xbb\xbf'):
        sample = sample[3:]

    # UTF-16 without BOM starting with '<' (either BE 0x00 0x3C or LE 0x3C 0x00)
    if len(sample) >= 2 and sample[0] == 0x00 and sample[1] == 0x3C:
        raw = sample[: len(sample) - (len(sample) % 2)]
        try:
            return raw.decode('utf-16-be')
        except UnicodeDecodeError:
            return None
    if len(sample) >= 2 and sample[0] == 0x3C and sample[1] == 0x00:
        raw = sample[: len(sample) - (len(sample) % 2)]
        try:
            return raw.decode('utf-16-le')
        except UnicodeDecodeError:
            return None

    if b'\x00' in sample:
        return None

    # Trim up to 3 trailing bytes if the 1024-byte slice cut through a multi-byte UTF-8 character
    for trim in range(4):
        chunk = sample[: len(sample) - trim] if trim else sample
        try:
            return chunk.decode('utf-8')
        except UnicodeDecodeError:
            continue
    return None


def detect_file_type(data: bytes) -> str:
    """Identify the file type from its magic bytes / leading header."""
    if not data:
        return 'unknown'

    for signature, kind in _BINARY_SIGNATURES:
        if data.startswith(signature):
            return kind

    text = _decode_header_text(data)
    if text is None:
        return 'unknown'

    stripped = text.lstrip(' \t\r\n')
    if not stripped:
        return 'unknown'

    if _HTML_START_RE.match(stripped):
        return 'html'

    if _XML_DECL_RE.match(stripped):
        return 'xml'

    if stripped.startswith('<!--'):
        after_comment = stripped
        while after_comment.startswith('<!--'):
            end = after_comment.find('-->')
            if end == -1:
                return 'xml'
            after_comment = after_comment[end + 3:].lstrip(' \t\r\n')
        if not after_comment or _XML_DECL_RE.match(after_comment) or (
            _XML_TAG_RE.match(after_comment) and not _HTML_START_RE.match(after_comment)
        ):
            return 'xml'
        return 'unknown'

    if _XML_TAG_RE.match(stripped):
        return 'xml'

    if stripped[0] in ('{', '['):
        return 'json'

    return 'unknown'


def is_xml_bytes(data: bytes) -> bool:
    """Return True when the raw bytes have an XML file header / magic signature."""
    return detect_file_type(data) == 'xml'


def is_xml_file(path: Path) -> bool:
    """Return True when ``path`` is a regular file whose leading bytes identify it as XML."""
    try:
        if not path.is_file():
            return False
        with path.open('rb') as handle:
            header = handle.read(HEADER_READ_BYTES)
    except OSError:
        return False
    return is_xml_bytes(header)


def find_xml_files(directory: Path) -> list[Path]:
    """Return sorted regular non-hidden XML files directly in ``directory`` based on file headers."""
    if not directory.is_dir():
        return []
    result: list[Path] = []
    for entry in sorted(directory.iterdir()):
        if entry.name.startswith('.'):
            continue
        if is_xml_file(entry):
            result.append(entry)
    return result
