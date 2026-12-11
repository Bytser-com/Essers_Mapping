"""routers/convert.py is no longer an HTTP endpoint: only POST /approve creates packages.

The conversion function is kept for reuse, so it is tested directly here instead of via
POST /convert, /convert-and-upload or /convert/save.
"""
import asyncio
import io
import json

import openpyxl
import pytest
from fastapi import HTTPException, UploadFile
from fastapi.testclient import TestClient

from api import app
from routers import convert as convert_router
from scripts.errors import StorageError
from services.storage import LocalStorage


def proposal_xlsx():
    wb = openpyxl.Workbook()
    ws = wb.active
    ws.title = 'Mapping Proposal'
    ws.append(['Category'])
    ws.append(['Target segment path', 'Target field name', 'Source full path'])
    ws.append(['/DEST/HEADER', 'DOC_NUM', '/SRC/HEADER/NUMBER'])
    buf = io.BytesIO()
    wb.save(buf)
    return buf.getvalue()


@pytest.fixture
def packages_root(tmp_path):
    return tmp_path / 'packages'


@pytest.fixture
def storage(packages_root, monkeypatch):
    monkeypatch.setenv('SFTP_SHARED_PACKAGES_DIR', '/Packages')
    return LocalStorage(packages_root)


FORM = {'company': 'Nouryon', 'version': 'v4', 'proposal_type': 'outbound',
        'user_created': 'analist_a', 'package_version': '1.0.0'}


def convert(storage, filename='proposal.xlsx', content=None, **overrides):
    """Call convert_and_upload_proposal directly, as the (removed) route did."""
    upload = UploadFile(file=io.BytesIO(proposal_xlsx() if content is None else content), filename=filename)
    return asyncio.run(convert_router.convert_and_upload_proposal(
        file=upload, storage=storage, **{**FORM, **overrides}))


@pytest.mark.parametrize(('filename', 'content', 'detail'), [
    ('data.txt', b'plain text', 'Only Excel files'),
    ('empty.xlsx', b'', 'empty'),
    ('corrupt.xlsx', b'not a zip or excel', 'Failed to parse Excel workbook'),
])
def test_convert_rejects_unusable_files(storage, filename, content, detail):
    with pytest.raises(HTTPException) as error:
        convert(storage, filename=filename, content=content)
    assert error.value.status_code == 400
    assert detail in error.value.detail


def test_convert_stores_the_package(storage, packages_root):
    result = convert(storage)

    assert result.status == 'success'
    assert result.sftp_path == '/Packages/nouryon/v4/outbound/MPackage.json'
    assert (result.company, result.version, result.proposal_type) == ('nouryon', 'v4', 'outbound')
    assert result.mapping_count == 1
    assert result.package.meta.package_version == '1.0.0'
    stored = json.loads((packages_root / 'nouryon/v4/outbound/MPackage.json').read_text(encoding='utf-8'))
    assert stored['mappings'][0]['target_path'] == '/DEST/HEADER/DOC_NUM'


@pytest.mark.parametrize('field', ['company', 'version', 'proposal_type'])
def test_convert_requires_the_form_fields(storage, field):
    with pytest.raises(HTTPException) as error:
        convert(storage, **{field: '  '})
    assert error.value.status_code == 400


def test_convert_returns_502_when_storage_fails(storage, monkeypatch):
    def broken(*args, **kwargs):
        raise StorageError('Cannot connect to SFTP')

    monkeypatch.setattr(convert_router, 'save_mapping_package', broken)
    with pytest.raises(HTTPException) as error:
        convert(storage)

    assert error.value.status_code == 502
    assert error.value.detail == 'De bestanden zijn tijdelijk niet bereikbaar'


@pytest.mark.parametrize('path', ['/convert', '/convert-and-upload', '/convert/save'])
def test_convert_routes_are_not_exposed(path):
    """Story 318: packages are only created through POST /approve."""
    response = TestClient(app).post(path, files={'file': ('proposal.xlsx', proposal_xlsx())}, data=FORM)
    assert response.status_code in (404, 405)


def test_packages_storage_dependency(monkeypatch):
    monkeypatch.setenv('SFTP_SHARED_HOST', '')
    assert isinstance(convert_router.get_packages_storage(), LocalStorage)


def test_convert_surfaces_mapping_conversion_error_details(storage):
    wb = openpyxl.Workbook()
    ws = wb.active
    ws.title = 'Mapping Proposal'
    ws.append(['IDENTIFICATION', 'SOURCE', '', '', 'TARGET', '', '', 'PROPOSED MAPPING LOGIC', ''])
    ws.append([
        'Mapping ID',
        'Source parent path', 'Source segment name', 'Source field name',
        'Target parent path', 'Target segment name', 'Target field name',
        'Proposed rule type', 'Transformation logic',
    ])
    ws.append([
        'MP-009', '/DELVRY03/IDOC', 'E1EDL20', 'INCO2_L',
        '/SHP_OBDLV_SAVE_REPLICA05/IDOC', 'E1BPOBDLVHDR', 'INCOTERMS2',
        'FALLBACK', 'Use INCO2_L if filled, else INCO2',
    ])
    buf = io.BytesIO()
    wb.save(buf)

    with pytest.raises(HTTPException) as error:
        convert(storage, content=buf.getvalue())
    assert error.value.status_code == 400
    assert 'Row 3 (MP-009)' in error.value.detail
