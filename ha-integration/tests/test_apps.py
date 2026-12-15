"""App list and app launching for HA TV PiP Plus."""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
from typing import Any

import pytest

import custom_components.ha_tv_pip_plus.button as button
import custom_components.ha_tv_pip_plus.client as client
import custom_components.ha_tv_pip_plus.select as select_platform
import custom_components.ha_tv_pip_plus.sensor as sensor
from custom_components.ha_tv_pip_plus.apps import ReceiverApp, parse_apps
from custom_components.ha_tv_pip_plus.client import ReceiverClientError
from custom_components.ha_tv_pip_plus.const import (
    CONF_DEVICE_ID,
    CONF_HOST,
    CONF_NAME,
    CONF_PORT,
    CONF_TOKEN,
)


class FakeHass:
    def __init__(self) -> None:
        self.data: dict[str, Any] = {}


@dataclass
class FakeEntry:
    entry_id: str
    data: dict[str, Any]
    options: dict[str, Any] | None = None


def _entry() -> FakeEntry:
    return FakeEntry(
        entry_id="entry-1",
        data={
            CONF_DEVICE_ID: "device-1",
            CONF_HOST: "10.0.0.236",
            CONF_NAME: "Nursery TV",
            CONF_PORT: 8765,
            CONF_TOKEN: "secret-token",
        },
        options={},
    )

APPS_PAYLOAD = {
    "count": 3,
    "apps": [
        {"label": "Netflix", "name": "Netflix", "package": "com.netflix.ninja"},
        {
            "label": "Settings (com.android.tv.settings)",
            "name": "Settings",
            "package": "com.android.tv.settings",
        },
        {
            "label": "YouTube",
            "name": "YouTube",
            "package": "com.google.android.youtube.tv",
        },
    ],
}


def _calls(monkeypatch: pytest.MonkeyPatch, answer: Any) -> list[tuple[Any, ...]]:
    calls: list[tuple[Any, ...]] = []

    async def fake_to_thread(func: Any, *args: Any) -> Any:
        calls.append(args)
        if isinstance(answer, Exception):
            raise answer
        return answer

    monkeypatch.setattr(asyncio, "to_thread", fake_to_thread)
    return calls


def test_parse_apps_reads_labels_and_skips_bad_entries() -> None:
    apps = parse_apps(
        {
            "apps": [
                {"label": "Netflix", "name": "Netflix", "package": "com.netflix.ninja"},
                {"label": "Netflix", "name": "Netflix", "package": "com.netflix.dupe"},
                {"label": "No package", "name": "No package"},
                "junk",
                {"name": "Plex", "package": "com.plexapp.android"},
            ]
        }
    )

    assert apps == (
        ReceiverApp("Netflix", "Netflix", "com.netflix.ninja"),
        ReceiverApp("Plex", "Plex", "com.plexapp.android"),
    )
    assert parse_apps(None) == ()
    assert parse_apps({"apps": "nope"}) == ()


def test_client_list_launch_and_home_use_the_token(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    calls = _calls(monkeypatch, APPS_PAYLOAD)
    listed = asyncio.run(client.async_list_apps("10.0.0.5", 8767, token="t"))
    assert listed == APPS_PAYLOAD
    expected = ("10.0.0.5", 8767, "/apps", {"includeMobile": False}, "t")
    assert calls[-1] == expected

    calls = _calls(monkeypatch, {"accepted": True})
    assert asyncio.run(
        client.async_launch_app("10.0.0.5", 8767, token="t", app="Netflix")
    )
    assert calls[-1] == ("10.0.0.5", 8767, "/apps/launch", {"app": "Netflix"}, "t")

    asyncio.run(
        client.async_launch_app("10.0.0.5", 8767, token="t", app="Netflix", uri="netflix://")
    )
    assert calls[-1][3] == {"app": "Netflix", "uri": "netflix://"}

    assert asyncio.run(client.async_go_home("10.0.0.5", 8767, token="t"))
    assert calls[-1] == ("10.0.0.5", 8767, "/apps/home", {}, "t")


def test_capabilities_report_app_launcher() -> None:
    on = client._parse_capabilities({"appLauncher": True})
    off = client._parse_capabilities({})
    assert on is not None and on.app_launcher is True
    assert off is not None and off.app_launcher is False


def _app_select() -> Any:
    selects: list[Any] = []

    def add(entities: list[Any], update_before_add: bool = False) -> None:
        selects.extend(entities)

    asyncio.run(select_platform.async_setup_entry(FakeHass(), _entry(), add))
    return selects[-1]


def test_launch_select_lists_the_tv_apps_and_opens_the_chosen_one(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    entity = _app_select()
    assert entity._attr_unique_id == "device-1_launch_app"
    assert entity._attr_available is False

    _calls(monkeypatch, APPS_PAYLOAD)
    asyncio.run(entity.async_update())
    assert entity._attr_available is True
    assert entity._attr_options == [
        "Netflix",
        "Settings (com.android.tv.settings)",
        "YouTube",
    ]

    calls = _calls(monkeypatch, {"accepted": True})
    asyncio.run(entity.async_select_option("YouTube"))
    assert calls[-1][2:] == ("/apps/launch", {"app": "YouTube"}, "secret-token")
    assert entity.current_option == "YouTube"

    with pytest.raises(ValueError):
        asyncio.run(entity.async_select_option("Not an app"))


def test_launch_select_reports_a_tv_that_refuses(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    entity = _app_select()
    _calls(monkeypatch, APPS_PAYLOAD)
    asyncio.run(entity.async_update())

    _calls(monkeypatch, ReceiverClientError("not_launchable"))
    with pytest.raises(select_platform.HomeAssistantError, match="not_launchable"):
        asyncio.run(entity.async_select_option("Netflix"))
    assert entity.current_option is None


def test_launch_select_is_unavailable_when_the_tv_cannot_be_reached(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    entity = _app_select()
    _calls(monkeypatch, APPS_PAYLOAD)
    asyncio.run(entity.async_update())

    _calls(monkeypatch, ReceiverClientError("cannot_connect"))
    asyncio.run(entity.async_update())
    assert entity._attr_available is False


def test_installed_apps_sensor_counts_apps_and_lists_packages(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    entity = sensor.ReceiverInstalledAppsSensor(_entry(), hass=FakeHass())
    assert entity._attr_available is False

    _calls(monkeypatch, APPS_PAYLOAD)
    asyncio.run(entity.async_update())

    assert entity._attr_available is True
    assert entity._attr_native_value == 3
    assert entity._attr_extra_state_attributes["apps"]["Netflix"] == "com.netflix.ninja"

    _calls(monkeypatch, ReceiverClientError("http_404"))
    asyncio.run(entity.async_update())
    assert entity._attr_available is False


def test_go_home_button_sends_the_tv_home(monkeypatch: pytest.MonkeyPatch) -> None:
    calls = _calls(monkeypatch, {"accepted": True})

    asyncio.run(button.ReceiverGoHomeButton(FakeHass(), _entry()).async_press())
    assert calls[-1][2:] == ("/apps/home", {}, "secret-token")

    _calls(monkeypatch, ReceiverClientError("cannot_connect"))
    with pytest.raises(button.HomeAssistantError):
        asyncio.run(button.ReceiverGoHomeButton(FakeHass(), _entry()).async_press())


def test_entities_show_icons_once_the_tv_has_sent_them(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Any
) -> None:
    import custom_components.ha_tv_pip_plus.icons as icons

    png = b"\x89PNG\r\n\x1a\nfake"

    async def fake_icons(
        host: str, port: int, *, token: str, apps: list[str], size: int = 128
    ) -> dict[str, Any]:
        import base64

        return {"icons": {app: base64.b64encode(png).decode() for app in apps}}

    monkeypatch.setattr(icons, "async_get_app_icons", fake_icons)

    class Config:
        def path(self, *parts: str) -> str:
            return str(tmp_path.joinpath(*parts))

    hass = FakeHass()
    hass.config = Config()  # type: ignore[attr-defined]

    selects: list[Any] = []

    def add(entities: list[Any], update_before_add: bool = False) -> None:
        selects.extend(entities)

    asyncio.run(select_platform.async_setup_entry(hass, _entry(), add))
    entity = selects[-1]
    _calls(monkeypatch, APPS_PAYLOAD)
    asyncio.run(entity.async_update())

    assert entity.entity_picture is None
    _calls(monkeypatch, {"accepted": True})
    asyncio.run(entity.async_select_option("Netflix"))
    assert entity.entity_picture == "/ha_tv_pip_plus_icons/com.netflix.ninja.png"

    apps_sensor = sensor.ReceiverInstalledAppsSensor(_entry(), hass=hass)
    _calls(monkeypatch, APPS_PAYLOAD)
    asyncio.run(apps_sensor.async_update())
    shown = apps_sensor._attr_extra_state_attributes["icons"]
    assert shown["YouTube"] == (
        "/ha_tv_pip_plus_icons/com.google.android.youtube.tv.png"
    )
    assert (tmp_path / ".ha_tv_pip_plus_app_icons" / "com.netflix.ninja.png").exists()
