"""App icons saved from the TVs for dashboards."""

from __future__ import annotations

import asyncio
import base64
import os
from pathlib import Path
from typing import Any

import pytest

import custom_components.ha_tv_pip_plus.icons as icons
from custom_components.ha_tv_pip_plus.apps import ReceiverApp
from custom_components.ha_tv_pip_plus.client import ReceiverClientError

PNG = b"\x89PNG\r\n\x1a\n" + b"fake-pixels"
ENCODED = base64.b64encode(PNG).decode()

APPS = (
    ReceiverApp("Netflix", "Netflix", "com.netflix.ninja"),
    ReceiverApp("YouTube", "YouTube", "com.google.android.youtube.tv"),
)


class FakeConfig:
    def __init__(self, root: Path) -> None:
        self.root = root

    def path(self, *parts: str) -> str:
        return str(self.root.joinpath(*parts))


class FakeHass:
    def __init__(self, root: Path | None = None) -> None:
        self.data: dict[str, Any] = {}
        if root is not None:
            self.config = FakeConfig(root)


def _fake_download(
    monkeypatch: pytest.MonkeyPatch, answer: Any
) -> list[list[str]]:
    requested: list[list[str]] = []

    async def fake(
        host: str, port: int, *, token: str, apps: list[str], size: int = 128
    ) -> dict[str, Any]:
        requested.append(list(apps))
        if isinstance(answer, Exception):
            raise answer
        return {"icons": {app: ENCODED for app in apps}, "missing": []}

    monkeypatch.setattr(icons, "async_get_app_icons", fake)
    return requested


def test_only_real_package_names_become_file_names() -> None:
    assert icons.is_safe_package("com.netflix.ninja")
    assert not icons.is_safe_package("../etc/passwd")
    assert not icons.is_safe_package("Netflix")
    assert not icons.is_safe_package("com.x/../../y")
    assert icons.icon_url("com.x.y") == "/ha_tv_pip_plus_icons/com.x.y.png"


def test_missing_icons_wants_stale_and_unsaved_not_unsafe(tmp_path: Path) -> None:
    fresh = tmp_path / "com.fresh.app.png"
    fresh.write_bytes(PNG)
    stale = tmp_path / "com.stale.app.png"
    stale.write_bytes(PNG)
    os.utime(stale, (1000, 1000))

    wanted = icons.missing_icons(
        tmp_path,
        ["com.fresh.app", "com.stale.app", "com.new.app", "../bad"],
        now=1000 + icons.ICON_MAX_AGE_SECONDS + 1,
        max_age=icons.ICON_MAX_AGE_SECONDS,
    )

    # The fresh file (just written) is kept; the stale file (mtime 1000) and the
    # unsaved app are wanted; the unsafe name is skipped.
    assert wanted == ["com.stale.app", "com.new.app"]


def test_fresh_file_is_not_downloaded_again(tmp_path: Path) -> None:
    fresh = tmp_path / "com.fresh.app.png"
    fresh.write_bytes(PNG)

    assert icons.missing_icons(tmp_path, ["com.fresh.app", "com.new.app"]) == [
        "com.new.app"
    ]


def test_sync_downloads_missing_icons_once(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    requested = _fake_download(monkeypatch, None)
    hass = FakeHass(tmp_path)

    first = asyncio.run(
        icons.async_sync_icons(hass, "10.0.0.5", 8767, token="t", apps=APPS)
    )
    assert first == {"com.netflix.ninja", "com.google.android.youtube.tv"}
    saved = tmp_path / ".ha_tv_pip_plus_app_icons" / "com.netflix.ninja.png"
    assert saved.read_bytes() == PNG
    assert len(requested) == 1

    again = asyncio.run(
        icons.async_sync_icons(hass, "10.0.0.5", 8767, token="t", apps=APPS)
    )
    assert again == first
    assert len(requested) == 1


def test_sync_asks_in_small_batches(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    requested = _fake_download(monkeypatch, None)
    apps = tuple(
        ReceiverApp(f"App {n}", f"App {n}", f"com.example.app{n}") for n in range(45)
    )

    result = asyncio.run(
        icons.async_sync_icons(FakeHass(tmp_path), "h", 1, token="t", apps=apps)
    )

    assert [len(chunk) for chunk in requested] == [20, 20, 5]
    assert len(result) == 45


def test_sync_ignores_a_tv_that_cannot_send_icons(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    _fake_download(monkeypatch, ReceiverClientError("http_404"))

    result = asyncio.run(
        icons.async_sync_icons(FakeHass(tmp_path), "h", 1, token="t", apps=APPS)
    )

    assert result == set()


def test_sync_rejects_bad_names_and_non_png_data(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    async def fake(
        host: str, port: int, *, token: str, apps: list[str], size: int = 128
    ) -> dict[str, Any]:
        return {
            "icons": {
                "com.good.app": ENCODED,
                "../../escape": ENCODED,
                "com.notpng.app": base64.b64encode(b"<html>").decode(),
                "com.garbage.app": "!!!not base64!!!",
            }
        }

    monkeypatch.setattr(icons, "async_get_app_icons", fake)
    apps = (ReceiverApp("Good", "Good", "com.good.app"),)

    result = asyncio.run(
        icons.async_sync_icons(FakeHass(tmp_path), "h", 1, token="t", apps=apps)
    )

    directory = tmp_path / ".ha_tv_pip_plus_app_icons"
    assert result == {"com.good.app"}
    assert sorted(path.name for path in directory.iterdir()) == ["com.good.app.png"]
    assert not (tmp_path / "escape.png").exists()


def test_sync_does_nothing_without_a_config_path(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    requested = _fake_download(monkeypatch, None)

    result = asyncio.run(
        icons.async_sync_icons(FakeHass(), "h", 1, token="t", apps=APPS)
    )

    assert result == set()
    assert requested == []
