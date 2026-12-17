"""POST /upload refuses unsafe uploads before anything is stored (user story 292).

Every refused upload: HTTP 400 or 413 with a message for the analist, no proposal on the
SFTP storage and no files or staging folders left in the source folder.
"""
from __future__ import annotations

import json

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from routers import upload as upload_router
from services.proposals import ProposalStore


@pytest.fixture
def incoming(tmp_path, monkeypatch):
    folder = tmp_path / 'source'
    monkeypatch.setattr(upload_router, 'incoming_dir', lambda: folder)
    return folder


@pytest.fixture
def store(tmp_path):
    return ProposalStore(tmp_path / 'sftp-shared' / 'proposals')


@pytest.fixture
def client(incoming, store):
    app = FastAPI()
    app.include_router(upload_router.router)
    app.dependency_overrides[upload_router.get_proposal_store] = lambda: store
    return TestClient(app)


def xml(name: str, content: bytes = b'<root />'):
    return ('files', (name, content, 'text/xml'))


def upload(client, *files):
    return client.post('/upload', data={'customer_name': 'Ostavel', 'proposal_type': 'inbound'}, files=list(files))


def assert_nothing_stored(incoming, store):
    assert not incoming.exists() or list(incoming.iterdir()) == []
    assert store.list_proposals() == []


def test_a_correct_upload_within_the_limits_is_accepted(client, incoming, store, monkeypatch):
    """TC-292-02: an upload within the limits is accepted."""
    monkeypatch.setenv('UPLOAD_MAX_FILES', '2')
    monkeypatch.setenv('UPLOAD_MAX_FILE_BYTES', '100')

    response = upload(client, xml('order_1.xml', b'<a>1</a>'), xml('order_2.xml', b'<b>2</b>'))

    assert response.status_code == 201
    [folder] = list(incoming.iterdir())
    assert not folder.name.startswith('.')
    assert (folder / 'order_1.xml').read_bytes() == b'<a>1</a>'
    assert len(store.list_proposals()) == 1


def test_more_files_than_allowed_are_refused(client, incoming, store, monkeypatch):
    """TC-292-02: more files than allowed are refused."""
    monkeypatch.setenv('UPLOAD_MAX_FILES', '2')

    response = upload(client, xml('a.xml'), xml('b.xml'), xml('c.xml'))

    assert response.status_code == 400
    assert response.json()['detail'] == 'Upload mislukt: kies maximaal 2 bestanden per upload.'
    assert_nothing_stored(incoming, store)


def test_a_file_larger_than_allowed_is_refused(client, incoming, store, monkeypatch):
    """TC-292-02: a file larger than allowed is refused with 413."""
    monkeypatch.setenv('UPLOAD_MAX_FILE_BYTES', '20')

    response = upload(client, xml('small.xml', b'<a />'), xml('big.xml', b'<root>' + b'x' * 50 + b'</root>'))

    assert response.status_code == 413
    assert response.json()['detail'] == 'Upload mislukt: "big.xml" is groter dan 20 bytes.'
    assert_nothing_stored(incoming, store)


def test_files_that_are_together_larger_than_allowed_are_refused(client, incoming, store, monkeypatch):
    """TC-292-02: files that are together too large are refused with 413."""
    monkeypatch.setenv('UPLOAD_MAX_FILE_BYTES', str(1024 * 1024))
    monkeypatch.setenv('UPLOAD_MAX_TOTAL_BYTES', str(1024 * 1024))
    half = b'<root>' + b'x' * (600 * 1024) + b'</root>'

    response = upload(client, xml('part_1.xml', half), xml('part_2.xml', half))

    assert response.status_code == 413
    assert response.json()['detail'] == 'Upload mislukt: de bestanden zijn samen groter dan 1 MB.'
    assert_nothing_stored(incoming, store)


def test_the_same_file_name_twice_is_refused_also_with_other_case(client, incoming, store):
    """TC-292-03: the same name twice is refused, also in other case."""
    response = upload(client, xml('Order.xml'), xml('order.XML'))

    assert response.status_code == 400
    assert response.json()['detail'] == 'Upload mislukt: het bestand "order.xml" is meer dan één keer gekozen.'
    assert_nothing_stored(incoming, store)


@pytest.mark.parametrize('name', [
    '.hidden.xml',
    'CON.xml',
    'order<1>.xml',
    'order?.xml',
    'order.xml.',
    ' order.xml',
    'x' * 200 + '.xml',
])
def test_an_invalid_file_name_is_refused(client, incoming, store, name):
    """TC-292-03: an invalid file name is refused."""
    response = upload(client, xml(name))

    assert response.status_code == 400
    assert response.json()['detail'] == f'Upload mislukt: de bestandsnaam "{name}" is ongeldig.'
    assert_nothing_stored(incoming, store)


def test_a_path_with_backslashes_cannot_leave_the_upload_folder(client, incoming):
    """TC-292-03: a path with backslashes stays in the upload folder."""
    response = upload(client, xml('..\\..\\evil.xml'))

    assert response.status_code == 201
    [folder] = list(incoming.iterdir())
    assert (folder / 'evil.xml').is_file()
    assert not (incoming.parent / 'evil.xml').exists()


def test_a_file_of_another_type_is_refused(client, incoming, store):
    """TC-292-01: a file that is not XML, JSON or EDI is refused."""
    response = upload(client, ('files', ('order.pdf', b'%PDF-1.7', 'application/pdf')))

    assert response.status_code == 400
    assert response.json()['detail'] == 'Upload mislukt: dit is geen XML-, JSON- of EDI-bestand.'
    assert_nothing_stored(incoming, store)


@pytest.mark.parametrize(('name', 'content'), [
    ('order.json', b'{"order": {"id": 1, "lines": [{"sku": "A"}]}}'),
    ('order_edifact.edi', b"UNA:+.? 'UNB+UNOC:3+SENDER+ESSERS+261211:1200+1'UNH+1+ORDERS:D:96A:UN'"),
    ('order_x12.EDI', b'ISA*00*          *00*          *ZZ*SENDER         *ZZ*ESSERS         *261211*1200*U*00401*000000001*0*P*>~'),
])
def test_json_and_edi_files_are_accepted(client, incoming, name, content):
    """TC-292-01: valid JSON, EDIFACT and X12 files are accepted."""
    response = upload(client, ('files', (name, content, 'application/octet-stream')))

    assert response.status_code == 201
    [folder] = list(incoming.iterdir())
    stored = name[:-4] + '.edi' if name.endswith('.EDI') else name
    assert (folder / stored).read_bytes() == content


@pytest.mark.parametrize(('name', 'content', 'message'), [
    ('order.json', b'{"order": ', 'geen geldig JSON-bestand'),
    ('order.json', b'123', 'geen geldig JSON-bestand'),
    ('order.json', b'"just a string"', 'geen geldig JSON-bestand'),
    ('order.edi', b'<root>not edi</root>', 'geen geldig EDI-bestand (EDIFACT of X12)'),
    ('order.edi', b'UNB\x00\x01binary', 'geen geldig EDI-bestand (EDIFACT of X12)'),
])
def test_json_and_edi_files_with_wrong_content_are_refused(client, incoming, store, name, content, message):
    """TC-292-01: JSON and EDI files with wrong content are refused."""
    response = upload(client, ('files', (name, content, 'application/octet-stream')))

    assert response.status_code == 400
    assert response.json()['detail'] == f'Upload mislukt: "{name}" is {message}.'
    assert_nothing_stored(incoming, store)


def test_an_xml_file_that_is_not_well_formed_is_refused(client, incoming, store):
    """TC-292-01: XML that is not well-formed is refused."""
    response = upload(client, xml('good.xml'), xml('broken.xml', b'<root><open></root>'))

    assert response.status_code == 400
    assert response.json()['detail'] == 'Upload mislukt: "broken.xml" is geen geldig XML-bestand.'
    assert_nothing_stored(incoming, store)


def test_an_xml_file_with_entities_is_refused(client, incoming, store):
    """TC-292-01: XML with entities is refused."""
    bomb = b'<?xml version="1.0"?><!DOCTYPE r [<!ENTITY a "aaaa"><!ENTITY b "&a;&a;&a;">]><r>&b;</r>'

    response = upload(client, xml('bomb.xml', bomb))

    assert response.status_code == 400
    assert response.json()['detail'] == 'Upload mislukt: "bomb.xml" is geen geldig XML-bestand.'
    assert_nothing_stored(incoming, store)


def test_an_empty_file_is_refused(client, incoming, store):
    """TC-292-05: an empty file gives a clear message."""
    response = upload(client, xml('empty.xml', b''))

    assert response.status_code == 400
    assert response.json()['detail'] == 'Upload mislukt: "empty.xml" is leeg.'
    assert_nothing_stored(incoming, store)


def test_a_refused_upload_after_storing_some_files_leaves_nothing_behind(client, incoming, store, monkeypatch):
    """TC-292-06: a refusal after some stored files leaves nothing behind."""
    monkeypatch.setenv('UPLOAD_MAX_FILE_BYTES', '30')

    response = upload(client, xml('first.xml', b'<a>ok</a>'), xml('second.xml', b'<b>ok</b>'),
                      xml('third.xml', b'<c>' + b'y' * 40 + b'</c>'))

    assert response.status_code == 413
    assert_nothing_stored(incoming, store)


def test_an_active_proposal_refusal_also_removes_the_received_files(client, incoming, store):
    """TC-292-06: an active proposal refusal removes the received files."""
    assert upload(client, xml('order.xml')).status_code == 201
    [first] = list(incoming.iterdir())

    response = upload(client, xml('order.xml'))

    assert response.status_code == 400
    assert 'al een voorstel actief' in response.json()['detail']
    assert list(incoming.iterdir()) == [first]


def test_a_disk_error_while_receiving_the_files_leaves_nothing_behind(client, incoming, store, monkeypatch):
    """TC-292-06: a disk error while receiving leaves nothing behind."""
    original = upload_router.save_uploaded_files

    async def failing_save(files, names, folder, limits):
        await original(files[:1], names[:1], folder, limits)
        raise OSError('No space left on device')

    monkeypatch.setattr(upload_router, 'save_uploaded_files', failing_save)

    response = upload(client, xml('first.xml'), xml('second.xml'))

    assert response.status_code == 500
    assert response.json()['detail'] == 'Upload mislukt: de bestanden konden niet ontvangen worden. Probeer het opnieuw.'
    assert 'No space' not in response.json()['detail']
    assert_nothing_stored(incoming, store)


def test_upper_case_extensions_are_stored_in_lower_case(client, incoming):
    """TC-292-03: ORDER.XML is stored as ORDER.xml, so the pipeline finds it."""
    response = upload(client, xml('ORDER.XML'))

    assert response.status_code == 201
    assert response.json()['files'] == ['ORDER.xml']
    [folder] = list(incoming.iterdir())
    assert (folder / 'ORDER.xml').is_file()


def test_a_json_only_upload_is_shown_as_failed_and_does_not_block_the_customer(client, incoming, store):
    """TC-292-06: until story 278, an upload without XML fails instead of staying busy."""
    from services.incoming_watcher import IncomingWatcher
    from services.proposals import AiStatus

    assert upload(client, ('files', ('order.json', b'{"a": 1}', 'application/json'))).status_code == 201

    IncomingWatcher(incoming, store, run=lambda settings: None).run_once()

    [proposal] = store.list_proposals()
    assert proposal.ai_status is AiStatus.FAILED
    metadata = json.loads((store.root / 'ostavel' / 'v1' / 'inbound' / 'proposal.json').read_text(encoding='utf-8'))
    assert 'no XML files' in metadata['error']
    assert upload(client, xml('order.xml')).status_code == 201


def test_a_staging_folder_left_by_a_crash_is_removed(client, incoming):
    """TC-292-06: an old staging folder from a crashed upload is cleaned up by the next upload."""
    import os
    import time

    from services.upload_files import STAGING_PREFIX, STALE_STAGING_SECONDS

    left_over = incoming / f'{STAGING_PREFIX}crashed'
    left_over.mkdir(parents=True)
    (left_over / 'half.xml').write_bytes(b'<a')
    old = time.time() - STALE_STAGING_SECONDS - 10
    os.utime(left_over, (old, old))
    recent = incoming / f'{STAGING_PREFIX}busy'
    recent.mkdir()

    assert upload(client, xml('order.xml')).status_code == 201

    assert not left_over.exists()
    assert recent.exists()


@pytest.mark.parametrize('name', [
    'upload.json',
    'UPLOAD.JSON',
    'proposal_ref.json',
    'retry_state.json',
    'worker_heartbeat.json',
])
def test_internal_watcher_json_names_are_refused(client, incoming, store, name):
    """TC-292-03: internal watcher control file names cannot be uploaded."""
    response = upload(client, ('files', (name, b'{"attempts": 99}', 'application/json')))

    assert response.status_code == 400
    assert 'is ongeldig' in response.json()['detail']
    assert_nothing_stored(incoming, store)
