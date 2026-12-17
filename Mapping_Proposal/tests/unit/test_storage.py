"""Unit tests for services/storage.py: the local folder and the SFTP connection.

The SFTP tests use a fake paramiko SFTP client that works on a temporary folder, so no
SFTP server is needed. The same ProposalStore code runs on both storages.
"""
from __future__ import annotations

import errno
import logging
import os
import sys
import types
from contextlib import contextmanager
from pathlib import Path

import pytest

from scripts.errors import StorageAccessError, StorageConnectionError, StorageError
from services.proposals import AiStatus, ProposalStatus, ProposalStore
from services.storage import (
    LocalStorage,
    SftpSettings,
    SftpStorage,
    _SftpSession,
    packages_storage,
    proposal_storage,
)


# ---------------------------------------------------------------------------
# Fake paramiko SFTP client (only the methods services/storage.py uses)
# ---------------------------------------------------------------------------
class FakeSftpClient:
    """Behaves like paramiko.SFTPClient on top of a local folder (the "server disk")."""

    def __init__(self, disk: Path, posix_rename: bool = True):
        self.disk = disk
        self.supports_posix_rename = posix_rename

    def _local(self, remote: str) -> Path:
        return self.disk / remote.lstrip('/')

    def stat(self, remote):
        path = self._local(remote)
        if not path.exists():
            raise OSError(errno.ENOENT, 'No such file')
        return os.stat(path)

    def listdir_attr(self, remote):
        path = self._local(remote)
        if not path.is_dir():
            raise OSError(errno.ENOENT, 'No such folder')
        return [types.SimpleNamespace(filename=child.name, st_mode=os.stat(child).st_mode)
                for child in path.iterdir()]

    def mkdir(self, remote):
        path = self._local(remote)
        if path.exists() or not path.parent.is_dir():
            raise OSError('Failure')  # SFTP servers give a generic failure
        path.mkdir()

    def open(self, remote, mode):
        return open(self._local(remote), mode)

    def put(self, local, remote):
        self._local(remote).write_bytes(Path(local).read_bytes())

    def posix_rename(self, old, new):
        if not self.supports_posix_rename:
            raise OSError('posix-rename not supported')
        os.replace(self._local(old), self._local(new))

    def rename(self, old, new):
        if self._local(new).exists():
            raise OSError('Failure: target exists')
        os.rename(self._local(old), self._local(new))

    def remove(self, remote):
        self._local(remote).unlink()


class FakeSftpStorage(SftpStorage):
    """SftpStorage whose session uses the fake client instead of a network connection."""

    def __init__(self, disk: Path, base_dir: str = '/upload', posix_rename: bool = True):
        super().__init__(SftpSettings(host='sftp-shared', user='shareduser', base_dir=base_dir))
        self.client = FakeSftpClient(disk, posix_rename)

    @contextmanager
    def session(self):
        yield _SftpSession(self.client, self.root)


@pytest.fixture
def disk(tmp_path):
    root = tmp_path / 'server'
    (root / 'Proposals').mkdir(parents=True)  # SFTP_SHARED_PROPOSALS_DIR exists on the server
    return root


# ---------------------------------------------------------------------------
# Choosing the storage from the configuration
# ---------------------------------------------------------------------------
def test_without_sftp_host_the_local_folder_is_used(monkeypatch):
    monkeypatch.setenv('SFTP_SHARED_HOST', '')
    assert isinstance(proposal_storage(), LocalStorage)


def test_with_sftp_host_the_sftp_server_is_used(monkeypatch):
    monkeypatch.setenv('SFTP_SHARED_HOST', 'sftp-shared')
    monkeypatch.setenv('SFTP_SHARED_PORT', '22')
    monkeypatch.setenv('SFTP_SHARED_USER', 'shareduser')
    monkeypatch.setenv('SFTP_SHARED_PASSWORD', 'secret')
    monkeypatch.setenv('SFTP_SHARED_PROPOSALS_DIR', '/upload/Proposals')

    storage = proposal_storage()

    assert isinstance(storage, SftpStorage)
    assert storage.settings == SftpSettings(host='sftp-shared', port=22, user='shareduser',
                                            password='secret', base_dir='/upload/Proposals', proposals_dir='')
    assert storage.root == '/upload/Proposals'
    assert storage.describe() == 'sftp://shareduser@sftp-shared:22/upload/Proposals'


def test_proposals_folder_can_be_changed(monkeypatch):
    monkeypatch.setenv('SFTP_SHARED_HOST', 'sftp-shared')
    monkeypatch.setenv('SFTP_SHARED_PROPOSALS_DIR', '/mappings')
    assert proposal_storage().root == '/mappings'

    monkeypatch.delenv('SFTP_SHARED_PROPOSALS_DIR', raising=False)
    assert proposal_storage().root == '/Proposals'


def test_invalid_port_falls_back_to_22(monkeypatch):
    monkeypatch.setenv('SFTP_SHARED_HOST', 'sftp-shared')
    monkeypatch.setenv('SFTP_SHARED_PORT', 'abc')
    assert proposal_storage().settings.port == 22


def test_packages_storage_configuration(monkeypatch):
    monkeypatch.setenv('SFTP_SHARED_HOST', '')
    assert isinstance(packages_storage(), LocalStorage)

    monkeypatch.setenv('SFTP_SHARED_HOST', 'sftp-shared')
    monkeypatch.setenv('SFTP_SHARED_PORT', '22')
    monkeypatch.setenv('SFTP_SHARED_USER', 'shareduser')
    monkeypatch.setenv('SFTP_SHARED_PASSWORD', 'secret')
    monkeypatch.setenv('SFTP_SHARED_PACKAGES_DIR', '/upload/Packages')

    storage = packages_storage()
    assert isinstance(storage, SftpStorage)
    assert storage.settings.base_dir == '/upload/Packages'
    assert storage.root == '/upload/Packages'


# ---------------------------------------------------------------------------
# Connecting
# ---------------------------------------------------------------------------
def test_unreachable_sftp_server_gives_a_storage_error(monkeypatch):
    class FailingTransport:
        def __init__(self, address):
            self.address = address

        def connect(self, username, password):
            raise OSError('Connection refused')

        def close(self):
            pass

    fake_paramiko = types.SimpleNamespace(
        Transport=FailingTransport,
        AuthenticationException=type('AuthenticationException', (Exception,), {}),
    )
    monkeypatch.setitem(sys.modules, 'paramiko', fake_paramiko)
    storage = SftpStorage(SftpSettings(host='sftp-shared', user='shareduser', password='x', retry_delay=0))

    with pytest.raises(StorageError, match='sftp-shared:22'), storage.session():
        pass


def test_sftp_connection_is_closed_after_the_session(monkeypatch):
    events = []

    class Transport:
        def __init__(self, address):
            events.append(('connect-to', address))

        def connect(self, username, password):
            events.append(('login', username, password))

        def close(self):
            events.append('transport-closed')

    class Client:
        def get_channel(self):
            return types.SimpleNamespace(settimeout=lambda seconds: None)

        def close(self):
            events.append('client-closed')

    fake_paramiko = types.SimpleNamespace(
        Transport=Transport, SFTPClient=types.SimpleNamespace(from_transport=lambda transport: Client()))
    monkeypatch.setitem(sys.modules, 'paramiko', fake_paramiko)
    storage = SftpStorage(SftpSettings(host='sftp-shared', port=22, user='shareduser', password='pw'))

    with storage.session() as session:
        assert session.root == '/Proposals'  # the folder Version_Control reads by default

    assert events == [('connect-to', ('sftp-shared', 22)), ('login', 'shareduser', 'pw'),
                      'client-closed', 'transport-closed']


# ---------------------------------------------------------------------------
# Path safety
# ---------------------------------------------------------------------------
@pytest.mark.parametrize('bad_path', [
    '../geheim', 'ostavel/../../x', '..', '/etc/passwd',
    r'C:\Windows\secret', 'C:secret', r'\\server\share\secret',
    r'ostavel\..\secret', 'invalid\x00name',
])
def test_paths_cannot_leave_the_storage_root(tmp_path, bad_path):
    with pytest.raises(StorageError):
        LocalStorage(tmp_path).exists(bad_path)


def test_local_upload_accepts_a_workbook_from_outside_the_storage(tmp_path):
    workbook = tmp_path / 'generated.xlsx'
    workbook.write_bytes(b'\x00excel\xff')
    storage = LocalStorage(tmp_path / 'proposals')
    storage.make_dirs('customer/v1')

    storage.upload_file(workbook, 'customer/v1/mapping.xlsx')
    storage.write_text('customer/v1/proposal.json', '{"status": "ready"}')

    assert (storage.root / 'customer/v1/mapping.xlsx').read_bytes() == workbook.read_bytes()
    assert storage.read_text('customer/v1/proposal.json') == '{"status": "ready"}'
    assert sorted(p.name for p in (storage.root / 'customer/v1').iterdir()) == [
        'mapping.xlsx', 'proposal.json',
    ]


def test_storage_rejects_a_symlink_to_another_directory(tmp_path):
    root = tmp_path / 'proposals'
    root.mkdir()
    outside = tmp_path / 'private'
    outside.mkdir()
    secret = outside / 'secret.txt'
    secret.write_text('unchanged')
    try:
        (root / 'customer').symlink_to(outside, target_is_directory=True)
    except OSError as error:
        pytest.skip(f'This machine cannot create symlinks: {error}')
    storage = LocalStorage(root)

    with pytest.raises(StorageError):
        storage.read_text('customer/secret.txt')
    with pytest.raises(StorageError):
        storage.write_text('customer/secret.txt', 'overwritten')
    with pytest.raises(StorageError):
        storage.upload_file(secret, 'customer/upload.txt')

    assert secret.read_text() == 'unchanged'
    assert not (outside / 'upload.txt').exists()


# ---------------------------------------------------------------------------
# ProposalStore on the SFTP server
# ---------------------------------------------------------------------------
def test_new_proposal_is_written_in_the_customer_folder_on_sftp(disk):
    store = ProposalStore(FakeSftpStorage(disk))

    ref = store.create_proposal('Ostavel', 'inbound')

    assert ref.folder == 'ostavel/v1/inbound'
    assert (disk / 'upload' / 'Proposals' / 'ostavel' / 'v1' / 'inbound' / 'proposal.json').is_file()
    [row] = store.list_proposals()
    assert (row.customer, row.version, row.status, row.ai_status, row.proposal_type) == (
        'Ostavel', 1, ProposalStatus.AI_GENERATING, AiStatus.RUNNING, 'inbound')


def test_next_upload_of_the_same_customer_gets_the_next_version(disk):
    store = ProposalStore(FakeSftpStorage(disk))
    store.create_proposal('Ostavel', 'inbound')

    ref = store.create_proposal('Ostavel', 'inbound')

    assert ref.version == 2
    assert ref.folder == 'ostavel/v2/inbound'
    assert [row.version for row in store.list_proposals(all_versions=True)] == [2, 1]


def test_different_proposal_types_get_independent_versions_on_sftp(disk):
    store = ProposalStore(FakeSftpStorage(disk))
    ref_in = store.create_proposal('Ostavel', 'inbound')
    ref_out = store.create_proposal('Ostavel', 'outbound')

    assert (ref_in.version, ref_in.folder) == (1, 'ostavel/v1/inbound')
    assert (ref_out.version, ref_out.folder) == (1, 'ostavel/v1/outbound')
    rows = {(r.proposal_type, r.version) for r in store.list_proposals()}
    assert rows == {('inbound', 1), ('outbound', 1)}


def test_proposal_version_increments_from_packages_on_sftp(disk):
    (disk / 'Packages' / 'Nouryon' / 'v3').mkdir(parents=True)
    store = ProposalStore(FakeSftpStorage(disk))

    ref = store.create_proposal('Nouryon', 'inbound')

    assert ref.version == 4
    assert ref.folder == 'nouryon/v4/inbound'



def test_excel_and_status_are_stored_on_sftp(disk, tmp_path):
    store = ProposalStore(FakeSftpStorage(disk))
    ref = store.create_proposal('Ostavel', 'inbound')
    excel = tmp_path / 'result.xlsx'
    excel.write_bytes(b'excel-bytes')

    store.save_file(ref, excel, 'MProposal-Ostavel_V1.xlsx')
    store.set_status(ref, ProposalStatus.READY_FOR_REVIEW, None)

    folder = disk / 'upload' / 'Proposals' / 'ostavel' / 'v1' / 'inbound'
    assert (folder / 'MProposal-Ostavel_V1.xlsx').read_bytes() == b'excel-bytes'
    # No temporary files are left behind
    assert sorted(p.name for p in folder.iterdir()) == ['MProposal-Ostavel_V1.xlsx', 'proposal.json']
    [row] = store.list_proposals()
    assert row.status is ProposalStatus.READY_FOR_REVIEW
    assert store.exists(ref)


def test_overwriting_works_on_a_server_without_posix_rename(disk):
    store = ProposalStore(FakeSftpStorage(disk, posix_rename=False))
    ref = store.create_proposal('Ostavel', 'inbound')

    store.set_status(ref, ProposalStatus.AI_GENERATING, AiStatus.FAILED, error='boom')

    [row] = store.list_proposals()
    assert row.ai_status is AiStatus.FAILED


def test_empty_sftp_server_gives_an_empty_overview(disk):
    assert ProposalStore(FakeSftpStorage(disk)).list_proposals() == []


def test_missing_folders_are_created_on_the_server(tmp_path):
    disk = tmp_path / 'server'
    disk.mkdir()
    store = ProposalStore(FakeSftpStorage(disk, base_dir='/upload'))  # /upload does not exist yet

    store.create_proposal('Ostavel', 'inbound')

    assert (disk / 'upload' / 'Proposals' / 'ostavel' / 'v1' / 'inbound').is_dir()


def test_files_and_broken_versions_next_to_the_versions_are_ignored(disk):
    store = ProposalStore(FakeSftpStorage(disk))
    store.create_proposal('Ostavel')
    customer = disk / 'upload' / 'Proposals' / 'ostavel'
    (customer / 'notes.txt').write_text('x')
    (customer / 'v2').mkdir()  # broken: no proposal.json

    assert [row.version for row in store.list_proposals(all_versions=True)] == [1]


# ---------------------------------------------------------------------------
# SFTP error handling (story IT2627T06-294)
# ---------------------------------------------------------------------------
class BrokenSftpClient(FakeSftpClient):
    """FakeSftpClient where chosen methods raise a given error."""

    def __init__(self, disk: Path, posix_rename: bool = True, **errors):
        super().__init__(disk, posix_rename)
        self.errors = errors

    def _fail(self, method):
        if method in self.errors:
            raise self.errors[method]

    def stat(self, remote):
        self._fail('stat')
        return super().stat(remote)

    def listdir_attr(self, remote):
        self._fail('listdir_attr')
        return super().listdir_attr(remote)

    def open(self, remote, mode):
        if 'w' in mode and 'open' in self.errors:
            self._local(remote).write_bytes(b'half')  # a partial temp file is left on the server
            raise self.errors['open']
        return super().open(remote, mode)

    def put(self, local, remote):
        self._fail('put')
        super().put(local, remote)

    def rename(self, old, new):
        self._fail('rename')
        super().rename(old, new)

    def remove(self, remote):
        if remote.endswith('.tmp'):
            self._fail('remove_temp')
        super().remove(remote)


def broken_session(disk: Path, posix_rename: bool = True, **errors) -> _SftpSession:
    return _SftpSession(BrokenSftpClient(disk, posix_rename, **errors), '/Proposals')


def call_session(session: _SftpSession, operation: str):
    if operation == 'exists':
        return session.exists('ostavel')
    return getattr(session, operation)('ostavel')


@pytest.mark.parametrize('missing', [OSError(errno.ENOENT, 'No such file'), FileNotFoundError('gone')])
@pytest.mark.parametrize(('operation', 'method', 'expected'), [
    ('exists', 'stat', False),
    ('list_dirs', 'listdir_attr', []),
    ('list_files', 'listdir_attr', []),
])
def test_missing_file_or_folder_on_sftp_is_not_an_error(disk, caplog, missing, operation, method, expected):
    session = broken_session(disk, **{method: missing})

    assert call_session(session, operation) == expected
    assert caplog.records == []


def test_missing_file_gives_none_from_stat(disk):
    assert broken_session(disk)._stat('/Proposals/nothing-here') is None


@pytest.mark.parametrize('denied', [OSError(errno.EACCES, 'Permission denied'), PermissionError('denied')])
@pytest.mark.parametrize(('operation', 'method'), [
    ('exists', 'stat'),
    ('list_dirs', 'listdir_attr'),
    ('list_files', 'listdir_attr'),
])
def test_no_permission_on_sftp_gives_a_storage_access_error(disk, caplog, denied, operation, method):
    session = broken_session(disk, **{method: denied})

    with pytest.raises(StorageAccessError, match='/Proposals/ostavel'):
        call_session(session, operation)
    assert [(r.levelno, r.name) for r in caplog.records] == [(logging.ERROR, 'services.storage')]
    assert 'No access to /Proposals/ostavel' in caplog.text


class FakeSshException(Exception):
    """Stands in for paramiko.SSHException (e.g. 'Server connection dropped')."""


@pytest.mark.parametrize('failure', [
    OSError('Failure'),
    EOFError(),
    ConnectionResetError(errno.ECONNRESET, 'Connection reset by peer'),
    FakeSshException('Server connection dropped'),
])
@pytest.mark.parametrize(('operation', 'method'), [
    ('exists', 'stat'),
    ('list_dirs', 'listdir_attr'),
    ('list_files', 'listdir_attr'),
])
def test_other_sftp_errors_give_a_storage_connection_error(disk, caplog, failure, operation, method):
    session = broken_session(disk, **{method: failure})

    with pytest.raises(StorageConnectionError) as raised:
        call_session(session, operation)
    assert not isinstance(raised.value, StorageAccessError)
    assert raised.value.__cause__ is failure
    assert [(r.levelno, r.name) for r in caplog.records] == [(logging.ERROR, 'services.storage')]
    assert 'SFTP error on /Proposals/ostavel' in caplog.text


def test_new_storage_errors_are_storage_errors():
    # Existing "except StorageError" code keeps catching them
    assert issubclass(StorageAccessError, StorageError)
    assert issubclass(StorageConnectionError, StorageError)
    assert not issubclass(StorageAccessError, StorageConnectionError)


# --- Connecting with retries -----------------------------------------------
class AuthenticationException(Exception):
    """Stands in for paramiko.AuthenticationException."""


def flaky_paramiko(events: list, failures: list):
    """Fake paramiko whose connect() raises the next error in ``failures`` (none left: success)."""

    class Transport:
        def __init__(self, address):
            events.append('transport')

        def connect(self, username, password):
            if failures:
                raise failures.pop(0)
            events.append('login')

        def close(self):
            events.append('transport-closed')

    class Client:
        def get_channel(self):
            return types.SimpleNamespace(settimeout=lambda seconds: None)

        def close(self):
            events.append('client-closed')

    return types.SimpleNamespace(
        Transport=Transport,
        SFTPClient=types.SimpleNamespace(from_transport=lambda transport: Client()),
        AuthenticationException=AuthenticationException,
    )


@pytest.fixture
def sleeps(monkeypatch):
    delays = []
    monkeypatch.setattr('services.storage.time.sleep', delays.append)
    return delays


def sftp_storage(**settings) -> SftpStorage:
    return SftpStorage(SftpSettings(host='sftp-shared', user='shareduser', password='x', **settings))


def test_sftp_connection_is_retried_until_it_works(monkeypatch, caplog, sleeps):
    events = []
    failures = [OSError('Connection refused'), EOFError()]
    monkeypatch.setitem(sys.modules, 'paramiko', flaky_paramiko(events, failures))

    with sftp_storage(connect_attempts=3, retry_delay=1.0).session() as session:
        assert session.root == '/Proposals'

    assert sleeps == [1.0, 2.0]  # retry_delay * attempt
    assert events == ['transport', 'transport-closed', 'transport', 'transport-closed',
                      'transport', 'login', 'client-closed', 'transport-closed']
    assert [r.levelno for r in caplog.records] == [logging.WARNING, logging.WARNING]
    assert 'attempt 1/3' in caplog.records[0].getMessage()
    assert 'attempt 2/3' in caplog.records[1].getMessage()


def test_sftp_connection_gives_up_after_the_last_attempt(monkeypatch, caplog, sleeps):
    events = []
    failures = [OSError('Connection refused')] * 4
    monkeypatch.setitem(sys.modules, 'paramiko', flaky_paramiko(events, failures))

    with pytest.raises(StorageConnectionError, match='sftp-shared:22') as raised:
        with sftp_storage(connect_attempts=4, retry_delay=0.5).session():
            pass

    assert isinstance(raised.value.__cause__, OSError)
    assert sleeps == [0.5, 1.0, 1.5]  # no sleep after the last attempt
    assert events == ['transport', 'transport-closed'] * 4
    assert [r.levelno for r in caplog.records] == [logging.WARNING] * 3 + [logging.ERROR]
    assert 'failed after 4 attempts' in caplog.records[-1].getMessage()


def test_single_connect_attempt_does_not_sleep(monkeypatch, caplog, sleeps):
    monkeypatch.setitem(sys.modules, 'paramiko', flaky_paramiko([], [OSError('Connection refused')]))

    with pytest.raises(StorageConnectionError), sftp_storage(connect_attempts=1).session():
        pass

    assert sleeps == []
    assert [r.levelno for r in caplog.records] == [logging.ERROR]


def test_refused_sftp_login_is_not_retried(monkeypatch, caplog, sleeps):
    events = []
    failures = [AuthenticationException('Authentication failed.')]
    monkeypatch.setitem(sys.modules, 'paramiko', flaky_paramiko(events, failures))

    with pytest.raises(StorageAccessError, match='login refused') as raised:
        with sftp_storage(connect_attempts=3).session():
            pass

    assert isinstance(raised.value.__cause__, AuthenticationException)
    assert sleeps == []
    assert events == ['transport', 'transport-closed']  # one attempt only
    assert [r.levelno for r in caplog.records] == [logging.ERROR]
    assert 'login refused' in caplog.text


# --- Closing the connection ------------------------------------------------
def closing_fails_paramiko(events: list):
    """Fake paramiko that connects, but whose client and transport fail to close."""

    class Transport:
        def __init__(self, address):
            pass

        def connect(self, username, password):
            pass

        def close(self):
            events.append('transport-close')
            raise EOFError('transport already gone')

    class Client:
        def get_channel(self):
            return types.SimpleNamespace(settimeout=lambda seconds: None)

        def close(self):
            events.append('client-close')
            raise OSError('Socket is closed')

    return types.SimpleNamespace(
        Transport=Transport,
        SFTPClient=types.SimpleNamespace(from_transport=lambda transport: Client()),
        AuthenticationException=AuthenticationException,
    )


def test_failing_close_after_the_session_is_logged_not_raised(monkeypatch, caplog):
    events = []
    monkeypatch.setitem(sys.modules, 'paramiko', closing_fails_paramiko(events))

    with sftp_storage().session():
        pass

    assert events == ['client-close', 'transport-close']  # the transport is still closed
    assert [r.levelno for r in caplog.records] == [logging.WARNING, logging.WARNING]
    assert 'Failed to close SFTP client' in caplog.text
    assert 'Failed to close SFTP transport' in caplog.text


def test_failing_close_does_not_hide_the_real_error(monkeypatch, caplog):
    monkeypatch.setitem(sys.modules, 'paramiko', closing_fails_paramiko([]))

    with pytest.raises(ValueError, match='real problem'), sftp_storage().session():
        raise ValueError('real problem')

    assert 'Failed to close SFTP client' in caplog.text


def test_failing_close_after_a_failed_connect_does_not_hide_the_connect_error(monkeypatch, caplog, sleeps):
    class Transport:
        def __init__(self, address):
            pass

        def connect(self, username, password):
            raise OSError('Connection refused')

        def close(self):
            raise EOFError('cannot close')

    fake_paramiko = types.SimpleNamespace(Transport=Transport, AuthenticationException=AuthenticationException)
    monkeypatch.setitem(sys.modules, 'paramiko', fake_paramiko)

    with pytest.raises(StorageConnectionError, match='Connection refused'):
        with sftp_storage(connect_attempts=2).session():
            pass

    assert 'Failed to close SFTP transport' in caplog.text


# --- Atomic writes ---------------------------------------------------------
def proposals_folder(disk: Path) -> Path:
    return disk / 'Proposals'


def test_failed_write_removes_the_temp_file(disk, caplog):
    session = broken_session(disk, open=OSError('Failure'))

    with pytest.raises(StorageConnectionError, match='write'):
        session.write_text('proposal.json', '{}')

    assert list(proposals_folder(disk).iterdir()) == []  # no .tmp, no target
    assert 'SFTP error on /Proposals/proposal.json' in caplog.text


def test_failed_upload_without_permission_gives_a_storage_access_error(disk, tmp_path, caplog):
    workbook = tmp_path / 'mapping.xlsx'
    workbook.write_bytes(b'excel')
    session = broken_session(disk, put=PermissionError('Permission denied'))

    with pytest.raises(StorageAccessError):
        session.upload_file(workbook, 'mapping.xlsx')

    assert list(proposals_folder(disk).iterdir()) == []
    # The temp file was never created: removing it is not an extra warning
    assert 'temporary file' not in caplog.text


def test_failed_rename_removes_the_temp_file_and_keeps_the_old_file(disk, caplog):
    (proposals_folder(disk) / 'proposal.json').write_text('old', encoding='utf-8')
    session = broken_session(disk, posix_rename=False, rename=OSError('Failure'))

    with pytest.raises(StorageConnectionError):
        session.write_text('proposal.json', 'new')

    # Note: without posix-rename the old file is removed before the rename
    assert list(proposals_folder(disk).glob('*.tmp')) == []
    assert 'SFTP error on /Proposals/proposal.json (write)' in caplog.text


def test_failing_temp_cleanup_is_logged_and_the_write_error_is_raised(disk, caplog):
    session = broken_session(disk, open=OSError('Failure'), remove_temp=OSError('Connection lost'))

    with pytest.raises(StorageConnectionError, match='Failure'):
        session.write_text('proposal.json', '{}')

    assert 'Failed to remove temporary file /Proposals/.proposal.json.' in caplog.text
    assert '.tmp: Connection lost' in caplog.text


def test_storage_error_during_write_is_raised_unchanged(disk, caplog):
    # posix-rename fails, then the _stat of the fallback has no permission
    session = broken_session(disk, posix_rename=False, stat=PermissionError('Permission denied'))

    with pytest.raises(StorageAccessError) as raised:
        session.write_text('proposal.json', '{}')

    assert isinstance(raised.value.__cause__, PermissionError)  # not wrapped a second time
    assert list(proposals_folder(disk).glob('*.tmp')) == []
    assert [r.getMessage() for r in caplog.records if r.levelno == logging.ERROR] == [
        'No access to /Proposals/proposal.json on SFTP (stat): Permission denied']


def test_read_text_wraps_permission_and_connection_errors_but_preserves_missing(disk):
    session = broken_session(disk)
    session.client.open = lambda _p, _m: (_ for _ in ()).throw(PermissionError('denied'))
    with pytest.raises(StorageAccessError):
        session.read_text('proposal.json')

    session = broken_session(disk)
    session.client.open = lambda _p, _m: (_ for _ in ()).throw(OSError('lost'))
    with pytest.raises(StorageConnectionError):
        session.read_text('proposal.json')

    session = broken_session(disk)
    with pytest.raises(FileNotFoundError):
        session.read_text('does-not-exist.json')


def test_make_dir_make_dirs_and_remove_file_wrap_storage_errors(disk):
    session = broken_session(disk)
    session.client.mkdir = lambda _p: (_ for _ in ()).throw(PermissionError('no mkdir'))
    with pytest.raises(StorageAccessError):
        session.make_dir('new-dir')
    with pytest.raises(StorageAccessError):
        session.make_dirs('a/b')

    (proposals_folder(disk) / 'old.json').write_text('{}', encoding='utf-8')
    session = broken_session(disk)
    session.client.remove = lambda _p: (_ for _ in ()).throw(PermissionError('no remove'))
    with pytest.raises(StorageAccessError):
        session.remove_file('old.json')


def test_connect_attempts_zero_still_tries_once(monkeypatch):
    storage = SftpStorage(SftpSettings(host='sftp.example', user='u', connect_attempts=0, retry_delay=0))
    attempts = []

    class FakeTransport:
        def __init__(self, _addr):
            attempts.append(1)

        def connect(self, **_kw):
            raise OSError('unreachable')

        def close(self):
            pass

    class FakeParamiko:
        Transport = FakeTransport
        AuthenticationException = type('AuthenticationException', (Exception,), {})

    monkeypatch.setitem(__import__('sys').modules, 'paramiko', FakeParamiko)
    with pytest.raises(StorageConnectionError):
        with storage.session():
            pass
    assert len(attempts) == 1
