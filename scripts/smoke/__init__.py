"""Lightweight reusable black-box E2E smoke harness for Kodex (E2E40 R2a).

Standard-library core; optional offline-pinned dependencies (`aiohttp`, `redis`,
`PyYAML`) are loaded lazily only by live execution paths that require them.
"""

from __future__ import annotations

HARNESS_SPEC_ID = "E2E40-R2a"
HARNESS_SPEC_SHA256 = "80f5d652102f83e304d4fb007e8a0b65bf8e2394b03bdcc3a16669436eb436a1"
VALID_MODES = ("local", "1a", "1b", "1c", "2a", "2b")
SYSTEMD_MANAGED_MODES = ("local", "1a", "1b", "1c", "2b")
