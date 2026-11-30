"""Where the bridge's runtime is: given, in ``RAWDATA_BRIDGE_RUNTIME``, or inside this package (the platform wheels
carry it)."""

from __future__ import annotations

import os
import sys
from pathlib import Path

from .errors import RuntimeNotFoundError

RUNTIME_ENV = "RAWDATA_BRIDGE_RUNTIME"
LAUNCHER = Path("bridge") / "rawdata-bridge.jar"
BUNDLED = Path(__file__).parent / "_runtime"


def java(runtime: Path) -> Path:
    return runtime / "bin" / ("java.exe" if sys.platform == "win32" else "java")


def check(runtime: Path) -> Path:
    if java(runtime).is_file() and (runtime / LAUNCHER).is_file():
        return runtime
    raise RuntimeNotFoundError(
        f"{runtime} is no bridge runtime: it has no bin/java and {LAUNCHER.as_posix()} "
        "(make one with: java -jar rawdata-bridge-<version>.jar build-runtime)"
    )


def locate(given: str | os.PathLike[str] | None = None) -> Path:
    """The runtime to use: the one given, ``RAWDATA_BRIDGE_RUNTIME``, or the one in this package."""
    if given is not None:
        return check(Path(given))
    configured = os.environ.get(RUNTIME_ENV)
    if configured:
        return check(Path(configured))
    if BUNDLED.is_dir():
        return check(BUNDLED)
    raise RuntimeNotFoundError(
        f"No bridge runtime: this installation has none for {sys.platform} (a platform wheel has one); "
        f"set {RUNTIME_ENV} to a runtime made with build-runtime"
    )
