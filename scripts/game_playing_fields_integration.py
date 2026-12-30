"""Local MySQL/HTTP audit of playing fields (game-session API version 26) with isolated fixtures.

Plays one evening with short times against a running server: two zones uploaded as one KML file, the first active
before the game starts, the second announced and activated by its times while no Tool has control, a reminder, a
field whose times both pass while the server is down, and one deleted in Traccar. After each step it checks what a
player, a supporter, a hunter and a spectator can read of the map and the game status, the alerts they get, the
geofence a tracker is checked against, and the session log. With ``--tool-source`` the Tool's own gateway, session
view, monitoring and timeline read the same server. See ``game_notification_integration.py`` for the environment and
the fixtures; no fixture account has push tokens, so nothing leaves the machine.

    python scripts/game_playing_fields_integration.py --tool-source ../Traccar-Tool/src
"""

import argparse
import base64
from datetime import datetime, timedelta, timezone
import json
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

import game_notification_integration as api

API_VERSION = 26
KML = "application/vnd.google-earth.kml+xml"
ROLES = {"player": "Anna", "supporter": "Sue", "hunter": "Hugo", "spectator": "Vera"}
PLAYING = ("player", "supporter")
STATE, FROM, FOR = "traccarToolFieldState", "traccarToolFieldFrom", "traccarToolFieldRoles"


def square(west):
    """A ring around latitude 47.5, one tenth of a degree wide, as KML coordinates."""
    east = round(west + 0.1, 6)
    return f"{west},47.4,0 {east},47.4,0 {east},47.6,0 {west},47.6,0 {west},47.4,0"


def placemark(name, west, extra=""):
    title = f"<name>{name}</name>" if name else ""
    return (f"<Placemark>{title}<Polygon><outerBoundaryIs><LinearRing><coordinates>{square(west)}</coordinates>"
            f"</LinearRing></outerBoundaryIs>{extra}</Polygon></Placemark>")


def kml(*placemarks):
    return ('<?xml version="1.0" encoding="UTF-8"?><kml xmlns="http://www.opengis.net/kml/2.2"><Document>'
            + "".join(placemarks) + "</Document></kml>").encode()


def file_request(method, query, content=None, *, credentials=(api.EMAIL, api.PASSWORD)):
    """``(status, bytes)`` of one call of ``/geofences/kml``."""
    headers = {"Authorization": "Basic " + base64.b64encode(":".join(credentials).encode()).decode()}
    if content is not None:
        headers["Content-Type"] = KML
    message = urllib.request.Request(api.BASE + "/api/geofences/kml?" + query, data=content, headers=headers,
                                     method=method)
    try:
        with urllib.request.urlopen(message, timeout=15) as response:
            return response.status, response.read()
    except urllib.error.HTTPError as error:
        return error.code, error.read()


def wait_until(check, seconds, what):
    """The first true answer of ``check()``."""
    deadline = time.monotonic() + seconds
    while True:
        result = check()
        if result:
            return result
        assert time.monotonic() < deadline, f"{what} did not happen within {seconds} s"
        time.sleep(0.2)


class Evening:
    """The session, its people and what they see."""

    def __init__(self, fixtures):
        self.fixtures = fixtures
        self.session_id = api.create_game_session("fields")
        self.path = f"/game-sessions/{self.session_id}/playing-fields"
        self.credentials, self.trackers, self.sockets, self.members = {}, {}, {}, {}
        for role, name in ROLES.items():
            member = self.members[role] = api.plan(self.session_id, role, name)
            user, self.credentials[role] = fixtures.account(f"{api.PREFIX}-pf-{role}", readonly=True)
            api.bind_account(self.session_id, member["id"], user["id"])
            if role != "spectator":
                self.trackers[role] = fixtures.device(f"{api.PREFIX}-pf-{role}")
                api.bind_tracker(self.session_id, member["id"], self.trackers[role]["id"])
        self.known_alerts = {role: set() for role in ROLES}
        self.log_cursor = 0

    # -- the operator --------------------------------------------------------------------------------------------------
    def field(self, geofence_id):
        fields = api.request("GET", self.path)["fields"]
        return next((item for item in fields if item["geofenceId"] == geofence_id), None)

    def revision(self, geofence_id):
        item = self.field(geofence_id)
        return item["revision"] if item else 0

    def save(self, geofence_id, applies=(), sees=(), show=None, active=None, expected=200, revision=None, **extra):
        return api.request("PUT", f"{self.path}/{geofence_id}", {
            "expectedRevision": self.revision(geofence_id) if revision is None else revision,
            "applies": list(applies), "sees": list(sees), "showAt": show and api.iso(show),
            "activeAt": active and api.iso(active), **extra}, expected=expected)

    def switch(self, geofence_id, state):
        return api.request("POST", f"{self.path}/{geofence_id}/state", {
            "expectedRevision": self.revision(geofence_id), "state": state})

    # -- the members ---------------------------------------------------------------------------------------------------
    def map(self, role):
        """``{name: attributes}`` of the geofences the member's map has."""
        return {item["name"]: item["attributes"]
                for item in api.request("GET", "/geofences", credentials=self.credentials[role])}

    def states(self, role):
        return {name: attributes.get(STATE) for name, attributes in self.map(role).items()}

    def next_field(self, role):
        return (api.request("GET", "/game-status", credentials=self.credentials[role])["status"] or {}).get("nextField")

    def new_alerts(self, role):
        """The playing-field alerts since the last call, oldest first, without their time in brackets."""
        items = [item for item in api.page(self.session_id, self.credentials[role], limit=100)["items"]
                 if item["type"] == "playingFieldChanged" and item["id"] not in self.known_alerts[role]]
        self.known_alerts[role].update(item["id"] for item in items)
        items.sort(key=lambda item: item["occurredAt"])
        return [re.sub(r"\d{1,2}(?: \w+|\.\d+\.), (?=\d\d:\d\d)", "", re.sub(r"^\[[\d:]+\] ", "", item["message"]))
                for item in items]

    def expect_alerts(self, **patterns):
        """Exactly one alert per role named, matching the pattern, and none for the others."""
        for role in ROLES:
            alerts = self.new_alerts(role)
            pattern = patterns.get(role)
            if pattern is None:
                assert alerts == [], (role, alerts)
            else:
                assert len(alerts) == 1 and re.fullmatch(pattern, alerts[0]), (role, pattern, alerts)

    # -- the log and Traccar -------------------------------------------------------------------------------------------
    def log(self):
        """The new field events of the server since the last call."""
        page = api.request("GET", f"/game-sessions/{self.session_id}/logs?events=true&after={self.log_cursor}")
        if page["items"]:
            self.log_cursor = max(item["id"] for item in page["items"])
        return [item["data"] for item in page["items"] if item["category"] == "field"]

    def checked_against(self, role):
        """The geofences that Traccar checks the member's tracker against."""
        return {item["name"] for item in api.request("GET", f"/geofences?deviceId={self.trackers[role]['id']}")}

    def place(self, longitude):
        for role in self.trackers:
            api.upload(self.trackers[role]["uniqueId"], 47.5, longitude)

    def events(self, role, since):
        """``[(type, geofence)]`` of the member's tracker."""
        query = urllib.parse.urlencode({"deviceId": self.trackers[role]["id"], "type": ["geofenceEnter", "geofenceExit"],
                                        "from": since.isoformat(), "to": api.iso(minutes=1)}, doseq=True)
        return [(item["type"], item["geofenceId"]) for item in api.request("GET", "/reports/events?" + query)]


def now(**delta):
    return datetime.now(timezone.utc) + timedelta(**delta)


def audit_files(evening, fixtures):
    """One file with two polygons becomes two hidden geofences, and the export gives the same back."""
    first, second = f"{api.PREFIX} Zone 1", f"{api.PREFIX} Zürich & Zone 2"
    content = kml(placemark(first, 8.4), placemark(None, 8.6))
    query = urllib.parse.urlencode({"name": second})
    status, answer = file_request("POST", query, content)
    assert status == 200, answer
    created = json.loads(answer)
    fixtures.geofences.extend(item["id"] for item in created)
    assert [item["name"] for item in created] == [first, second], created
    assert all(item["attributes"] == {"hide": True} for item in created), created

    status, exported = file_request("GET", "&".join(f"id={item['id']}" for item in created))
    assert status == 200, exported
    status, answer = file_request("POST", "name=x", exported)
    assert status == 200, answer
    again = json.loads(answer)
    fixtures.geofences.extend(item["id"] for item in again)
    assert [item["name"] for item in again] == [first + " (2)", second + " (2)"], again
    assert [item["area"] for item in again] == [item["area"] for item in created], "the export changed a boundary"

    known = len(api.request("GET", "/geofences?all=true"))
    hole = "<innerBoundaryIs><LinearRing><coordinates>8.41,47.45 8.42,47.45 8.42,47.46</coordinates></LinearRing>" \
           "</innerBoundaryIs>"
    for bad in (kml(placemark("Good", 8.4), placemark("Hole", 8.6, hole)), kml(), b"no KML",
                b'<!DOCTYPE kml [<!ENTITY e SYSTEM "file:///etc/passwd">]><kml>&e;</kml>'):
        status, answer = file_request("POST", "name=bad", bad)
        assert status == 400 and b"passwd" not in answer, (status, answer)
    assert len(api.request("GET", "/geofences?all=true")) == known, "a refused file left a geofence"

    available = {item["geofenceId"] for item in api.request("GET", evening.path)["available"]}
    assert {item["id"] for item in (*created, *again)} <= available
    for role in ROLES:
        assert evening.map(role) == {}, f"the {role} has a geofence nobody showed"
        status, _answer = file_request("GET", f"id={created[0]['id']}", credentials=evening.credentials[role])
        assert status in (400, 403, 404), f"the {role} exported a hidden geofence"
        status, _answer = file_request("POST", "name=x", content, credentials=evening.credentials[role])
        assert status in (400, 403), f"the {role} uploaded a geofence"
    return [(item["id"], item["name"]) for item in (*created, *again)]


def audit_before_the_game(evening, zone_1, name_1):
    evening.save(zone_1, PLAYING)
    evening.switch(zone_1, "active")
    for role in PLAYING:
        assert evening.map(role)[name_1] == {STATE: "active", FOR: "player,supporter"}, evening.map(role)
        assert evening.checked_against(role) == {name_1}
    assert evening.map("hunter") == {} and evening.checked_against("hunter") == set()
    assert api.refusal("PUT", f"{evening.path}/{zone_1}", {"expectedRevision": 1, "applies": ["hunter"], "sees": []})
    assert evening.field(zone_1)["applies"] == list(PLAYING), "an outdated change was stored"

    api.execute(evening.session_id)
    started = evening.log()
    assert [(item["type"], item["name"], item.get("atStart")) for item in started] == [("active", name_1, True)], started
    evening.expect_alerts()


def audit_times(evening, zone_1, name_1, zone_2, name_2):
    """The plan's example: announced and activated by its times, while no Tool has control."""
    show, active = now(seconds=5), now(seconds=14)
    evening.save(zone_2, PLAYING, ["hunter"], show, active)
    assert evening.states("player") == {name_1: "active"}, "a planned field is no secret any more"
    for role in ROLES:
        evening.sockets[role] = evening.fixtures.socket(evening.credentials[role])
        api.drain(evening.sockets[role])
    api.release_controller()

    wait_until(lambda: evening.field(zone_2)["state"] == "shown", 9, "The announcement")
    delay = (now() - show).total_seconds()
    assert delay < 3, f"shown {delay:.1f} s late"
    for role in ("player", "supporter", "hunter"):
        api.wait_for_invalidation(evening.sockets[role], "geofences", 3)
        seen = evening.map(role)[name_2]
        assert seen.pop(FROM)[:19] == active.strftime("%Y-%m-%dT%H:%M:%S"), seen
        assert seen == {STATE: "shown", FOR: "player,supporter"}, seen
    assert evening.checked_against("player") == {name_1}, "a shown field is checked already"
    assert [evening.next_field(role) and evening.next_field(role)["name"] for role in ("player", "supporter", "hunter")] \
        == [name_2, name_2, None]
    quoted = re.escape(f"“{name_2}”")
    evening.expect_alerts(
        player=rf"New playing field {quoted} from \d\d:\d\d\. It is dashed on the map\.",
        supporter=rf"New playing field {quoted} from \d\d:\d\d\. It is dashed on the map\.",
        hunter=rf"New playing field {quoted} for .+ from \d\d:\d\d\. It does not apply to you\.")

    wait_until(lambda: evening.field(zone_2)["state"] == "active", 14, "The activation")
    delay = (now() - active).total_seconds()
    assert delay < 3, f"active {delay:.1f} s late"
    for role in PLAYING:
        api.wait_for_invalidation(evening.sockets[role], "geofences", 3)
        assert evening.states(role) == {name_2: "active"}, "the old field is still on the map"
        assert evening.checked_against(role) == {name_2}
    assert evening.states("hunter") == {name_2: "active"} and evening.checked_against("hunter") == set()
    assert evening.field(zone_1)["state"] == "hidden" and evening.next_field("player") is None
    applies = rf"The playing field {quoted} applies now\. Go there if you are outside it\."
    evening.expect_alerts(player=applies, supporter=applies)
    events = evening.log()
    assert [(item["type"], item.get("planned")) for item in events] \
        == [("edited", None), ("shown", True), ("active", True)], events
    assert [item["geofenceId"] for item in events[2]["replaced"]] == [zone_1], events[2]


def audit_tracking(evening, zone_2):
    """Traccar tells of the active field only, and an outdated web page cannot hide it."""
    since = now(seconds=-1)
    evening.place(8.65)
    wait_until(lambda: evening.events("player", since) == [("geofenceEnter", zone_2)], 10, "The entry")
    evening.place(8.45)
    wait_until(lambda: ("geofenceExit", zone_2) in evening.events("player", since), 10, "The exit")
    assert {geofence for _kind, geofence in evening.events("player", since)} == {zone_2}, "the old field counts"
    assert evening.events("hunter", since) == []

    before = evening.map("player")
    stale = next(item for item in api.request("GET", "/geofences?all=true") if item["id"] == zone_2)
    stale["attributes"] = {"hide": True, "color": "#ff0000"}
    api.request("PUT", f"/geofences/{zone_2}", stale)
    name = stale["name"]
    assert evening.map("player")[name] == {**before[name], "color": "#ff0000"}, evening.map("player")
    field = evening.field(zone_2)
    assert field["activatedAt"] < field["appliesSince"], "a location from before the edit would count"


def audit_phone(evening, zone_2):
    """A new phone, bound while the field is active, is checked against it instead of the old one."""
    old, new = evening.trackers["player"], evening.fixtures.device(f"{api.PREFIX}-pf-new-phone")
    api.bind_tracker(evening.session_id, evening.members["player"]["id"], new["id"])
    evening.trackers["player"] = new
    names = {item["id"]: item["name"] for item in api.request("GET", "/geofences?all=true")}
    assert evening.checked_against("player") == {names[zone_2]}
    assert api.request("GET", f"/geofences?deviceId={old['id']}") == [], "the old phone is still checked"


def audit_reminder(evening, zone_3, name_3):
    """Announced more than 15 minutes ahead: the reminder comes 15 minutes before."""
    api.acquire_controller()
    evening.save(zone_3, ["hunter"], (), None, now(minutes=15, seconds=5))
    evening.switch(zone_3, "shown")
    quoted = re.escape(f"“{name_3}”")
    evening.expect_alerts(hunter=rf"New playing field {quoted} from \d\d:\d\d\. It is dashed on the map\.")
    wait_until(lambda: evening.field(zone_3)["remindedAt"], 9, "The reminder")
    evening.expect_alerts(
        hunter=rf"The playing field {quoted} applies in 15 minutes, from \d\d:\d\d\. Go there in time\.")
    evening.switch(zone_3, "hidden")
    evening.expect_alerts(hunter=rf"The announced playing field {quoted} was withdrawn\.")
    assert [item["type"] for item in evening.log()] == ["edited", "shown", "hidden"]


def audit_restart(evening, zone_3, name_3):
    """Both times pass while the server is down: the field applies afterwards, and one alert says so."""
    evening.save(zone_3, ["hunter"], (), now(seconds=2.5), now(seconds=3.5))
    api.restart_server()
    wait_until(lambda: evening.field(zone_3)["state"] == "active", 10, "The activation after the restart")
    evening.expect_alerts(
        hunter=rf"The playing field {re.escape(f'“{name_3}”')} applies now\. Go there if you are outside it\.")
    assert evening.checked_against("hunter") == {name_3}


def audit_tool(evening, tool_source, zone_1, zone_2, zone_3):
    """What the Tool reads: the fields, its view of them for monitoring, a refusal, and the timeline."""
    from traccar_game_manager.application.live_session.session_log import SessionLogFeed
    from traccar_game_manager.domain.game.log_timeline import RANGE_GAME, build_field_timeline
    from traccar_game_manager.domain.game.log_wording import WordingContext
    from traccar_game_manager.infrastructure.traccar.client import TraccarClient
    from traccar_game_manager.infrastructure.traccar.game_sessions import GameSessionConflictError
    from traccar_game_manager.infrastructure.traccar.playing_fields import PlayingFieldGateway
    sessions = api.tool_api_client(tool_source)
    client = TraccarClient(api.BASE, api.UPLOAD, api.EMAIL, api.PASSWORD, transport=api.FencedRequests())
    gateway = PlayingFieldGateway(sessions, evening.session_id, client)
    fields = gateway.get()
    assert {item.geofence_id: item.state for item in fields.fields}[zone_2] == "active"
    try:
        gateway.save(zone_2, 1, ("hunter",), (), None, None)
    except GameSessionConflictError as error:
        assert str(error), "a refusal without its sentence"
    else:
        raise AssertionError("the Tool overwrote a newer field")
    name = f"{api.PREFIX} Tool"
    created = gateway.upload(gateway.export((zone_2,)), name)
    evening.fixtures.geofences.extend(created)
    assert len(created) == 1 and created[0] in {item.geofence_id for item in gateway.get().available}

    feed = SessionLogFeed(WordingContext)
    feed.add_rows(sessions.all_logs(evening.session_id))
    timeline = build_field_timeline(feed.entries(), gateway.get().fields, RANGE_GAME, now(), show_planned=False)
    def look(bar):
        colour = "full" if not bar.pale else "pale, then full" if bar.full_from else "pale"
        return bar.geofence_id, colour, bar.ongoing

    # One bar per use. The hunters only see zone 2; zone 3 was withdrawn once and became active during the restart.
    playing = [(zone_1, "full", False), (zone_2, "pale, then full", True)]
    assert {lane.name: [look(bar) for bar in sorted(lane.bars, key=lambda bar: bar.start)] for lane in timeline.lanes} \
        == {"Players": playing, "Supporters": playing,
            "Hunters": [(zone_2, "pale", True), (zone_3, "pale", False), (zone_3, "full", True)]}, timeline.lanes


def audit_deletion(evening, zone_2):
    """The geofence of the active field deleted in Traccar, while no Tool has control."""
    evening.log()
    api.release_controller()
    api.request("DELETE", f"/geofences/{zone_2}", expected=204)
    evening.fixtures.geofences.remove(zone_2)
    assert evening.field(zone_2) is None
    # The runner notices it within a second. It writes the event and the alerts together.
    events = []
    wait_until(lambda: events.extend(evening.log()) or events, 5, "The event of the deleted geofence")
    assert [item["type"] for item in events] == ["deleted"], events
    removed = r"Your playing field was removed\. You have none at the moment\."
    evening.expect_alerts(player=removed, supporter=removed)
    assert evening.states("player") == {} and evening.checked_against("player") == set()


def main(tool_source=None):
    api.wait_for_server()
    begun = time.monotonic()
    admin_id = api.create_admin()
    fixtures = api.Fixtures()
    try:
        api.acquire_controller()
        assert api.request("GET", "/game-sessions/capabilities") == {"apiVersion": API_VERSION}
        evening = Evening(fixtures)
        (zone_1, name_1), (zone_2, name_2), (zone_3, name_3), _spare = audit_files(evening, fixtures)
        audit_before_the_game(evening, zone_1, name_1)
        audit_times(evening, zone_1, name_1, zone_2, name_2)
        audit_tracking(evening, zone_2)
        audit_reminder(evening, zone_3, name_3)
        audit_phone(evening, zone_2)
        audit_restart(evening, zone_3, name_3)
        api.acquire_controller()
        if tool_source:
            audit_tool(evening, tool_source, zone_1, zone_2, zone_3)
        audit_deletion(evening, zone_2)
        api.acquire_controller()
        print(f"MySQL/HTTP playing-field audit passed in {time.monotonic() - begun:.0f} s: KML upload and export, a "
              "field active before the game, one announced and activated by its times without a Tool, its alerts, map "
              "attributes and tracker links for every group, Traccar's events, an outdated web page, the reminder, "
              "both times passed during a restart, and a geofence deleted in Traccar"
              + (", and the Tool's gateway and timeline." if tool_source else "."))
    finally:
        fixtures.remove()
        api.delete_game_sessions()
        api.release_controller()
        api.delete_admin(admin_id)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tool-source", help="Traccar Tool src directory, for the Tool's part of the audit")
    arguments = parser.parse_args()
    if arguments.tool_source:
        sys.path.insert(0, arguments.tool_source)
    main(arguments.tool_source)
