"""Unit tests for magic-byte / file-header detection in Mapping_Proposal."""
from __future__ import annotations

import pytest

from scripts.file_type import detect_file_type, find_xml_files, is_xml_bytes, is_xml_file


@pytest.mark.parametrize('payload', [
    b'<?xml version="1.0" encoding="UTF-8"?><Order/>',
    b'   \n\t<?xml version="1.0"?><Order/>',
    b'\xef\xbb\xbf<?xml version="1.0"?><Order/>',
    b'\xef\xbb\xbf<Order><Id>1</Id></Order>',
    '<Order/>'.encode('utf-16-le'),
    '<Order/>'.encode('utf-16-be'),
    b'\xfe\xff' + '<?xml version="1.0"?><Order/>'.encode('utf-16-be'),
    b'\xff\xfe' + '<?xml version="1.0"?><Order/>'.encode('utf-16-le'),
    b'<!-- header comment -->\n<Order/>',
    b'<ns:Order xmlns:ns="urn:test"/>',
])
def test_is_xml_bytes_accepts_valid_xml_headers(payload):
    assert is_xml_bytes(payload) is True
    assert detect_file_type(payload) == 'xml'


@pytest.mark.parametrize(('payload', 'expected_kind'), [
    (b'', 'unknown'),
    (b'   \n\t  ', 'unknown'),
    (b'%PDF-1.4\n%...', 'pdf'),
    (b'\x50\x4b\x03\x04\x14\x00', 'zip'),
    (b'\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1', 'xls'),
    (b'\x89PNG\r\n\x1a\n', 'png'),
    (b'{"customer": "Ostavel"}', 'json'),
    (b'<!DOCTYPE html><html><body>hi</body></html>', 'html'),
    (b'<html><body>hi</body></html>', 'html'),
    (b'plain text content', 'unknown'),
    (b'\x00\x01\x02<Order/>', 'unknown'),
])
def test_is_xml_bytes_rejects_non_xml_headers(payload, expected_kind):
    assert is_xml_bytes(payload) is False
    assert detect_file_type(payload) == expected_kind


def test_find_xml_files_uses_headers_not_extensions(tmp_path):
    (tmp_path / 'order_no_ext').write_bytes(b'<?xml version="1.0"?><Order/>')
    (tmp_path / 'order.dat').write_bytes(b'<Order><Id>2</Id></Order>')
    (tmp_path / 'fake.xml').write_bytes(b'%PDF-1.4 fake pdf')
    (tmp_path / 'upload.json').write_text('{"customer": "Ostavel"}', encoding='utf-8')
    (tmp_path / '.hidden').write_bytes(b'<Order/>')

    found = find_xml_files(tmp_path)

    assert [p.name for p in found] == ['order.dat', 'order_no_ext']
    assert is_xml_file(tmp_path / 'order_no_ext') is True
    assert is_xml_file(tmp_path / 'fake.xml') is False
