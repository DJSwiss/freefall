"""The client's OS, from `platform` in session.create: macos, windows, linux, android.

It decides which keyboard the planner writes for (ctrl shortcuts on Windows
and Linux, where `cmd` is the Windows or Super key), which key combos the
safety gate treats as deleting or as plain navigation, and which shell text
it denies. A client that names no platform gets the brain's own OS.
"""

from __future__ import annotations

import sys

PLATFORMS = ("macos", "windows", "linux", "android")
PLATFORM_NAMES = {"macos": "macOS", "windows": "Windows", "linux": "Linux", "android": "Android"}
# Touch platforms: the planner taps and swipes, and keys are the phone's own
# (back, home, recents, return); there is no physical keyboard to plan for.
TOUCH_PLATFORMS = ("android",)


def local_platform() -> str:
    """The brain's own OS: Android or Windows when it runs there, else macOS."""
    if hasattr(sys, "getandroidapilevel"):
        return "android"  # the brain embedded in the Android app
    return "windows" if sys.platform == "win32" else "macos"


def resolve_platform(platform: str | None) -> str:
    if platform is None:
        return local_platform()
    if platform not in PLATFORMS:
        raise ValueError(f"unknown platform {platform!r}")
    return platform
