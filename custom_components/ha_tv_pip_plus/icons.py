"""App icons from the TVs, saved in Home Assistant so dashboards can show them."""

from __future__ import annotations

import asyncio
import base64
import binascii
import re
import time
from pathlib import Path
from typing import Any

from .apps import ReceiverApp
from .client import ReceiverClientError, async_get_app_icons
from .const import DOMAIN

ICON_URL_BASE = "/ha_tv_pip_plus_icons"
ICON_SIZE = 128
ICON_MAX_AGE_SECONDS = 30 * 24 * 60 * 60
ICONS_PER_REQUEST = 20
DATA_ICONS_REGISTERED = "app_icons_registered"
DATA_ICONS_LOCK = "app_icons_lock"

_PACKAGE_PATTERN = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$")


def icon_directory(hass: Any) -> Path | None:
    """Where icons are kept, or None when Home Assistant's config path is unknown."""

    config = getattr(hass, "config", None)
    if config is None or not hasattr(config, "path"):
        return None
    return Path(config.path(f".{DOMAIN}_app_icons"))


def icon_url(package: str) -> str:
    """The address a dashboard can load this app's icon from."""

    return f"{ICON_URL_BASE}/{package}.png"


def is_safe_package(package: str) -> bool:
    """Package names only: they become file names."""

    return bool(_PACKAGE_PATTERN.match(package))


def missing_icons(
    directory: Path,
    packages: list[str],
    *,
    now: float | None = None,
    max_age: float = ICON_MAX_AGE_SECONDS,
) -> list[str]:
    """Packages that have no saved icon yet, or one older than `max_age` seconds."""

    current = time.time() if now is None else now
    wanted: list[str] = []
    for package in packages:
        if not is_safe_package(package):
            continue
        path = directory / f"{package}.png"
        try:
            fresh = current - path.stat().st_mtime < max_age
        except OSError:
            fresh = False
        if not fresh:
            wanted.append(package)
    return wanted


def saved_icons(directory: Path, packages: list[str]) -> set[str]:
    """Packages whose icon file exists."""

    return {
        package
        for package in packages
        if is_safe_package(package) and (directory / f"{package}.png").is_file()
    }


def _save_icons(directory: Path, icons: dict[str, str]) -> int:
    directory.mkdir(parents=True, exist_ok=True)
    saved = 0
    for package, encoded in icons.items():
        if not is_safe_package(package):
            continue
        try:
            data = base64.b64decode(encoded, validate=True)
        except (binascii.Error, ValueError):
            continue
        if not data.startswith(b"\x89PNG"):
            continue
        target = directory / f"{package}.png"
        temporary = directory / f".{package}.png.tmp"
        temporary.write_bytes(data)
        temporary.replace(target)
        saved += 1
    return saved


async def async_sync_icons(
    hass: Any,
    host: str,
    port: int,
    *,
    token: str,
    apps: tuple[ReceiverApp, ...],
) -> set[str]:
    """Download icons we don't have yet. Returns the packages that have an icon.

    Icons are a nicety: if the TV can't send them (off, or an older TV app), the
    ones already saved are still used and nothing is raised.
    """

    directory = icon_directory(hass)
    if directory is None:
        return set()

    packages = [app.package for app in apps]
    domain_data = hass.data.setdefault(DOMAIN, {})
    lock = domain_data.setdefault(DATA_ICONS_LOCK, asyncio.Lock())
    loop = asyncio.get_running_loop()

    async with lock:
        wanted = await loop.run_in_executor(
            None, lambda: missing_icons(directory, packages)
        )
        for start in range(0, len(wanted), ICONS_PER_REQUEST):
            chunk = wanted[start : start + ICONS_PER_REQUEST]
            try:
                payload = await async_get_app_icons(
                    host, port, token=token, apps=chunk, size=ICON_SIZE
                )
            except ReceiverClientError:
                break
            icons = payload.get("icons")
            if isinstance(icons, dict):
                await loop.run_in_executor(
                    None,
                    lambda icons=icons: _save_icons(  # type: ignore[misc]
                        directory,
                        {
                            str(key): value
                            for key, value in icons.items()
                            if isinstance(value, str)
                        },
                    ),
                )
        return await loop.run_in_executor(
            None, lambda: saved_icons(directory, packages)
        )


async def async_register_icon_path(hass: Any) -> None:
    """Serve saved icons at /ha_tv_pip_plus_icons/<package>.png, once."""

    domain_data = hass.data.setdefault(DOMAIN, {})
    if domain_data.get(DATA_ICONS_REGISTERED):
        return
    http = getattr(hass, "http", None)
    directory = icon_directory(hass)
    if http is None or directory is None:
        return

    try:
        from homeassistant.components.http import (  # type: ignore[import-not-found]
            StaticPathConfig,
        )
    except ImportError:
        return

    await asyncio.get_running_loop().run_in_executor(
        None, lambda: directory.mkdir(parents=True, exist_ok=True)
    )
    await http.async_register_static_paths(
        [StaticPathConfig(ICON_URL_BASE, str(directory), False)]
    )
    domain_data[DATA_ICONS_REGISTERED] = True
