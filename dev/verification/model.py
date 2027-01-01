"""Execution contracts shared by the catalog, providers and engine."""

from dataclasses import dataclass
from pathlib import Path
import os


ROOT = Path(__file__).resolve().parents[2]
WRAPPER = "gradlew.bat" if os.name == "nt" else "gradlew"
TRIPLETS = {"linux": "x64-linux", "win32": "x64-windows", "darwin": "x64-osx"}


@dataclass(frozen=True)
class Suite:
    command: tuple[str, ...]
    requires: tuple[str, ...] = ()
    needs: tuple[str, ...] = ()
    timeout: int = 180
    inputs: tuple[str, ...] = ("dev",)
    outputs: tuple[str, ...] = ("diagnostic log",)
    trusted: bool = False
    env: tuple[tuple[str, str], ...] = ()
    junit: tuple[str, ...] = ()
    preserve: tuple[str, ...] = ()


@dataclass(frozen=True)
class Check:
    """One required job or matrix leg and its evidence."""

    job: str
    platform: str
    suites: tuple[str, ...]
    artifacts: tuple[str, ...]
