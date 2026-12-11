"""Checks of services/upload_files.py and the upload settings (user story 292)."""
from __future__ import annotations

import asyncio

import pytest

from scripts import config
from services import upload_files
from services.upload_files import UploadLimits, UploadRejected, checked_file_names, save_uploaded_files

XML_ONLY = UploadLimits(max_files=5, max_file_bytes=1024, max_total_bytes=4096, allowed_extensions=('.xml',))


class FakeUpload:
    """Stands in for FastAPI's UploadFile and remembers how much was asked per read."""

    def __init__(self, content: bytes) -> None:
        self.content = content
        self.position = 0
        self.read_sizes: list[int] = []

    async def read(self, size: int = -1) -> bytes:
        self.read_sizes.append(size)
        if size < 0:
            size = len(self.content) - self.position
        chunk = self.content[self.position:self.position + size]
        self.position += len(chunk)
        return chunk


def test_files_are_read_in_chunks_and_never_at_once(tmp_path):
    """TC-292-04: files are read in chunks, never at once."""
    content = b'<root>' + b'x' * (3 * upload_files.CHUNK_BYTES) + b'</root>'
    file = FakeUpload(content)
    limits = UploadLimits(5, len(content), len(content), ('.xml',))

    asyncio.run(save_uploaded_files([file], ['big.xml'], tmp_path / 'upload', limits))

    assert (tmp_path / 'upload' / 'big.xml').read_bytes() == content
    assert set(file.read_sizes) == {upload_files.CHUNK_BYTES}
    assert len(file.read_sizes) >= 4


def test_reading_stops_as_soon_as_a_file_is_too_large(tmp_path):
    """TC-292-04: reading stops as soon as a file is too large."""
    file = FakeUpload(b'<r>' + b'x' * (10 * upload_files.CHUNK_BYTES) + b'</r>')
    limits = UploadLimits(5, upload_files.CHUNK_BYTES, 100 * upload_files.CHUNK_BYTES, ('.xml',))

    with pytest.raises(UploadRejected) as rejected:
        asyncio.run(save_uploaded_files([file], ['big.xml'], tmp_path / 'upload', limits))

    assert rejected.value.status_code == 413
    assert len(file.read_sizes) == 2


def test_only_the_last_part_of_a_name_is_kept():
    """TC-292-03: only the last part of a name is kept."""
    assert checked_file_names(['../a.xml', 'dir\\b.xml', 'C:\\data\\c.xml'], XML_ONLY) == ['a.xml', 'b.xml', 'c.xml']


def test_no_files_gives_a_clear_message():
    """TC-292-05: no files gives a clear message."""
    with pytest.raises(UploadRejected, match='kies eerst een XML-bestand'):
        checked_file_names([], XML_ONLY)


@pytest.mark.parametrize('name', ['', None, 'nul.xml', 'LPT1.xml', 'tab\t.xml'])
def test_empty_reserved_and_control_character_names_are_invalid(name):
    """TC-292-03: empty, reserved and control character names are invalid."""
    with pytest.raises(UploadRejected, match='is ongeldig'):
        checked_file_names([name], XML_ONLY)


def test_several_file_types_give_one_clear_message():
    """TC-292-01: XML, JSON and EDI are accepted, others refused."""
    limits = UploadLimits(5, 1024, 4096, ('.xml', '.json', '.edi'))

    assert checked_file_names(['a.xml', 'b.json', 'c.EDI'], limits) == ['a.xml', 'b.json', 'c.edi']
    with pytest.raises(UploadRejected, match='geen XML-, JSON- of EDI-bestand'):
        checked_file_names(['d.pdf'], limits)


def test_xml_json_and_edi_are_allowed_by_default(monkeypatch):
    """TC-292-02: XML, JSON and EDI are allowed by default."""
    monkeypatch.delenv('UPLOAD_ALLOWED_EXTENSIONS', raising=False)

    assert config.upload_allowed_extensions() == ('.xml', '.json', '.edi')


def test_a_single_allowed_type_gives_a_short_message():
    """TC-292-05: one allowed type gives a short message."""
    with pytest.raises(UploadRejected, match='^Upload mislukt: dit is geen XML-bestand.$'):
        checked_file_names(['a.json'], XML_ONLY)


def test_limits_come_from_the_environment(monkeypatch):
    """TC-292-02: the limits come from the settings."""
    monkeypatch.setenv('UPLOAD_MAX_FILES', '7')
    monkeypatch.setenv('UPLOAD_MAX_FILE_BYTES', '1000')
    monkeypatch.setenv('UPLOAD_MAX_TOTAL_BYTES', '5000')
    monkeypatch.setenv('UPLOAD_ALLOWED_EXTENSIONS', 'XML, .json ,')

    assert UploadLimits.from_config() == UploadLimits(7, 1000, 5000, ('.xml', '.json'))


def test_invalid_or_missing_settings_fall_back_to_the_defaults(monkeypatch):
    """TC-292-02: invalid or missing settings use the defaults."""
    monkeypatch.setenv('UPLOAD_MAX_FILES', 'many')
    monkeypatch.delenv('UPLOAD_MAX_FILE_BYTES', raising=False)
    monkeypatch.delenv('UPLOAD_MAX_TOTAL_BYTES', raising=False)
    monkeypatch.setenv('UPLOAD_ALLOWED_EXTENSIONS', ' , ')

    assert config.upload_max_files() == 50
    assert config.upload_max_file_bytes() == 25 * 1024 * 1024
    assert config.upload_max_total_bytes() == 45 * 1024 * 1024
    assert config.upload_allowed_extensions() == ('.xml', '.json', '.edi')


def test_stale_staging_cleanup_without_a_source_folder_does_nothing(tmp_path):
    """TC-292-06: no source folder yet is not an error."""
    upload_files.remove_stale_staging(tmp_path / 'missing')

    assert not (tmp_path / 'missing').exists()


def test_a_name_is_measured_in_bytes_not_in_characters():
    """TC-292-03: a name of 100 characters with accents is too long for the file system."""
    with pytest.raises(UploadRejected, match='is ongeldig'):
        checked_file_names(['é' * 100 + '.xml'], XML_ONLY)
    assert checked_file_names(['e' * 100 + '.xml'], XML_ONLY) == ['e' * 100 + '.xml']
