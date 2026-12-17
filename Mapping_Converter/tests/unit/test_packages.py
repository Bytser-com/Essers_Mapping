"""Unit tests for services/packages.py: naming and storing mapping packages."""
import io
import json
from datetime import UTC, datetime

import openpyxl
import pytest

from scripts import config
from scripts.mapping_expressions import FieldExpression
from scripts.models import MappingEntry, MappingPackage, PackageMeta
from services.packages import (
    build_package_path,
    convert_excel_to_package,
    describe_packages_server,
    format_semver,
    normalize_slug,
    normalize_version,
    remote_package_path,
    save_mapping_package,
    set_active_version,
)
from services.storage import LocalStorage

NOW = datetime(2026, 11, 20, 10, 0, tzinfo=UTC)


@pytest.fixture
def packages_root(tmp_path):
    return tmp_path / 'packages'


@pytest.fixture
def packages_storage(packages_root):
    return LocalStorage(packages_root)


@pytest.fixture(autouse=True)
def packages_dir(monkeypatch):
    monkeypatch.setenv('SFTP_SHARED_PACKAGES_DIR', '/Packages')


@pytest.mark.parametrize(('value', 'expected'), [
    (3, 'v3'), ('3', 'v3'), ('v3', 'v3'), ('V4', 'v4'), ('version12', 'v12'), ('', 'v1'),
])
def test_normalize_version(value, expected):
    assert normalize_version(value) == expected


@pytest.mark.parametrize(('value', 'expected'), [
    ('1.0.0', '1.0.0'), ('v3', '3.0.0'), ('4', '4.0.0'), ('V12', '12.0.0'), ('', '1.0.0'),
])
def test_format_semver(value, expected):
    assert format_semver(value) == expected


@pytest.mark.parametrize(('value', 'expected'), [
    ('Nouryon', 'nouryon'), ('  Inbound  ', 'inbound'), ('Order Message 01', 'order_message_01'),
])
def test_normalize_slug(value, expected):
    assert normalize_slug(value) == expected


def test_build_package_path_is_normalized():
    assert build_package_path('nouryon', 'v3', 'inbound') == 'nouryon/v3/inbound/MPackage.json'
    assert build_package_path('Kelmont', 2, 'Inbound') == 'kelmont/v2/inbound/MPackage.json'


def test_remote_package_path_uses_the_packages_dir():
    assert remote_package_path('nouryon/v4/outbound/MPackage.json') == '/Packages/nouryon/v4/outbound/MPackage.json'


def test_save_mapping_package_attaches_metadata_and_writes_json(packages_root, packages_storage):
    package = MappingPackage(mappings=[
        MappingEntry(
            mapping_type='1:1',
            target_path='/C/D',
            data_type='S',
            expression=FieldExpression(path='/A/B'),
        ),
    ])

    path = save_mapping_package(packages_storage, package, 'Nouryon', '1', 'Inbound',
                                user_created='analist_b', package_version='1.0.0', now=NOW)

    assert path == '/Packages/nouryon/v1/inbound/MPackage.json'
    assert package.meta == PackageMeta(client_name='nouryon', package_version='1.0.0', package_type='inbound',
                                       date_created='2026-11-20T10:00:00Z', user_created='analist_b')
    stored = json.loads((packages_root / 'nouryon/v1/inbound/MPackage.json').read_text(encoding='utf-8'))
    assert stored['schema_version'] == '3.0'
    assert stored['meta']['client_name'] == 'nouryon'
    assert stored['mappings'] == [{
        'mapping_type': '1:1',
        'target_path': '/C/D',
        'data_type': 'S',
        'expression': {'type': 'field', 'path': '/A/B'},
    }]


def test_approval_description_is_stored_in_the_package_metadata(packages_root, packages_storage):
    """TC-187-01: the description given when approving is saved with the new version."""
    package = MappingPackage()

    save_mapping_package(packages_storage, package, 'nouryon', 'v1', 'inbound',
                         description='Leverdatum mapt nu op DeliveryDate', now=NOW)

    stored = json.loads((packages_root / 'nouryon/v1/inbound/MPackage.json').read_text(encoding='utf-8'))
    assert stored['meta']['description'] == 'Leverdatum mapt nu op DeliveryDate'


def test_empty_approval_description_is_stored_as_null(packages_root, packages_storage):
    save_mapping_package(packages_storage, MappingPackage(), 'nouryon', 'v1', 'inbound', description='', now=NOW)

    stored = json.loads((packages_root / 'nouryon/v1/inbound/MPackage.json').read_text(encoding='utf-8'))
    assert stored['meta']['description'] is None


def test_whitespace_approval_description_is_normalized(packages_root, packages_storage):
    save_mapping_package(packages_storage, MappingPackage(), 'nouryon', 'v1', 'inbound', description='   \t\n ', now=NOW)
    stored_blank = json.loads((packages_root / 'nouryon/v1/inbound/MPackage.json').read_text(encoding='utf-8'))
    assert stored_blank['meta']['description'] is None

    save_mapping_package(packages_storage, MappingPackage(), 'nouryon', 'v2', 'inbound',
                         description='  Bijgewerkte mapping  ', now=NOW)
    stored_trimmed = json.loads((packages_root / 'nouryon/v2/inbound/MPackage.json').read_text(encoding='utf-8'))
    assert stored_trimmed['meta']['description'] == 'Bijgewerkte mapping'


def test_existing_metadata_is_kept(packages_storage):
    meta = PackageMeta(client_name='x', package_version='9.9.9', package_type='y', date_created='2020-01-01T00:00:00Z')
    package = MappingPackage(meta=meta)

    save_mapping_package(packages_storage, package, 'Nouryon', 'v2', 'inbound')

    assert package.meta == meta


def test_package_version_defaults_to_the_folder_version(packages_storage):
    package = MappingPackage()
    save_mapping_package(packages_storage, package, 'nouryon', 'v4', 'outbound', now=NOW)
    assert package.meta.package_version == '4.0.0'
    assert package.meta.user_created == 'analist_a'


def test_convert_excel_to_package(packages_root, packages_storage):
    wb = openpyxl.Workbook()
    ws = wb.active
    ws.title = 'Mapping Proposal'
    ws.append(['Target segment path', 'Target field name', 'Source full path'])
    ws.append(['/ORDER/HEADER', 'ORDER_NUM', '/INVOICE/INV_NUM'])
    buf = io.BytesIO()
    wb.save(buf)

    package, path = convert_excel_to_package(packages_storage, buf.getvalue(), 'Nouryon', 'v4', 'outbound')

    assert len(package.mappings) == 1
    assert path == '/Packages/nouryon/v4/outbound/MPackage.json'
    assert (packages_root / 'nouryon/v4/outbound/MPackage.json').is_file()


def test_describe_packages_server(monkeypatch):
    monkeypatch.setattr(config, '_env_loaded', True)
    monkeypatch.setenv('SFTP_SHARED_HOST', 'sftp-shared')
    monkeypatch.setenv('SFTP_SHARED_PORT', '22')
    assert describe_packages_server() == 'sftp-shared:22'

    monkeypatch.setenv('SFTP_SHARED_HOST', '')
    assert describe_packages_server() == 'local-filesystem'


def test_new_version_becomes_the_active_version(packages_root, packages_storage):
    """TC-187-01: a customer without active.json gets the new version as active version."""
    set_active_version(packages_storage, 'Nouryon', '1', 'Inbound', updated_by='analist_b', now=NOW)

    active = json.loads((packages_root / 'nouryon/active.json').read_text(encoding='utf-8'))
    assert active == {'inbound': {'version': 'v1', 'updated_at': '2026-11-20T10:00:00Z', 'updated_by': 'analist_b'}}


def test_active_version_of_the_other_type_is_kept(packages_root, packages_storage):
    """TC-187-01: activating a new inbound version replaces only the inbound entry."""
    (packages_root / 'nouryon').mkdir(parents=True)
    (packages_root / 'nouryon/active.json').write_text(json.dumps({
        'inbound': {'version': 'v3', 'updated_at': '2024-10-15T14:30:00Z', 'updated_by': 'lead_analyst'},
        'outbound': {'version': 'v1', 'updated_at': '2024-10-01T10:00:00Z', 'updated_by': 'analist_a'},
    }), encoding='utf-8')

    set_active_version(packages_storage, 'nouryon', 'v4', 'inbound', updated_by='analist_b', now=NOW)

    active = json.loads((packages_root / 'nouryon/active.json').read_text(encoding='utf-8'))
    assert active['inbound']['version'] == 'v4'
    assert active['outbound'] == {'version': 'v1', 'updated_at': '2024-10-01T10:00:00Z', 'updated_by': 'analist_a'}


def test_active_version_in_an_older_types_block_is_updated(packages_root, packages_storage):
    (packages_root / 'nouryon').mkdir(parents=True)
    (packages_root / 'nouryon/active.json').write_text(json.dumps({'types': {'inbound': {'version': 'v1'}}}),
                                                       encoding='utf-8')

    set_active_version(packages_storage, 'nouryon', 'v2', 'inbound', now=NOW)

    active = json.loads((packages_root / 'nouryon/active.json').read_text(encoding='utf-8'))
    assert active['types']['inbound']['version'] == 'v2'
    assert 'inbound' not in active


def test_invalid_active_json_is_replaced(packages_root, packages_storage):
    (packages_root / 'nouryon').mkdir(parents=True)
    (packages_root / 'nouryon/active.json').write_text('not json', encoding='utf-8')

    set_active_version(packages_storage, 'nouryon', 'v2', 'outbound', now=NOW)

    active = json.loads((packages_root / 'nouryon/active.json').read_text(encoding='utf-8'))
    assert active == {'outbound': {'version': 'v2', 'updated_at': '2026-11-20T10:00:00Z', 'updated_by': 'analist_a'}}


def test_concurrent_set_active_version_preserves_both_types(packages_root, packages_storage):
    import threading
    import time
    from contextlib import contextmanager

    class SlowWriteStorage:
        def __init__(self, inner):
            self._inner = inner

        @contextmanager
        def session(self):
            with self._inner.session() as inner_s:
                class SlowSession:
                    def exists(self, path):
                        return inner_s.exists(path)

                    def read_text(self, path):
                        text = inner_s.read_text(path)
                        time.sleep(0.05)
                        return text

                    def make_dirs(self, path):
                        inner_s.make_dirs(path)

                    def write_text(self, path, text):
                        time.sleep(0.05)
                        inner_s.write_text(path, text)

                yield SlowSession()

    slow = SlowWriteStorage(packages_storage)
    barrier = threading.Barrier(2)

    def activate(proposal_type: str, version: str):
        barrier.wait()
        set_active_version(slow, 'nouryon', version, proposal_type, now=NOW)

    t1 = threading.Thread(target=activate, args=('inbound', 'v2'))
    t2 = threading.Thread(target=activate, args=('outbound', 'v3'))
    t1.start()
    t2.start()
    t1.join()
    t2.join()

    active = json.loads((packages_root / 'nouryon/active.json').read_text(encoding='utf-8'))
    assert active['inbound']['version'] == 'v2'
    assert active['outbound']['version'] == 'v3'
