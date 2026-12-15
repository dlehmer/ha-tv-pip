"""Select platform for HA TV PiP Plus: per-TV turn-on and do-not-disturb choices."""

from __future__ import annotations

from datetime import timedelta
from typing import TYPE_CHECKING, Any

from .appearance import CONF_TV_MEDIA_BEHAVIOR, TV_MEDIA_BEHAVIORS, tv_media_behavior
from .apps import APPS_REFRESH_SECONDS, ReceiverApp, parse_apps
from .client import ReceiverClientError, async_launch_app, async_list_apps
from .const import CONF_TOKEN
from .entity import ReceiverEntity
from .icons import async_sync_icons, icon_url
from .schedule import (
    CONF_DND_ENTITY_STATE,
    CONF_WAKE_MODE,
    DND_ENTITY_STATES,
    WAKE_MODES,
)
from .schedule_entity import ReceiverScheduleEntity
from .stills import CONF_WOKEN_TV_VIEW, WOKEN_TV_VIEWS, still_options

if TYPE_CHECKING:

    class SelectEntity:
        """Fallback base for unit tests outside Home Assistant."""

    class EntityCategory:
        """Fallback entity category for unit tests outside Home Assistant."""

        CONFIG = "config"

    class HomeAssistantError(Exception):
        """Fallback Home Assistant error for unit tests."""


else:
    try:
        from homeassistant.components.select import SelectEntity
        from homeassistant.const import EntityCategory
        from homeassistant.exceptions import HomeAssistantError
    except ModuleNotFoundError:

        class HomeAssistantError(Exception):
            """Fallback Home Assistant error for unit tests."""

        class SelectEntity:
            """Fallback base for unit tests outside Home Assistant."""

        class EntityCategory:
            """Fallback entity category for unit tests outside Home Assistant."""

            CONFIG = "config"


SCAN_INTERVAL = timedelta(seconds=APPS_REFRESH_SECONDS)


async def async_setup_entry(hass: Any, entry: Any, async_add_entities: Any) -> None:
    """Set up the schedule select entities for one TV."""

    async_add_entities(
        [
            ReceiverScheduleSelect(
                hass,
                entry,
                key=CONF_WAKE_MODE,
                name="Turn TV on for popups",
                choices=WAKE_MODES,
                icon="mdi:television-classic",
            ),
            ReceiverScheduleSelect(
                hass,
                entry,
                key=CONF_TV_MEDIA_BEHAVIOR,
                name="During popups, what's playing should",
                choices=TV_MEDIA_BEHAVIORS,
                icon="mdi:play-pause",
                read=lambda entry: tv_media_behavior(entry.options),
            ),
            ReceiverScheduleSelect(
                hass,
                entry,
                key=CONF_WOKEN_TV_VIEW,
                name="When the TV is turned on, show",
                choices=WOKEN_TV_VIEWS,
                icon="mdi:image-frame",
                read=lambda entry: still_options(entry.options)[CONF_WOKEN_TV_VIEW],
            ),
            ReceiverScheduleSelect(
                hass,
                entry,
                key=CONF_DND_ENTITY_STATE,
                name="Do not disturb when control entity is",
                choices=DND_ENTITY_STATES,
                icon="mdi:toggle-switch",
            ),
        ]
    )
    async_add_entities([ReceiverAppLauncherSelect(hass, entry)], True)


class ReceiverScheduleSelect(ReceiverScheduleEntity, SelectEntity):
    """A choice stored in this TV's options."""

    def __init__(
        self,
        hass: Any,
        entry: Any,
        *,
        key: str,
        name: str,
        choices: tuple[str, ...],
        icon: str,
        read: Any = None,
    ) -> None:
        super().__init__(hass, entry, key=key, name=name, icon=icon)
        self._read = read
        self._option_key = key
        self._attr_options = list(choices)
        self._attr_entity_category = EntityCategory.CONFIG

    @property
    def current_option(self) -> str:
        if self._read is not None:
            return str(self._read(self.entry))
        return str(self.settings[self._option_key])

    async def async_select_option(self, option: str) -> None:
        if option not in self._attr_options:
            raise ValueError(f"Unsupported option: {option}")
        await self._async_set(self._option_key, option)


class ReceiverAppLauncherSelect(ReceiverEntity, SelectEntity):
    """Pick an app and the TV opens it. The options are the apps installed on the TV."""

    def __init__(self, hass: Any, entry: Any) -> None:
        super().__init__(entry, key="launch_app", name="Launch app")
        self.hass = hass
        self._attr_icon = "mdi:apps"
        self._attr_should_poll = True
        self._attr_available = False
        self._apps: tuple[ReceiverApp, ...] = ()
        self._last_launched: str | None = None
        self._attr_options: list[str] = []
        self._with_icon: set[str] = set()

    @property
    def current_option(self) -> str | None:
        return self._last_launched

    @property
    def entity_picture(self) -> str | None:
        """The icon of the app opened last, once the TV has sent it."""

        for app in self._apps:
            if app.label == self._last_launched and app.package in self._with_icon:
                return icon_url(app.package)
        return None

    async def async_update(self) -> None:
        """Refresh the list of apps on the TV."""

        try:
            payload = await async_list_apps(
                self.host, self.port, token=str(self.entry.data[CONF_TOKEN])
            )
        except ReceiverClientError:
            # Off, asleep, or running a TV app from before app launching existed.
            self._attr_available = False
            return

        self._apps = parse_apps(payload)
        self._attr_options = [app.label for app in self._apps]
        self._attr_available = True
        self._with_icon = await async_sync_icons(
            self.hass,
            self.host,
            self.port,
            token=str(self.entry.data[CONF_TOKEN]),
            apps=self._apps,
        )

    async def async_select_option(self, option: str) -> None:
        """Open the chosen app on the TV."""

        if option not in self._attr_options:
            raise ValueError(f"Unsupported option: {option}")
        try:
            accepted = await async_launch_app(
                self.host,
                self.port,
                token=str(self.entry.data[CONF_TOKEN]),
                app=option,
            )
        except ReceiverClientError as error:
            raise HomeAssistantError(f"Could not open {option}: {error}") from error
        if not accepted:
            raise HomeAssistantError(f"The TV did not accept opening {option}")
        self._last_launched = option
        write_state = getattr(self, "async_write_ha_state", None)
        if callable(write_state):
            write_state()
