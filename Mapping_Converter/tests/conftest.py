"""Shared pytest fixtures and workbook builders for the Mapping Converter tests.

Tests never use the real SFTP server: they use a temporary folder (LocalStorage).
"""
import io

import openpyxl
import pytest

from services.storage import LocalStorage

V7_GROUP_HEADERS = [
    'IDENTIFICATION', 'SOURCE', '', '', 'TARGET', '', '', 'PROPOSED MAPPING LOGIC', '',
]
V7_COLUMN_HEADERS = [
    'Mapping ID',
    'Source parent path', 'Source segment name', 'Source field name',
    'Target parent path', 'Target segment name', 'Target field name',
    'Proposed rule type', 'Transformation logic',
]


def make_v7_workbook(data_rows: list[list]) -> bytes:
    """Create a minimal v7-layout Excel workbook in memory for tests."""
    wb = openpyxl.Workbook()
    ws = wb.active
    ws.title = 'Mapping Proposal'
    ws.append(V7_GROUP_HEADERS)
    ws.append(V7_COLUMN_HEADERS)
    for row in data_rows:
        ws.append(row)
    buf = io.BytesIO()
    wb.save(buf)
    return buf.getvalue()


@pytest.fixture
def proposals_root(tmp_path):
    root = tmp_path / 'proposals'
    root.mkdir()
    return root


@pytest.fixture
def proposals_storage(proposals_root):
    return LocalStorage(proposals_root)


@pytest.fixture(autouse=True)
def _default_auth_disabled_for_legacy_tests(request, monkeypatch):
    """Allow legacy unit/API tests to run without Keycloak unless testing auth explicitly."""
    if 'test_auth' not in request.node.nodeid:
        monkeypatch.setenv('AUTH_ENABLED', 'false')
