"""Local MySQL/HTTP audit of transport and buildings (game-session API version 22) with isolated fixtures.

Plays rides and building visits of one temporary session against a running server: the limits and their jokers,
entries of members and operators with every refusal, penalties (live pings to the hunters' mirrors) the server starts
by itself or an operator starts, breaks, a game stop, a catch and a reset. After each step it checks what the person,
another participant, a hunter, a spectator and the operator can read, and the alerts the server writes. Creates a
temporary administrator and temporary members' accounts and removes every fixture afterwards; see
``game_notification_integration.py`` for the environment variables.

To make time pass without waiting, the audit moves the start of its own session's first run period one hour back.
"""

import base64
from datetime import datetime, timedelta, timezone
import json
import re
import time
import urllib.error
import urllib.request
from uuid import uuid4

import game_notification_integration as api
from game_sessions_integration import Game, positions_since, report_fix

API_VERSION = 22
ADMIN = (api.EMAIL, api.PASSWORD)
HUNTERS = "the hunters"

RULES = {
    "publicTransport": {"active": True, "limit": "stations", "player_amount": 6, "supporter_amount": 6,
                        "on_exceeded": "automatic", "penalty_interval_seconds": 1},
    "taxi": {"active": True, "limit": "rides", "player_amount": 1, "supporter_amount": 1,
             "on_exceeded": "operator", "penalty_interval_seconds": 1},
    "hitchhiking": {"active": False},
    "building": {"active": True, "limit": "minutes", "player_visit_amount": 1, "supporter_visit_amount": 1,
                 "on_exceeded": "automatic", "penalty_interval_seconds": 1},
}


def moment(text):
    return datetime.fromisoformat(text.replace("Z", "+00:00"))


def seconds_between(first, second):
    return (moment(second) - moment(first)).total_seconds()


def key():
    return "audit-" + uuid4().hex


def poll(condition, message, seconds=10, pause=0.2):
    """The first true result of ``condition`` before the deadline."""
    deadline = time.monotonic() + seconds
    while True:
        result = condition()
        if result:
            return result
        assert time.monotonic() < deadline, message
        time.sleep(pause)


def refused(method, path, code, body=None, credentials=ADMIN):
    """A 422 refusal of transport and buildings with exactly this code; returns its first error."""
    headers = {"Authorization": "Basic " + base64.b64encode(":".join(credentials).encode()).decode(),
               "Content-Type": "application/json"}
    if credentials == ADMIN and api.CONTROLLER["epoch"] is not None:
        headers[api.EPOCH_HEADER] = str(api.CONTROLLER["epoch"])
    message = urllib.request.Request(api.BASE + "/api" + path, method=method, headers=headers,
                                     data=None if body is None else json.dumps(body).encode())
    try:
        with urllib.request.urlopen(message, timeout=15) as response:
            raise AssertionError(f"{method} {path} {body} was accepted ({response.status}), expected {code}")
    except urllib.error.HTTPError as error:
        data = error.read().decode(errors="replace")
        assert error.code == 422, f"{method} {path} {body} returned {error.code}, expected 422 {code}: {data[:300]}"
    answer = json.loads(data)
    assert [item["code"] for item in answer["errors"]] == [code] and answer["message"], (path, body, code, answer)
    return answer["errors"][0]


class Transport(Game):
    """The audit's session with what it reads: the operators' transport view, the members' views, new log events and
    new alerts."""

    def __init__(self, fixtures):
        self.settings = {name: dict(rules) for name, rules in RULES.items()}
        self.settings["open_reminder_minutes"] = None  # Only audit_reminders wants it.
        super().__init__(fixtures, "transport", {"transport": self.settings},
                         [("hunter", "hunter", "Hugo"), ("anna", "player", "Anna"), ("ben", "player", "Ben"),
                          ("sue", "supporter", "Sue"), ("spectator", "spectator", "Spectator")])
        self.path = f"/game-sessions/{self.id}/transport"
        self.event_mark = 0
        self.seen_alerts = set()
        self.latitude = {"anna": 47.01, "ben": 47.11, "sue": 47.21}

    # Settings, jokers ---------------------------------------------------------------------------------------

    def configure(self, **types):
        for name, changes in types.items():
            self.settings[name].update(changes)
        api.config(self.id, {"transport": self.settings})

    def refused_settings(self, name, **changes):
        current = api.request("GET", f"/game-sessions/{self.id}")["settings"]
        settings = {**self.settings, name: {**self.settings[name], **changes}}
        return refused("PUT", f"/game-sessions/{self.id}/config", "limitInUse", {
            "expectedRevision": current["revision"], "schemaVersion": api.SCHEMA_VERSION,
            "document": {**current["settings"], "game_settings": {"transport": settings}}})

    def joker_row(self, who, kind):
        rows = api.request("GET", f"/game-sessions/{self.id}/jokers")["transport"]
        return next((row for row in rows if row["memberId"] == self.member_id(who) and row["type"] == kind), None)

    # The operators' view and writes -------------------------------------------------------------------------

    def overview(self):
        return api.request("GET", self.path)

    def entries(self, who, kind=None):
        return [entry for entry in self.overview()["entries"]
                if entry["memberId"] == self.member_id(who) and kind in (None, entry["type"])]

    def violations(self, who, **expected):
        return [item for item in self.overview()["violations"] if item["memberId"] == self.member_id(who)
                and all(item[name] == value for name, value in expected.items())]

    def violation(self, who, **expected):
        found = self.violations(who, **expected)
        assert len(found) == 1, (who, expected, found, self.violations(who))
        return found[0]

    def total(self, who, kind):
        return next(item for item in self.overview()["totals"]
                    if item["memberId"] == self.member_id(who) and item["type"] == kind)

    def upload_row(self, upload_id):
        rows = api.request("GET", f"/game-sessions/{self.id}/snapshot")["state"]["liveUploads"]
        return next(item for item in rows if item["id"] == upload_id)

    def add_body(self, who, kind, entered, left=None, stations=None, client_key=None):
        return {"memberId": self.member_id(who), "type": kind, "enteredAt": entered, "leftAt": left,
                "stations": stations, "clientKey": client_key or key()}

    def penalty(self, violation_id, duration=None):
        return api.request("POST", f"{self.path}/violations/{violation_id}/penalty",
                           {"intervalSeconds": 1, "durationSeconds": duration})

    def ignore(self, violation_id):
        return api.request("POST", f"{self.path}/violations/{violation_id}/ignore", {})

    def refused_decision(self, violation_id, action, code, duration=None):
        body = {"intervalSeconds": 1, "durationSeconds": duration} if action == "penalty" else None
        return refused("POST", f"{self.path}/violations/{violation_id}/{action}", code, body)

    # Members -------------------------------------------------------------------------------------------------

    def own(self, who, expected=200):
        return api.request("GET", "/game-transport", credentials=self.credentials[who], expected=expected)

    def own_person(self, who):
        document = self.own(who)
        assert [item["memberId"] for item in document["members"]] == [self.member_id(who)], document
        return document["members"][0]

    def enter(self, who, kind, stations=None, entered=None, left=None, client_key=None, leave=None):
        body = {"type": kind, "clientKey": client_key or key()}
        for name, value in (("stations", stations), ("enteredAt", entered), ("leftAt", left), ("leave", leave)):
            if value is not None:
                body[name] = value
        return api.request("POST", "/game-transport/entries", body, credentials=self.credentials[who])

    def refused_enter(self, who, code, kind, **fields):
        return refused("POST", "/game-transport/entries", code, {"type": kind, "clientKey": key(), **fields},
                       credentials=self.credentials[who])

    def leave(self, who, entry_id, **fields):
        return api.request("POST", f"/game-transport/entries/{entry_id}/leave", fields,
                           credentials=self.credentials[who])

    def stations(self, who, entry_id, number, shown=False):
        if shown is False:
            shown = next(item for item in self.own_person(who)["entries"] if item["id"] == entry_id)["stations"]
        return api.request("PUT", f"/game-transport/entries/{entry_id}/stations",
                           {"stations": number, "expectedStations": shown}, credentials=self.credentials[who])

    def live(self, who):
        return self.status(who)["status"]["live"]

    def shares(self, viewer="hunter"):
        return self.status(viewer)["status"]["liveShares"]

    def shared(self, who, viewer="hunter"):
        return [item for item in self.shares(viewer) if item["memberId"] == self.member_id(who)]

    def assert_hunter_share(self, who, kind):
        """The hunters see the person with the penalty's type, and no amounts."""
        share = self.shared(who)
        assert len(share) == 1, share
        fields = {name: value for name, value in share[0].items() if value is not None and name != "endsAt"}
        assert set(fields) == {"memberId", "name", "source", "reason", "penaltyType"}, share
        label = "public transport" if kind == "publicTransport" else kind
        assert (fields["source"], fields["penaltyType"], fields["reason"]) == ("penalty", kind,
                                                                              "Penalty: " + label), share
        text = json.dumps(self.status("hunter"))
        assert not any(word in text for word in ("stations", "penaltyUnit", "penaltyScope", "allowed")), text

    def assert_uninvolved(self, viewer, who):
        """Another participant reads nothing about the person's entries or penalty."""
        status = self.status(viewer)["status"]
        assert status["live"] == [], status["live"]
        assert all(item["memberId"] != self.member_id(who) for item in status.get("receiving") or []), status
        assert "penalty" not in json.dumps(status), status
        document = self.own(viewer)
        assert [item["memberId"] for item in document["members"]] == [self.member_id(viewer)], document

    # The hunters' mirror ------------------------------------------------------------------------------------

    def move(self, who):
        """Uploads a new real position of the person's tracker, without waiting until it is stored; returns its
        latitude."""
        self.latitude[who] = round(self.latitude[who] + 0.001, 6)
        api.upload(self.trackers[who]["uniqueId"], self.latitude[who], 8.3)
        return self.latitude[who]

    def mirrored(self, who, since):
        return positions_since(self.mirrors[who]["id"], since)

    def assert_sends(self, who):
        since = datetime.now(timezone.utc) - timedelta(seconds=2)
        latitude = self.move(who)
        poll(lambda: any(item["latitude"] == latitude for item in self.mirrored(who, since)),
             f"{who}'s position {latitude} did not reach the hunters' mirror", seconds=15)

    def assert_silent(self, who):
        since = datetime.now(timezone.utc) - timedelta(seconds=2)
        self.latitude[who] = round(self.latitude[who] + 0.001, 6)
        latitude = self.latitude[who]
        report_fix(self.trackers[who], latitude, 8.3)
        time.sleep(2.5)
        received = self.mirrored(who, since)
        assert all(item["latitude"] != latitude for item in received), (who, latitude, received)

    # Log events and alerts ----------------------------------------------------------------------------------

    def events(self):
        """The server's events since the last call."""
        result = []
        while True:
            items = api.request("GET", f"/game-sessions/{self.id}/logs?events=true&after={self.event_mark}")["items"]
            if not items:
                return result
            result += items
            self.event_mark = items[-1]["id"]

    def alerts(self):
        """The alerts archived since the last call: (type, recipient, text without its time), sorted."""
        names = {member["id"]: name for name, member in self.members.items()}
        result = []
        for item in api.page(self.id, limit=500)["items"]:
            if item["id"] not in self.seen_alerts:
                self.seen_alerts.add(item["id"])
                text = re.sub(r"^\[\d\d:\d\d:\d\d\] ", "", item["message"])
                assert text != item["message"], item
                source = names[item["sourceMemberId"]]
                if item["type"].startswith("transport"):
                    assert item["recipientMemberId"] == item["sourceMemberId"], item
                else:
                    assert f"from {source.capitalize()}" in text, item
                result.append((item["type"], names[item["recipientMemberId"]], text))
        return sorted(result)

    def expect_alerts(self, *expected):
        """Exactly these alerts were archived since the last call, so a repeated or later one fails the next call;
        waits for those of a live ping's first delivery."""
        collected = []

        def enough():
            collected.extend(self.alerts())
            return len(collected) >= len(expected)
        if expected:
            try:
                poll(enough, "")
            except AssertionError:
                pass
        collected = sorted(collected + self.alerts())
        assert collected == sorted(expected), f"alerts {collected}, expected {sorted(expected)}"


def of_type(events, category, kind):
    return [item["data"] for item in events if item["category"] == category and item["data"]["type"] == kind]


def received(name, label):
    return [("livePingReceived", viewer, f"Live ping from {name}: Penalty: {label}.")
            for viewer in ("hunter", "spectator")]


def ping_ended(name):
    return [("livePingEnded", viewer, f"The penalty live ping from {name} has ended.")
            for viewer in ("hunter", "spectator")]


def started(who, text):
    return ("transportPenaltyStarted", who, text)


def ended(who):
    return ("transportPenaltyEnded", who, f"The live ping to {HUNTERS} has ended.")


def audit_start(game):
    assert api.request("GET", "/game-sessions/capabilities") == {"apiVersion": API_VERSION}
    api.execute(game.id)
    api.sql("UPDATE tc_game_run_periods SET startedat = DATE_SUB(startedat, INTERVAL 1 HOUR)"
            f" WHERE gamesessionid = {int(game.id)};")
    latest = {who: game.move(who) for who in ("anna", "ben", "sue")}
    for who, latitude in latest.items():
        poll(lambda: [item["latitude"] for item in api.request(
            "GET", f"/positions?deviceId={game.trackers[who]['id']}")][-1:] == [latitude],
            f"{who}'s first position was not stored", seconds=15)
    document = game.own("anna")
    assert document["running"] is True and document["role"] == "player", document
    assert [(item["type"], item["unit"], item["onExceeded"]) for item in document["types"]] == [
        ("publicTransport", "stations", "automatic"), ("taxi", "rides", "operator"),
        ("building", "minutes", "automatic")], document
    assert document["members"][0]["entries"] == [] and game.overview()["entries"] == []
    game.own("hunter", expected=403)
    api.request("POST", "/game-transport/entries", {"type": "taxi", "clientKey": key()},
                credentials=game.credentials["hunter"], expected=403)
    api.request("POST", "/game-transport/entries", {"type": "taxi", "clientKey": key()},
                credentials=game.credentials["spectator"], expected=403)
    api.request("GET", game.path, credentials=game.credentials["anna"], expected=403)


def audit_example(game):
    """The example of the concept (section 1), with Change line, a late entry and the basic refusals."""
    sockets = {who: game.fixtures.socket(game.credentials[who]) for who in ("anna", "ben", "hunter", "spectator")}
    for socket in sockets.values():
        api.drain(socket)

    # 4 of 6 stations: a ride of ten minutes, half an hour ago (late taps).
    client_key = key()
    before_ride, after_ride = api.iso(minutes=-30), api.iso(minutes=-20)
    document = game.enter("anna", "publicTransport", stations=4, entered=before_ride, client_key=client_key)
    first = document["entryId"]
    told = {who: "game-transport" in api.invalidations(socket, 1.0) for who, socket in sockets.items()}
    assert told == {"anna": True, "ben": False, "hunter": False, "spectator": True}, told
    assert game.enter("anna", "publicTransport", stations=4, entered=before_ride,
                      client_key=client_key)["entryId"] == first
    assert len(game.entries("anna")) == 1, "the same clientKey twice gives one entry"
    game.leave("anna", first, leftAt=after_ride)
    assert game.enter("anna", "publicTransport", stations=4, client_key=client_key)["entryId"] == first
    person = game.own_person("anna")
    total = next(item for item in person["totals"] if item["type"] == "publicTransport")
    assert (total["used"], total["allowed"], total["left"], total["over"]) == (4, 6, 2, False), total
    entry = person["entries"][0]
    assert len(person["entries"]) == 1 and entry["countedSeconds"] == 600 and entry["stations"] == 4, person
    assert entry["createdBy"] == "member" and entry["leftAt"] and entry["overFrom"] is None, entry
    events = game.events()
    assert of_type(events, "transport", "entered")[0]["late"] is True, events
    assert of_type(events, "transport", "left")[0]["late"] is True, events
    assert len(of_type(events, "transport", "entered")) == 1, events
    seen = {item["memberId"]: item for item in game.own("spectator")["members"]}
    assert set(seen) == {game.member_id(who) for who in ("anna", "ben", "sue")}, seen
    assert [item["id"] for item in seen[game.member_id("anna")]["entries"]] == [first], seen
    assert game.own_person("ben")["entries"] == []

    # Refusals of the times and types.
    game.refused_enter("anna", "future", "publicTransport", enteredAt=api.iso(minutes=5))
    game.refused_enter("anna", "notRunning", "publicTransport", enteredAt=api.iso(hours=-3),
                       leftAt=api.iso(hours=-2))
    game.refused_enter("anna", "order", "publicTransport", enteredAt=api.iso(minutes=-5),
                       leftAt=api.iso(minutes=-6))
    error = game.refused_enter("anna", "overlap", "publicTransport", enteredAt=api.iso(minutes=-25),
                               leftAt=api.iso(minutes=-22))
    assert error["entry"]["id"] == first, error
    game.refused_enter("anna", "inactive", "hitchhiking")
    api.request("POST", "/game-transport/entries/{}/leave".format(first), {},
                credentials=game.credentials["ben"], expected=404)
    assert len(game.entries("anna")) == 1
    game.expect_alerts()

    # A joker of 3 stations counts at once.
    row = game.change("anna", "publicTransport", 3)
    assert row == game.joker_row("anna", "publicTransport"), row
    assert (row["unit"], row["limit"], row["granted"], row["allowed"], row["used"], row["left"], row["available"],
            row["grantable"]) == ("stations", 6, 3, 9, 4, 5, 3, True), row
    total = game.total("anna", "publicTransport")
    assert (total["jokers"], total["allowed"], total["used"], total["left"]) == (3, 9, 4, 5), total
    assert all(item["type"] != "publicTransport" for item in game.own_jokers("anna")["inventories"])
    game.expect_alerts(("transportJokerGranted", "anna", "You have 3 more stations. 4 of 9 used."))
    granted = of_type(game.events(), "joker", "granted")[0]
    assert (granted["joker"], granted["quantity"], granted["unit"]) == ("publicTransport", 3, "stations"), granted

    # Exactly at the limit nothing happens; more stations during the ride exceed it, and the live ping starts.
    second = game.enter("anna", "publicTransport", stations=5)["entryId"]
    assert game.total("anna", "publicTransport")["used"] == 9
    assert game.violations("anna") == [] and game.shared("anna") == [] and game.live("anna") == []
    error = game.refused_enter("anna", "openEntry", "taxi")
    assert error["entry"]["id"] == second, error
    game.events()
    for socket in sockets.values():
        api.drain(socket)
    game.stations("anna", second, 6)
    told = {who: set(api.invalidations(socket, 1.0)) for who, socket in sockets.items()}
    assert {"game-transport", "game-status"} <= told["anna"] & told["spectator"], told
    assert "game-status" in told["hunter"] and "game-transport" not in told["hunter"] | told["ben"], told
    violation = game.violation("anna")
    assert (violation["type"], violation["scope"], violation["unit"], violation["used"], violation["allowed"],
            violation["cause"], violation["decision"], violation["state"], violation["entryId"]) == (
        "publicTransport", "game", "stations", 10, 9, "stations", "automatic", "penalized", second), violation
    upload = violation["liveUploadId"]
    row = game.upload_row(upload)
    assert row["purpose"] == "penalty" and row["state"] == "active" and row.get("deadline") is None, row
    assert abs(seconds_between(violation["occurredAt"], row["startedAt"])) < 1, (violation, row)
    ride = game.entries("anna")[-1]
    assert ride["overFrom"] == ride["enteredAt"], ride
    for reader in ("anna", "spectator"):
        document = game.own(reader)
        person = next(item for item in document["members"] if item["memberId"] == game.member_id("anna"))
        total = next(item for item in person["totals"] if item["type"] == "publicTransport")
        assert (total["used"], total["allowed"], total["over"]) == (10, 9, True), (reader, total)
        assert [item["id"] for item in person["entries"]] == [first, second], (reader, person)
        assert person["entries"][-1]["overFrom"] == ride["enteredAt"], (reader, person)
    events = game.events()
    exceeded = of_type(events, "transport", "exceeded")
    assert len(exceeded) == 1 and exceeded[0]["violation"]["id"] == violation["id"], events
    assert exceeded[0]["entry"]["id"] == second and exceeded[0]["entry"]["overFrom"] == ride["enteredAt"], exceeded
    assert exceeded[0]["memberLabel"] == "Anna" and exceeded[0]["entryType"] == "publicTransport", exceeded
    live = of_type(events, "live", "started")
    assert [(item["purpose"], item["penaltyType"], item["reason"], item["liveUploadId"]) for item in live] == [
        ("penalty", "publicTransport", "Penalty: public transport", upload)], live
    mine = game.live("anna")
    assert len(mine) == 1 and mine[0]["audiences"] == ["hunters"] and mine[0].get("endsAt") is None, mine
    assert (mine[0]["source"], mine[0]["penaltyType"], mine[0]["penaltyUnit"], mine[0]["penaltyScope"],
            mine[0]["reason"]) == ("penalty", "publicTransport", "stations", "game",
                                   "Penalty: public transport"), mine
    game.assert_hunter_share("anna", "publicTransport")
    game.assert_uninvolved("ben", "anna")
    watched = game.shared("anna", "spectator")
    assert len(watched) == 1 and watched[0]["audiences"] == ["hunters"], watched
    assert watched[0]["penaltyType"] == "publicTransport", watched
    game.assert_sends("anna")
    game.expect_alerts(*received("Anna", "public transport"), started(
        "anna", f"Public transport: 10 of 9 stations. A live ping to {HUNTERS} started. It ends when you leave."))
    own_types = [item["type"] for item in api.page(game.id, game.credentials["anna"], limit=500)["items"]]
    assert own_types.count("transportPenaltyStarted") == 1, own_types
    assert not any(item["type"].startswith("transport")
                   for item in api.page(game.id, game.credentials["ben"], limit=500)["items"])

    # Change line: the new ride is above the limit too, so the same live ping continues, without notices.
    document = game.enter("anna", "publicTransport", stations=1, leave={"entryId": second})
    third = document["entryId"]
    rides = {item["id"]: item for item in game.entries("anna")}
    assert rides[second]["leftAt"] == rides[third]["enteredAt"] and rides[third]["leftAt"] is None, rides
    assert game.total("anna", "publicTransport")["used"] == 11
    assert {item["liveUploadId"] for item in game.violations("anna")} == {upload}
    assert {item["state"] for item in game.violations("anna")} == {"penalized"}
    assert game.upload_row(upload)["state"] == "active"
    events = game.events()
    assert of_type(events, "transport", "entered")[0]["changedLine"] is True, events
    assert not of_type(events, "live", "ended") and not of_type(events, "live", "started"), events
    assert len(game.live("anna")) == 1
    game.expect_alerts()

    # More jokers bring her within the limit; the live ping does not end.
    game.change("anna", "publicTransport", 2)
    violations = game.violations("anna")
    assert violations and all(item["clearedAt"] and item["state"] == "penalized" for item in violations), violations
    total = game.total("anna", "publicTransport")
    assert (total["used"], total["allowed"], total["over"]) == (11, 11, False), total
    events = game.events()
    within = of_type(events, "transport", "withinLimit")
    assert within and {item["cause"] for item in within} == {"joker"}, events
    assert not of_type(events, "live", "ended"), events
    assert game.upload_row(upload)["state"] == "active" and len(game.live("anna")) == 1
    game.assert_hunter_share("anna", "publicTransport")
    game.expect_alerts(("transportJokerGranted", "anna", "You have 2 more stations. 11 of 11 used."))
    assert game.joker_row("anna", "publicTransport")["available"] == 0
    api.request("POST", f"/game-sessions/{game.id}/jokers/change", {
        "memberId": game.member_id("anna"), "type": "publicTransport", "quantity": -1}, expected=409)
    game.refused_settings("publicTransport", limit="rides")

    # Leaving ends it.
    game.leave("anna", third)
    row = game.upload_row(upload)
    assert row["state"] == "ended" and row["endReason"] == "left", row
    finished = of_type(game.events(), "live", "ended")
    assert [(item["endReason"], item["penaltyType"]) for item in finished] == [("left", "publicTransport")], finished
    assert game.live("anna") == [] and game.shared("anna") == [] and game.shared("anna", "spectator") == []
    game.expect_alerts(*ping_ended("Anna"), ended("anna"))
    game.assert_silent("anna")

    # A later correction of the first ride exceeds the limit again: the operator decides.
    game.stations("anna", first, 6)
    # The same tap again, after a lost answer, changes nothing; one that builds on an older number is refused.
    game.stations("anna", first, 6, shown=4)
    error = refused("PUT", f"/game-transport/entries/{first}/stations", "changed",
                    {"stations": 9, "expectedStations": 4}, credentials=game.credentials["anna"])
    assert error["entry"]["stations"] == 6, error
    violation = game.violation("anna", state="waiting")
    assert (violation["cause"], violation["decision"], violation["used"], violation["allowed"],
            violation["entryId"], violation["liveUploadId"]) == (
        "correction", "operator", 13, 11, first, None), violation
    detail = violation["changeDetail"]
    assert (detail["before"]["stations"], detail["after"]["stations"], detail["by"]) == (4, 6, "Anna"), detail
    events = game.events()
    changed = of_type(events, "transport", "changed")[0]
    assert (changed["before"]["stations"], changed["entry"]["stations"], changed["by"], changed["lowered"]) == (
        4, 6, "Anna", False), changed
    assert of_type(events, "transport", "exceeded")[0]["violation"]["state"] == "waiting", events
    assert not of_type(events, "live", "started"), events
    assert game.live("anna") == [] and game.shared("anna") == []
    game.expect_alerts()
    answer = game.ignore(violation["id"])
    assert next(item for item in answer["violations"] if item["id"] == violation["id"])["state"] == "ignored"
    decided = of_type(game.events(), "transport", "decided")[0]
    assert decided["violation"]["state"] == "ignored" and decided["by"] == decided["violation"]["decidedBy"], decided
    game.refused_decision(violation["id"], "penalty", "decided")
    game.refused_decision(violation["id"], "ignore", "decided")

    # An operator reopens the last ride, above the limit: the amounts are the same, and they decide again.
    ride = next(item for item in game.entries("anna") if item["id"] == third)
    api.request("PUT", f"{game.path}/entries/{third}", {
        "expectedRevision": ride["revision"], "type": ride["type"], "enteredAt": ride["enteredAt"], "leftAt": None,
        "stations": ride["stations"]})
    violation = game.violation("anna", state="waiting")
    assert (violation["cause"], violation["decision"], violation["used"], violation["allowed"],
            violation["entryId"]) == ("operator", "operator", 13, 11, third), violation
    assert game.live("anna") == [] and game.shared("anna") == []
    game.ignore(violation["id"])
    game.leave("anna", third)
    game.expect_alerts()


def audit_operator_decisions(game):
    """Taxi rides wait for an operator: a penalty with a duration and one until the person leaves. Returns the ID of
    a violation that stays waiting."""
    first = game.enter("ben", "taxi")["entryId"]
    game.leave("ben", first)
    second = game.enter("ben", "taxi")["entryId"]
    violation = game.violation("ben", state="waiting")
    assert (violation["cause"], violation["decision"], violation["used"], violation["allowed"],
            violation["unit"], violation["liveUploadId"]) == ("enter", "operator", 2, 1, "rides", None), violation
    assert game.live("ben") == [] and game.shared("ben") == []
    game.expect_alerts()
    game.events()
    game.penalty(violation["id"], duration=10)
    violation = game.violation("ben", id=violation["id"])
    assert violation["state"] == "penalized" and violation["decidedBy"] and violation["decidedAt"], violation
    upload = violation["liveUploadId"]
    row = game.upload_row(upload)
    assert row["purpose"] == "penalty" and abs(seconds_between(row["startedAt"], row["deadline"]) - 10) < 1, row
    events = game.events()
    assert of_type(events, "transport", "decided")[0]["violation"]["state"] == "penalized", events
    assert of_type(events, "live", "started")[0]["penaltyType"] == "taxi", events
    assert game.live("ben")[0]["endsAt"] and game.live("ben")[0]["penaltyType"] == "taxi", game.live("ben")
    game.assert_hunter_share("ben", "taxi")
    game.refused_decision(violation["id"], "penalty", "decided")
    game.refused_decision(violation["id"], "ignore", "decided")
    # A penalty with a duration runs on after the person left, until its deadline.
    game.leave("ben", second)
    assert game.upload_row(upload)["state"] == "active"
    game.assert_sends("ben")
    ends = moment(row["deadline"]).strftime("%H:%M")
    game.expect_alerts(*received("Ben", "taxi"), started(
        "ben", f"Taxi: 2 of 1 ride. A live ping to {HUNTERS} started. It ends at {ends}."))
    poll(lambda: game.upload_row(upload)["state"] == "ended", "The penalty did not end at its deadline", seconds=15)
    assert game.upload_row(upload)["endReason"] == "deadline", game.upload_row(upload)
    game.expect_alerts(*ping_ended("Ben"), ended("ben"))

    third = game.enter("ben", "taxi")["entryId"]
    violation = game.violation("ben", state="waiting")
    game.penalty(violation["id"])
    upload = game.violation("ben", id=violation["id"])["liveUploadId"]
    assert game.upload_row(upload).get("deadline") is None
    assert len(game.live("ben")) == 1 and game.live("ben")[0].get("endsAt") is None, game.live("ben")
    game.expect_alerts(*received("Ben", "taxi"), started(
        "ben", f"Taxi: 3 of 1 ride. A live ping to {HUNTERS} started. It ends when you leave."))
    game.leave("ben", third)
    assert game.upload_row(upload)["endReason"] == "left", game.upload_row(upload)
    game.expect_alerts(*ping_ended("Ben"), ended("ben"))

    fourth = game.enter("ben", "taxi")["entryId"]
    game.leave("ben", fourth)
    violation = game.violation("ben", state="waiting")
    error = game.refused_decision(violation["id"], "penalty", "changed")
    assert error["entry"]["id"] == fourth, error
    return violation["id"]


def audit_building_and_breaks(game):
    """The time in a building is up during a break: the live ping starts by itself and the break does not hide the
    person, until break_protects is on. Returns the open visit and its violation."""
    reservation = api.request("POST", f"/game-sessions/{game.id}/jokers/breaks", {
        "memberId": game.member_id("sue"), "durationSeconds": 120, "overAllocate": True})
    assert reservation
    poll(lambda: game.status("sue")["status"]["break"]["active"], "The break did not start")
    break_id = next(item["id"] for item in api.request("GET", f"/game-sessions/{game.id}/snapshot")["state"]["breaks"]
                    if item["memberId"] == game.member_id("sue") and item["state"] == "active")
    game.events()
    game.alerts()

    document = game.enter("sue", "building", entered=api.iso(seconds=-55))
    visit = document["entryId"]
    entry = next(item for item in document["members"][0]["entries"] if item["id"] == visit)
    due = entry["timeLimitAt"]
    assert due and abs(seconds_between(entry["enteredAt"], due) - 60) < 0.01 and entry["overFrom"] is None, entry
    assert game.violations("sue") == [] and game.live("sue") == [], "nothing before the time is up"
    violations = poll(lambda: game.violations("sue"), "No violation when the time was up", seconds=12)
    violation = violations[0]
    assert len(violations) == 1 and (violation["cause"], violation["scope"], violation["unit"], violation["allowed"],
                                     violation["decision"], violation["state"], violation["entryId"]) == (
        "time", "visit", "minutes", 60, "automatic", "penalized", visit), violations
    assert violation["used"] >= 60 and violation["changeDetail"] is None, violation
    assert abs(seconds_between(due, violation["occurredAt"])) < 0.01, (due, violation)
    upload = violation["liveUploadId"]
    delay = seconds_between(due, game.upload_row(upload)["startedAt"])
    assert 0 <= delay <= 2.5, f"the live ping started {delay} s after the time was up"
    events = game.events()
    exceeded = of_type(events, "transport", "exceeded")[0]
    assert exceeded["entry"]["id"] == visit and abs(seconds_between(due, exceeded["entry"]["overFrom"])) < 0.01, \
        exceeded
    assert of_type(events, "live", "started")[0]["penaltyType"] == "building", events

    # break_protects is off: hunters keep receiving during the break.
    game.assert_sends("sue")
    assert game.status("sue")["status"]["break"]["active"]
    mine = game.live("sue")
    assert len(mine) == 1 and (mine[0]["penaltyType"], mine[0]["penaltyUnit"], mine[0]["penaltyScope"]) == (
        "building", "minutes", "visit"), mine
    game.assert_hunter_share("sue", "building")
    game.expect_alerts(*received("Sue", "building"), started(
        "sue", f"Building: 2 of 1 min per visit. A live ping to {HUNTERS} started. It ends when you leave."
        " Your break does not hide you from it."))
    game.assert_uninvolved("ben", "sue")

    # break_protects on: the running penalty is withheld at once, and comes back after the break.
    game.configure(building={"break_protects": True})
    assert game.upload_row(upload)["state"] == "active"
    game.assert_silent("sue")
    assert game.live("sue") == [] and game.shared("sue") == [] and game.shared("sue", "spectator") == []
    assert game.upload_row(upload)["state"] == "active" and len(game.violations("sue")) == 1
    game.expect_alerts()
    api.request("POST", f"/game-sessions/{game.id}/jokers/breaks/{break_id}/stop", {})
    game.assert_sends("sue")
    assert len(game.live("sue")) == 1
    game.assert_hunter_share("sue", "building")
    game.expect_alerts(*received("Sue", "building"))
    return visit, violation["id"]


def audit_stop_and_start(game, visit, violation_id, waiting_id):
    """A game stop ends the penalty, and the start gives it again while the person is still inside."""
    upload = game.violation("sue", id=violation_id)["liveUploadId"]
    ride = game.enter("anna", "taxi")["entryId"]
    game.events()
    api.stop_game(game.id)
    row = game.upload_row(upload)
    assert row["state"] == "ended" and row["endReason"] == "gameStopped", row
    game.expect_alerts(*ping_ended("Sue"), ended("sue"))
    assert of_type(game.events(), "live", "ended")[0]["penaltyType"] == "building"
    document = game.own("sue")
    assert document["running"] is False, document
    counted = next(item for item in document["members"][0]["entries"] if item["id"] == visit)
    assert counted["leftAt"] is None, counted
    time.sleep(2)
    later = next(item for item in game.entries("sue") if item["id"] == visit)
    assert later["countedSeconds"] == counted["countedSeconds"], (counted, later)
    game.refused_decision(waiting_id, "penalty", "gameStopped", duration=5)
    game.leave("anna", ride)
    assert next(item for item in game.entries("anna") if item["id"] == ride)["leftAt"]
    assert game.violations("anna", type="taxi") == []
    game.refused_enter("anna", "notRunning", "publicTransport")
    assert game.violation("ben", id=waiting_id)["state"] == "waiting"

    api.execute(game.id)
    violation = poll(lambda: next((item for item in game.violations("sue") if item["id"] == violation_id
                                   and item["liveUploadId"] != upload), None),
                     "The penalty did not start again")
    assert len(game.violations("sue")) == 1 and violation["state"] == "penalized", violation
    again = violation["liveUploadId"]
    assert game.upload_row(again)["state"] == "active"
    game.assert_sends("sue")
    assert len(game.live("sue")) == 1
    game.assert_hunter_share("sue", "building")
    game.expect_alerts(*received("Sue", "building"), started(
        "sue", f"Building: 2 of 1 min per visit. A live ping to {HUNTERS} started. It ends when you leave."))
    game.leave("sue", visit)
    assert game.upload_row(again)["endReason"] == "left"
    game.expect_alerts(*ping_ended("Sue"), ended("sue"))


def audit_catch(game, waiting_id):
    """A catch closes the open entry, withdraws the waiting decision and ends the penalty."""
    ride = game.enter("ben", "taxi")["entryId"]
    violation = game.violation("ben", state="waiting")
    assert violation["id"] == waiting_id and violation["entryId"] == ride, violation
    game.penalty(violation["id"])
    upload = game.violation("ben", id=waiting_id)["liveUploadId"]
    game.expect_alerts(*received("Ben", "taxi"), started(
        "ben", f"Taxi: 5 of 1 ride. A live ping to {HUNTERS} started. It ends when you leave."))
    game.events()
    added = api.request("POST", game.path + "/entries", game.add_body(
        "ben", "publicTransport", api.iso(minutes=-50), api.iso(minutes=-45), stations=7))["entryId"]
    waiting = game.violation("ben", state="waiting")
    assert (waiting["type"], waiting["cause"], waiting["decision"], waiting["entryId"], waiting["used"],
            waiting["allowed"]) == ("publicTransport", "operator", "operator", added, 7, 6), waiting
    events = game.events()
    assert of_type(events, "transport", "added")[0]["by"], events
    assert of_type(events, "transport", "exceeded")[0]["violation"]["id"] == waiting["id"], events

    game.effects(operations=[{"type": "catch", "memberId": game.member_id("ben")}])
    entry = next(item for item in game.entries("ben") if item["id"] == ride)
    assert entry["leftAt"], entry
    assert game.violation("ben", id=waiting["id"])["state"] == "withdrawn"
    assert game.violations("ben", state="waiting") == []
    row = game.upload_row(upload)
    assert row["state"] == "ended" and row["endReason"] == "caught", row
    events = game.events()
    assert [item["entry"]["id"] for item in of_type(events, "transport", "left")] == [ride], events
    assert not of_type(events, "transport", "exceeded"), events
    assert game.shared("ben") == [] and game.live("ben") == []
    game.expect_alerts(*ping_ended("Ben"), ended("ben"))
    game.refused_enter("ben", "caught", "taxi")
    refused("POST", game.path + "/entries", "caught", game.add_body("ben", "taxi", api.iso()))
    game.refused_decision(waiting["id"], "penalty", "decided")
    game.effects(operations=[{"type": "release", "memberId": game.member_id("ben")}])


def audit_operator_entries(game):
    """An operator adds, corrects and deletes entries, with previews; a saved tap of a finished visit arrives late."""
    path = game.path + "/entries"
    preview = game.path + "/preview"
    start, end = api.iso(minutes=-40), api.iso(minutes=-35)
    values = {"memberId": game.member_id("sue"), "type": "publicTransport", "enteredAt": start, "leftAt": end}
    before = game.overview()
    for stations, asks in ((7, True), (2, False)):
        answer = api.request("POST", preview, {**values, "stations": stations})
        total = next(item for item in answer["totals"] if item["type"] == "publicTransport")
        assert answer["asks"] is asks and total["used"] == stations and total["over"] is asks, answer
    after = game.overview()
    assert (after["entries"], after["violations"]) == (before["entries"], before["violations"]), after
    game.events()

    body = game.add_body("sue", "publicTransport", start, end, stations=2)
    answer = api.request("POST", path, body)
    entry_id = answer["entryId"]
    entry = next(item for item in answer["entries"] if item["id"] == entry_id)
    assert (entry["createdBy"], entry["revision"], entry["stations"]) == ("operator", 1, 2), entry
    assert api.request("POST", path, body)["entryId"] == entry_id
    assert len(game.entries("sue", "publicTransport")) == 1
    events = game.events()
    assert len(of_type(events, "transport", "added")) == 1 and of_type(events, "transport", "added")[0]["by"], events
    refused("POST", path, "overlap", game.add_body("sue", "taxi", start, end))
    refused("POST", path, "order", game.add_body("sue", "taxi", end, start))
    refused("POST", path, "future", game.add_body("sue", "taxi", api.iso(minutes=5)))
    refused("POST", path, "notRunning", game.add_body("sue", "taxi", api.iso(hours=-3), api.iso(hours=-2)))
    refused("POST", path, "inactive", game.add_body("sue", "hitchhiking", api.iso(minutes=-10),
                                                    api.iso(minutes=-9)))

    edit = {"expectedRevision": 1, "type": "publicTransport", "enteredAt": start, "leftAt": end, "stations": 8}
    answer = api.request("PUT", f"{path}/{entry_id}", edit)
    entry = next(item for item in answer["entries"] if item["id"] == entry_id)
    assert (entry["revision"], entry["stations"]) == (2, 8) and entry["changedBy"], entry
    violation = game.violation("sue", type="publicTransport", state="waiting")
    assert (violation["cause"], violation["used"], violation["allowed"]) == ("operator", 8, 6), violation
    events = game.events()
    changed = of_type(events, "transport", "changed")[0]
    assert changed["by"] and (changed["before"]["stations"], changed["entry"]["stations"]) == (2, 8), changed
    # The same correction sent again answers the current state; another one of the old revision is refused.
    assert next(item for item in api.request("PUT", f"{path}/{entry_id}", edit)["entries"]
                if item["id"] == entry_id)["revision"] == 2
    error = refused("PUT", f"{path}/{entry_id}", "changed", {**edit, "stations": 3})
    assert (error["entry"]["id"], error["entry"]["revision"], error["entry"]["stations"]) == (entry_id, 2, 8), error
    error = refused("DELETE", f"{path}/{entry_id}?expectedRevision=1", "changed")
    assert error["entry"]["revision"] == 2, error
    answer = api.request("POST", preview, {"entryId": entry_id, "memberId": game.member_id("sue"), "delete": True})
    assert answer["asks"] is False and next(item for item in answer["totals"]
                                            if item["type"] == "publicTransport")["used"] == 0, answer
    assert game.events() == []
    answer = api.request("DELETE", f"{path}/{entry_id}?expectedRevision=2")
    assert all(item["id"] != entry_id for item in answer["entries"]), answer
    gone = game.violation("sue", id=violation["id"])
    assert gone["state"] == "withdrawn" and gone["entryId"] is None and gone["clearedAt"], gone
    events = game.events()
    assert of_type(events, "transport", "deleted")[0]["by"], events
    assert of_type(events, "transport", "withinLimit")[0]["cause"] == "operator", events

    # A saved tap of a visit that is over arrives: late, and an operator decides.
    visit = game.enter("sue", "building", entered=api.iso(minutes=-55), left=api.iso(minutes=-53))["entryId"]
    violation = game.violation("sue", type="building", state="waiting")
    assert (violation["cause"], violation["decision"], violation["scope"], violation["used"], violation["allowed"],
            violation["entryId"], violation["liveUploadId"]) == (
        "late", "operator", "visit", 120, 60, visit, None), violation
    events = game.events()
    assert of_type(events, "transport", "entered")[0]["late"] is True, events
    assert of_type(events, "transport", "left")[0]["late"] is True, events
    assert game.live("sue") == [] and game.shared("sue") == []
    game.expect_alerts()

    # No joker without a limit per game: a type that is off, and buildings limited per visit only.
    for kind in ("hitchhiking", "building"):
        refused("POST", f"/game-sessions/{game.id}/jokers/change", "noLimit",
                {"memberId": game.member_id("sue"), "type": kind, "quantity": 1, "reason": "audit"})
    snapshot = api.request("GET", f"/game-sessions/{game.id}/snapshot")["transport"]
    overview = game.overview()
    assert [item["id"] for item in snapshot["entries"]] == [item["id"] for item in overview["entries"]], snapshot
    assert snapshot["violations"] == overview["violations"] and "entryId" not in snapshot, snapshot


def audit_slow_tap(game):
    """A tap for now that was on its way for long keeps its time; one for another account is refused."""
    game.refused_enter("sue", "otherMember", "taxi", memberId=game.member_id("anna"))
    remove_entries(game, "sue")  # They would overlap.
    tapped = api.iso(seconds=-30)
    ride = api.request("POST", "/game-transport/entries", {
        "type": "taxi", "clientKey": key(), "tappedAt": tapped, "memberId": game.member_id("sue")},
        credentials=game.credentials["sue"])["entryId"]
    left = api.iso(seconds=-20)
    game.leave("sue", ride, tappedAt=left)
    [entry] = game.own_person("sue")["entries"]
    assert (moment(entry["enteredAt"]), moment(entry["leftAt"])) == (moment(tapped), moment(left)), entry
    remove_entries(game, "sue")
    game.expect_alerts()


def remove_entries(game, who):
    for entry in game.entries(who):
        api.request("DELETE", f"{game.path}/entries/{entry['id']}?expectedRevision={entry['revision']}")
    game.events()


def audit_reminders(game):
    """The server reminds Sue, once each: of the stations of a ride she left, and of a visit that is open for a while and
    almost over."""
    game.settings["open_reminder_minutes"] = 1
    game.configure(building={"supporter_visit_amount": 3})
    ride = game.enter("sue", "publicTransport", entered=api.iso(minutes=-20), left=api.iso(minutes=-19))["entryId"]
    visit = game.enter("sue", "building", entered=api.iso(seconds=-65))["entryId"]
    alerts = []

    def reminded():
        alerts.extend(game.alerts())
        return len(alerts) >= 3
    poll(reminded, "Sue was not reminded")
    time.sleep(2)
    game.expect_alerts()
    assert [(kind, who, re.sub(r"\d\d:\d\d", "HH:MM", text)) for kind, who, text in sorted(alerts)] == [
        ("transportReminder", "sue", "Building: 2 minutes left."),
        ("transportReminder", "sue", "Please enter the number of stations of your ride at HH:MM."),
        ("transportReminder", "sue", "You have been in a building since HH:MM. Did you forget to leave?")], alerts
    events = sorted((data["kind"], data["entry"]["id"], data.get("first"))
                    for data in of_type(game.events(), "transport", "reminded"))
    assert events == [("openLong", visit, True), ("stationsMissing", ride, None), ("timeAlmostUp", visit, None)], events
    game.stations("sue", ride, 2)
    game.leave("sue", visit)


def audit_reset(game):
    """A reset deletes entries and violations; granted jokers stay and count as unused."""
    api.stop_game(game.id)
    assert game.overview()["entries"] and game.overview()["violations"] and game.overview()["runPeriods"]
    api.request("POST", f"/game-sessions/{game.id}/reset", {"resetId": str(uuid4())})
    overview = game.overview()
    assert (overview["entries"], overview["violations"], overview["runPeriods"]) == ([], [], []), overview
    assert all(item["used"] == 0 and item["countedSeconds"] == 0 for item in overview["totals"]), overview
    person = game.own_person("anna")
    total = next(item for item in person["totals"] if item["type"] == "publicTransport")
    assert person["entries"] == [] and (total["jokers"], total["allowed"], total["used"]) == (5, 11, 0), person
    row = game.joker_row("anna", "publicTransport")
    assert (row["granted"], row["used"], row["allowed"], row["available"]) == (5, 0, 11, 5), row
    # The jokers alone keep the limit type in use.
    game.refused_settings("publicTransport", limit="rides")
    game.change("anna", "publicTransport", -5)
    game.configure(publicTransport={"limit": "rides"})


def main():
    api.wait_for_server()
    admin_id = api.create_admin()
    fixtures = api.Fixtures()
    begun = time.monotonic()
    try:
        api.acquire_controller()
        game = Transport(fixtures)
        audit_start(game)
        audit_example(game)
        waiting_id = audit_operator_decisions(game)
        visit, violation_id = audit_building_and_breaks(game)
        audit_stop_and_start(game, visit, violation_id, waiting_id)
        audit_catch(game, waiting_id)
        audit_operator_entries(game)
        audit_slow_tap(game)
        audit_reminders(game)
        audit_reset(game)
        print(f"MySQL/HTTP transport audit passed in {time.monotonic() - begun:.0f} s: API version {API_VERSION}, "
              "the concept's example (joker, automatic penalty, Change line, leaving, correction), operator "
              "decisions, time up in a building, breaks with and without protection, game stop and start, catch, "
              "operator entries with preview and revisions, late, slow and repeated taps, refusals, reminders, reset, "
              "what each role reads, log events and the server's alerts.")
    finally:
        fixtures.remove()
        api.delete_game_sessions()
        api.release_controller()
        api.delete_admin(admin_id)


if __name__ == "__main__":
    main()
