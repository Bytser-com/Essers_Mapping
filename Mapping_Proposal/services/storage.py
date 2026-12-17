"""Shared storage for the proposals: the SFTP server of the infrastructure (sftp-shared).

Two implementations with the same small interface, so services/proposals.py does not
care where the files live:

    SftpStorage    a direct SFTP connection to the shared SFTPGo server. Used when
                   SFTP_SHARED_HOST is set (in Kubernetes: sftp-shared, port 22, see
                   Kubernetes/base/kustomization.yaml and common/secrets.yaml).
    LocalStorage   a normal folder. Used locally when no SFTP server is configured
                   (data/sftp-shared/proposals/) and in the tests (a temporary folder).

Paths are always POSIX paths relative to the storage root, e.g. "ostavel/v1/proposal.json".
Every operation happens inside ``with storage.session() as s:`` so one SFTP connection
is reused for a group of operations and always closed afterwards.
"""
from __future__ import annotations

import logging
import posixpath
import shutil
import stat
import time
import uuid
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path, PurePosixPath, PureWindowsPath
from typing import Protocol

from scripts.errors import StorageAccessError, StorageConnectionError, StorageError
from scripts.safe_files import atomic_writer, confined_path

logger = logging.getLogger(__name__)


def _close_quietly(resource, what: str) -> None:
    """Close an SFTP resource; a failure is logged instead of hidden."""
    if resource is None:
        return
    try:
        resource.close()
    except Exception as error:
        logger.warning('Failed to close SFTP %s: %s', what, error)


def _storage_error(error: Exception, action: str, remote: str) -> StorageError:
    """Turn an SFTP error (not a missing file) into a logged StorageError of the right kind."""
    if isinstance(error, PermissionError):
        logger.error('No access to %s on SFTP (%s): %s', remote, action, error)
        return StorageAccessError(f'No access to {remote!r} on the shared storage')
    logger.error('SFTP error on %s (%s): %s', remote, action, error)
    return StorageConnectionError(f'Shared storage failed on {remote!r} ({action}): {error}')


class StorageSession(Protocol):
    """Operations on the storage. ``path`` is relative to the root ("" is the root)."""

    def list_dirs(self, path: str) -> list[str]: ...          # names of subfolders; [] if missing
    def list_files(self, path: str) -> list[str]: ...         # names of files; [] if missing
    def exists(self, path: str) -> bool: ...
    def make_dirs(self, path: str) -> None: ...               # like mkdir -p
    def make_dir(self, path: str) -> bool: ...                # False if it already exists
    def read_text(self, path: str) -> str: ...
    def write_text(self, path: str, text: str) -> None: ...   # atomic: never half-written
    def upload_file(self, local_path: Path, path: str) -> None: ...
    def remove_file(self, path: str) -> None: ...


class Storage(Protocol):
    def session(self):  # context manager that yields a StorageSession
        ...

    def describe(self) -> str: ...


def proposal_storage() -> LocalStorage | SftpStorage:
    """Where the proposals are stored: the SFTP server if SFTP_SHARED_HOST is set, else
    the local folder data/sftp-shared/proposals/."""
    from scripts.config import (  # read .env at call time
        proposals_dir,
        sftp_shared_config,
    )

    config = sftp_shared_config()
    if config:
        return SftpStorage(SftpSettings(**config))
    return LocalStorage(proposals_dir())


def packages_storage() -> LocalStorage | SftpStorage:
    """Where packages are stored: the SFTP server if SFTP_SHARED_HOST is set, else
    the local folder data/sftp-shared/packages/."""
    from scripts.config import (
        packages_dir,
        sftp_shared_packages_config,
    )

    config = sftp_shared_packages_config()
    if config:
        return SftpStorage(SftpSettings(**config))
    return LocalStorage(packages_dir())


def _clean(path: str) -> str:
    """Relative POSIX path without '..', so nothing can leave the storage root."""
    normalized = path.replace('\\', '/')
    if '\x00' in normalized or PurePosixPath(normalized).is_absolute() or PureWindowsPath(normalized).drive:
        raise StorageError(f'Invalid path on the shared storage: {path!r}')
    parts = [part for part in PurePosixPath(normalized).parts if part not in ('', '.', '/')]
    if '..' in parts:
        raise StorageError(f'Invalid path on the shared storage: {path!r}')
    return '/'.join(parts)


# ---------------------------------------------------------------------------
# Local folder (development without SFTP server, and tests)
# ---------------------------------------------------------------------------
class LocalStorage:
    def __init__(self, root: Path):
        self.root = Path(root).resolve()

    def describe(self) -> str:
        return f'local folder {self.root}'

    @contextmanager
    def session(self) -> Iterator[LocalStorage]:
        yield self

    def _path(self, path: str) -> Path:
        clean = _clean(path)
        try:
            return confined_path(self.root, Path(clean))
        except ValueError as error:
            raise StorageError(f'Invalid path on the shared storage: {path!r}') from error

    def list_dirs(self, path: str) -> list[str]:
        folder = self._path(path)
        if not folder.is_dir():
            return []
        return sorted(p.name for p in folder.iterdir() if p.is_dir())

    def list_files(self, path: str) -> list[str]:
        folder = self._path(path)
        if not folder.is_dir():
            return []
        return sorted(p.name for p in folder.iterdir() if p.is_file())

    def exists(self, path: str) -> bool:
        return self._path(path).exists()

    def make_dirs(self, path: str) -> None:
        self._path(path).mkdir(parents=True, exist_ok=True)

    def make_dir(self, path: str) -> bool:
        try:
            self._path(path).mkdir()
            return True
        except FileExistsError:
            return False

    def read_text(self, path: str) -> str:
        return self._path(path).read_text(encoding='utf-8-sig')  # -sig: tolerate a Windows BOM

    def write_text(self, path: str, text: str) -> None:
        target = self._path(path)
        with atomic_writer(target) as handle:
            handle.write(text)

    def upload_file(self, local_path: Path, path: str) -> None:
        target = self._path(path)
        with Path(local_path).open('rb') as source, atomic_writer(target, binary=True) as destination:
            shutil.copyfileobj(source, destination)

    def remove_file(self, path: str) -> None:
        target = self._path(path)
        if target.is_file():
            target.unlink()


# ---------------------------------------------------------------------------
# SFTP server (sftp-shared in Kubernetes)
# ---------------------------------------------------------------------------
@dataclass(frozen=True)
class SftpSettings:
    host: str
    port: int = 22
    user: str = ''
    password: str = ''
    base_dir: str = '/'          # folder on the server where we may write
    proposals_dir: str = 'Proposals'  # <base_dir>/Proposals, same folder as Version_Control reads
    timeout: float = 15.0
    connect_attempts: int = 3
    retry_delay: float = 1.0     # seconds; grows per attempt (1s, 2s, ...)


class SftpStorage:
    def __init__(self, settings: SftpSettings):
        self.settings = settings
        if settings.proposals_dir:
            self.root = posixpath.join(settings.base_dir or '/', settings.proposals_dir)
        else:
            self.root = settings.base_dir or '/'

    def describe(self) -> str:
        s = self.settings
        return f'sftp://{s.user}@{s.host}:{s.port}{self.root}'

    @contextmanager
    def session(self) -> Iterator[_SftpSession]:
        try:
            import paramiko
        except ImportError as error:  # pragma: no cover - only without requirements installed
            raise StorageError('paramiko is not installed: pip install -r requirements.txt') from error

        s = self.settings
        attempts = max(1, s.connect_attempts)
        client = None
        transport = None
        for attempt in range(1, attempts + 1):
            transport = None
            try:
                transport = paramiko.Transport((s.host, s.port))
                transport.banner_timeout = s.timeout
                transport.connect(username=s.user, password=s.password)
                client = paramiko.SFTPClient.from_transport(transport)
                client.get_channel().settimeout(s.timeout)
                break
            except paramiko.AuthenticationException as error:
                # Wrong credentials: trying again does not help
                _close_quietly(transport, 'transport')
                logger.error('SFTP login refused for %r on %s:%s: %s', s.user, s.host, s.port, error)
                raise StorageAccessError(f'Cannot connect to SFTP {s.host}:{s.port} as {s.user!r}: login refused') from error
            except Exception as error:
                _close_quietly(transport, 'transport')
                if attempt == attempts:
                    logger.error('SFTP connection to %s:%s failed after %d attempts: %s', s.host, s.port, attempt, error)
                    raise StorageConnectionError(f'Cannot connect to SFTP {s.host}:{s.port} as {s.user!r}: {error}') from error
                logger.warning('SFTP connection to %s:%s failed (attempt %d/%d), retrying: %s', s.host, s.port, attempt, attempts, error)
                time.sleep(s.retry_delay * attempt)
        try:
            yield _SftpSession(client, self.root)
        finally:
            _close_quietly(client, 'client')
            _close_quietly(transport, 'transport')


class _SftpSession:
    def __init__(self, client, root: str):
        self.client = client
        self.root = root

    def _path(self, path: str) -> str:
        clean = _clean(path)
        return posixpath.join(self.root, clean) if clean else self.root

    def _stat(self, remote: str):
        try:
            return self.client.stat(remote)
        except FileNotFoundError:
            return None
        except Exception as error:
            raise _storage_error(error, 'stat', remote) from error

    def list_dirs(self, path: str) -> list[str]:
        try:
            entries = self.client.listdir_attr(self._path(path))
        except FileNotFoundError:
            return []
        except Exception as error:
            raise _storage_error(error, 'list', self._path(path)) from error
        return sorted(e.filename for e in entries if stat.S_ISDIR(e.st_mode or 0))

    def list_files(self, path: str) -> list[str]:
        try:
            entries = self.client.listdir_attr(self._path(path))
        except FileNotFoundError:
            return []
        except Exception as error:
            raise _storage_error(error, 'list', self._path(path)) from error
        return sorted(e.filename for e in entries if stat.S_ISREG(e.st_mode or 0))

    def exists(self, path: str) -> bool:
        return self._stat(self._path(path)) is not None

    def make_dirs(self, path: str) -> None:
        remote = self._path(path)
        current = '/' if remote.startswith('/') else ''
        for part in (p for p in remote.split('/') if p):
            current = posixpath.join(current, part) if current else part
            if self._stat(current) is not None:
                continue
            try:
                self.client.mkdir(current)
            except OSError as error:
                if self._stat(current) is None:  # not created by someone else at the same time
                    raise _storage_error(error, 'mkdir', current) from error
            except Exception as error:
                raise _storage_error(error, 'mkdir', current) from error

    def make_dir(self, path: str) -> bool:
        remote = self._path(path)
        try:
            self.client.mkdir(remote)
            return True
        except OSError as error:
            if self._stat(remote) is not None:
                return False
            raise _storage_error(error, 'mkdir', remote) from error
        except Exception as error:
            raise _storage_error(error, 'mkdir', remote) from error

    def read_text(self, path: str) -> str:
        remote = self._path(path)
        try:
            with self.client.open(remote, 'rb') as handle:
                return handle.read().decode('utf-8-sig')
        except FileNotFoundError:
            raise
        except Exception as error:
            raise _storage_error(error, 'read', remote) from error

    def write_text(self, path: str, text: str) -> None:
        self._write_atomic(self._path(path), lambda temp: self._put_bytes(temp, text.encode('utf-8')))

    def upload_file(self, local_path: Path, path: str) -> None:
        self._write_atomic(self._path(path), lambda temp: self.client.put(str(local_path), temp))

    def remove_file(self, path: str) -> None:
        remote = self._path(path)
        if self._stat(remote) is not None:
            try:
                self.client.remove(remote)
            except FileNotFoundError:
                pass
            except Exception as error:
                raise _storage_error(error, 'remove', remote) from error

    def _put_bytes(self, remote: str, data: bytes) -> None:
        with self.client.open(remote, 'wb') as handle:
            handle.write(data)

    def _remove_temp(self, temp: str) -> None:
        """Remove a temporary file after a failed write; a failure is logged, not hidden."""
        try:
            self.client.remove(temp)
        except FileNotFoundError:
            pass  # the temp file was never created
        except Exception as cleanup_error:
            logger.warning('Failed to remove temporary file %s: %s', temp, cleanup_error)

    def _write_atomic(self, remote: str, write) -> None:
        """Write to a unique temporary name, then rename, so concurrent readers/writers never clash."""
        temp = posixpath.join(posixpath.dirname(remote), f'.{posixpath.basename(remote)}.{uuid.uuid4().hex[:8]}.tmp')
        try:
            write(temp)
            try:
                self.client.posix_rename(temp, remote)  # overwrites (OpenSSH/SFTPGo extension)
            except PermissionError:
                raise
            except OSError:
                # Server without posix-rename: remove the old file first, then a normal rename.
                if self._stat(remote) is not None:
                    self.client.remove(remote)
                self.client.rename(temp, remote)
        except StorageError:
            # Already logged and of the right kind (e.g. by _stat): only clean up
            self._remove_temp(temp)
            raise
        except Exception as error:
            self._remove_temp(temp)
            raise _storage_error(error, 'write', remote) from error
