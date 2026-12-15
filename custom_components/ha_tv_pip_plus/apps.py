"""Apps installed on a TV, as reported by the HA TV PiP Plus receiver."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

APPS_REFRESH_SECONDS = 300


@dataclass(frozen=True)
class ReceiverApp:
    """One app on the TV."""

    label: str
    name: str
    package: str


def parse_apps(payload: Any) -> tuple[ReceiverApp, ...]:
    """Read the receiver's `/apps` answer, skipping malformed entries."""

    if not isinstance(payload, dict):
        return ()
    items = payload.get("apps")
    if not isinstance(items, list):
        return ()

    apps: list[ReceiverApp] = []
    seen: set[str] = set()
    for item in items:
        if not isinstance(item, dict):
            continue
        package = str(item.get("package") or "").strip()
        name = str(item.get("name") or "").strip()
        label = str(item.get("label") or name or package).strip()
        if not package or not label or label in seen:
            continue
        seen.add(label)
        apps.append(ReceiverApp(label=label, name=name or label, package=package))
    return tuple(apps)
