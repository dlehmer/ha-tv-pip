"""Tests for the TV state reported by the app."""

from custom_components.ha_tv_pip_plus.client import receiver_status_from_payload


def test_status_parses_tv_state() -> None:
    status = receiver_status_from_payload(
        {"tvState": {"screenOn": True, "mediaPlaying": False, "mediaSource": "audio"}}
    )

    assert status.screen_on is True
    assert status.media_playing is False
    assert status.media_source == "audio"


def test_older_app_reports_unknown_tv_state() -> None:
    status = receiver_status_from_payload({})

    assert status.screen_on is None
    assert status.media_playing is None
