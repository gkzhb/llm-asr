"""One native generation lease for build, replay, verification and package binding.

Internal callers forward an actual held open-file-description FD; standalone
readers acquire the same exclusive flock. Never silently fall back from an
invalid inherited FD, and never unlock a borrowed lease owned by an ancestor.
"""
from contextlib import contextmanager
import fcntl
import os
from pathlib import Path
import stat

ENV = 'LLM_ASR_NATIVE_BUILD_LOCK_FD'


def regular_root(build):
    build = Path(build).absolute()
    if '..' in build.parts or any(p.is_symlink() for p in (build, *build.parents)) or not build.is_dir():
        raise ValueError('regular absolute native build root required')
    return build


def require(build, fd):
    build = regular_root(build)
    path = build / '.artifact-build.lock'
    try:
        actual = path.lstat()
        held = os.fstat(fd)
        info = Path('/proc/self/fdinfo/' + str(fd)).read_text()
    except (OSError, TypeError, ValueError) as error:
        raise ValueError('inherited native build lock descriptor required') from error
    if (not stat.S_ISREG(actual.st_mode) or not stat.S_ISREG(held.st_mode) or
            (actual.st_dev, actual.st_ino) != (held.st_dev, held.st_ino) or
            not any('FLOCK' in line and 'WRITE' in line for line in info.splitlines() if line.startswith('lock:'))):
        raise ValueError('actual original exclusive native build lock required')
    return build


@contextmanager
def lease(build, fd=None):
    build = regular_root(build)
    if fd is None and ENV in os.environ:
        try: fd = int(os.environ[ENV])
        except ValueError as error: raise ValueError('invalid inherited native build lock FD') from error
    if fd is not None:
        require(build, fd)
        yield fd
        return  # Borrowed open-file-description: no LOCK_UN here.
    path = build / '.artifact-build.lock'
    owned = os.open(path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    try:
        fcntl.flock(owned, fcntl.LOCK_EX)
        require(build, owned)
        yield owned
    finally:
        # close only, not flock(LOCK_UN): descendants may still hold this OFD
        # after an ancestor failure and must retain protection until actual exit.
        os.close(owned)
