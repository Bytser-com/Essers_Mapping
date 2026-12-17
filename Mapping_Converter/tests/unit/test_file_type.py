"""Unit tests for magic-byte / file-header detection in Mapping_Converter."""
from __future__ import annotations

import io
import zipfile

import openpyxl
import pytest

from scripts.file_type import (
    detect_file_type,
    has_excel_magic,
    is_excel_bytes,
    is_excel_file,
    is_xlsx_bytes,
)


def _valid_xlsx_bytes() -> bytes:
    wb = openpyxl.Workbook()
    buf = io.BytesIO()
    wb.save(buf)
    return buf.getvalue()


def _plain_zip_bytes() -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, 'w') as zf:
        zf.writestr('notes.txt', 'hello world')
    return buf.getvalue()


def test_detects_valid_xlsx_regardless_of_filename(tmp_path):
    data = _valid_xlsx_bytes()
    assert has_excel_magic(data) is True
    assert is_xlsx_bytes(data) is True
    assert is_excel_bytes(data) is True
    assert detect_file_type(data) == 'xlsx'

    no_ext = tmp_path / 'proposal_payload'
    no_ext.write_bytes(data)
    assert is_excel_file(no_ext) is True


def test_detects_ole2_xls_magic_bytes(tmp_path):
    ole2 = b'\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1' + b'\x00' * 16
    assert has_excel_magic(ole2) is True
    assert is_xlsx_bytes(ole2) is False
    assert is_excel_bytes(ole2) is True
    assert detect_file_type(ole2) == 'xls'

    xls_file = tmp_path / 'legacy_workbook.bin'
    xls_file.write_bytes(ole2)
    assert is_excel_file(xls_file) is True


def test_rejects_plain_zip_as_not_xlsx(tmp_path):
    plain_zip = _plain_zip_bytes()
    assert has_excel_magic(plain_zip) is True
    assert is_xlsx_bytes(plain_zip) is False
    assert is_excel_bytes(plain_zip) is False
    assert detect_file_type(plain_zip) == 'zip'

    fake_xlsx = tmp_path / 'fake.xlsx'
    fake_xlsx.write_bytes(plain_zip)
    assert is_excel_file(fake_xlsx) is False


@pytest.mark.parametrize(('payload', 'expected'), [
    (b'', 'unknown'),
    (b'%PDF-1.4', 'pdf'),
    (b'\x89PNG\r\n\x1a\n', 'png'),
    (b'plain text', 'unknown'),
])
def test_rejects_non_excel_payloads(payload, expected):
    assert is_excel_bytes(payload) is False
    assert detect_file_type(payload) == expected
