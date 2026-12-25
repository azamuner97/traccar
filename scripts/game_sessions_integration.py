"""Local MySQL/HTTP audit of game data model 2 (game-session API version 22) with isolated fixtures.

Creates a temporary administrator and temporary members' accounts, exercises the game-session, controller, member,
request, joker, timetable and status endpoints directly and, with ``--tool-source``, through Traccar Tool's model-2
services, and removes every fixture afterwards. Requires the full Docker profile with
``TRACCAR_GAME_SESSIONS_CREDENTIAL_KEY`` set in ``.env``; see ``game_notification_integration.py`` for the
environment variables. Pushes use the ``traccar`` notificator, and no fixture account has push tokens, so the
notificator sends nothing.
"""

import argparse
import base64
from datetime import datetime, timedelta, timezone
import json
import secrets
import sys
import time
import urllib.error
import urllib.request
from uuid import uuid4

import game_notification_integration as api

PRIVATE_LATITUDE = 46.987654
BREAK_UNAVAILABLE = "A break cannot start right now; try again later"
NO_SPEEDHUNT_JOKER = "No speedhunt joker is left; ask the operator for more"


def _iso(moment):
    return moment.isoformat().replace("+00:00", "Z")


def log_entry(key, title):
    """An entry of the session log as the Tool sends it."""
    return {"key": key, "category": "field", "occurredAt": api.iso(), "message": title,
            "data": {"type": "field.exit", "severity": "warning", "title": title}}


def refusal(path, body, credentials=(api.EMAIL, api.PASSWORD), expected=409):
    """The message of a refused POST (409 by default)."""
    return api.refusal("POST", path, body, credentials=credentials, expected=expected).split(": ", 1)[-1].strip()


def timetable_changes(session_id, changes, expected=200, change_id=None, base=None):
    """Applies a timetable changeset based on the current revision; returns its result (or the 422 body)."""
    path = f"/game-sessions/{session_id}/timetable"
    body = {"changeId": change_id or "audit-" + uuid4().hex,
            "baseRevision": api.request("GET", path)["revision"] if base is None else base, "changes": changes}
    if expected == 422:
        return rejection("POST", path + "/changes", body)
    return api.request("POST", path + "/changes", body, expected=expected)


def rejection(method, path, body):
    """The JSON body of a 422 answer (the timetable's list of failing changes)."""
    headers = {"Content-Type": "application/json",
               "Authorization": "Basic " + base64.b64encode(f"{api.EMAIL}:{api.PASSWORD}".encode()).decode()}
    if api.CONTROLLER["epoch"] is not None:
        headers[api.EPOCH_HEADER] = str(api.CONTROLLER["epoch"])
    message = urllib.request.Request(api.BASE + "/api" + path, data=json.dumps(body).encode(), headers=headers,
                                     method=method)
    try:
        urllib.request.urlopen(message, timeout=15)
    except urllib.error.HTTPError as error:
        assert error.code == 422, f"{method} {path} returned {error.code}, expected 422"
        return json.loads(error.read())
    raise AssertionError(f"{method} {path} was accepted, expected 422")


def columns(session_id, *member_ids):
    """addParticipant changes for the members that are not timetable columns yet."""
    listed = {item["memberId"] for item in api.request("GET", f"/game-sessions/{session_id}/timetable")[
        "participants"]}
    return [{"type": "addParticipant", "memberId": member} for member in member_ids if member not in listed]


def timetable_entries(session_id):
    """(memberId, content) -> entry ID of every present cell, and the slot of each entry."""
    read = api.request("GET", f"/game-sessions/{session_id}/timetable")
    return {(entry["memberId"], entry["content"]): entry["id"] for slot in read["slots"]
            for entry in slot["entries"]}


class Game:
    """A stored session with members, accounts, trackers and hunter mirrors, as the Tool's device setup leaves it."""

    def __init__(self, fixtures, label, settings, roster):
        self.fixtures = fixtures
        self.id = api.create_game_session(label, settings)
        self.label = label
        self.members, self.users, self.credentials, self.trackers, self.mirrors = {}, {}, {}, {}, {}
        self.relay_mirrors = {}
        for key, role, name in roster:
            self.add(key, role, name)

    def add(self, key, role, name):
        member = api.plan(self.id, role, name)
        user, credentials = self.fixtures.account(f"{api.PREFIX}-{self.label}-{key}", readonly=True)
        api.bind_account(self.id, member["id"], user["id"])
        if role != "spectator":
            tracker = self.fixtures.device(f"{api.PREFIX}-{self.label}-{key}")
            member = api.bind_tracker(self.id, member["id"], tracker["id"])
            self.trackers[key] = tracker
        if role in ("player", "supporter"):
            mirror = self.fixtures.device(f"{api.PREFIX}-{self.label}-{key}-to-hunters",
                                          attributes={"traccarToolMirror": True})
            api.add_mirror(self.id, mirror["id"], member["id"], destination_role="hunter")
            self.mirrors[key] = mirror
        self.members[key], self.users[key], self.credentials[key] = member, user, credentials
        return member

    def relay_mirror(self, key):
        """The device that shows a player or supporter the hunter's position; made when first needed."""
        if key not in self.relay_mirrors:
            mirror = self.fixtures.device(f"{api.PREFIX}-hunter-to-{key}", attributes={"traccarToolMirror": True})
            api.add_mirror(self.id, mirror["id"], self.member_id("hunter"), destination_member_id=self.member_id(key))
            self.relay_mirrors[key] = mirror
        return self.relay_mirrors[key]

    def member_id(self, key):
        return self.members[key]["id"]

    def status(self, key, expected=200):
        return api.request("GET", "/game-status", credentials=self.credentials[key], expected=expected)

    def participant(self, viewer, key):
        participants = self.status(viewer)["status"]["participants"]
        return next(item for item in participants if item["memberId"] == self.member_id(key))

    def revision(self, key, viewer="hunter"):
        return self.participant(viewer, key)["speedhunt"]["revision"]

    def effects(self, expected=200, **parts):
        return api.effects(self.id, expected=expected, **parts)

    def ping(self, key, number, request_id=None, expected=200, **extra):
        operation = {"type": "pingDelivered", "targetMemberId": self.member_id(key), "number": number,
                     "mode": "static", "source": "real", "requestId": request_id}
        if number == 1:
            operation.update(toHunters=True, toPlayers=True, toSupporters=True)
        operation.update(extra)
        return self.effects(expected=expected, operations=[operation])

    def end_run(self, key, outcome="terminated"):
        return self.effects(operations=[{"type": "runEnded", "targetMemberId": self.member_id(key),
                                         "outcome": outcome, "reason": "audit"}])

    def change(self, key, joker, quantity, expected=200, **extra):
        member_id = None if key is None else self.member_id(key)
        return api.request("POST", f"/game-sessions/{self.id}/jokers/change", {
            "memberId": member_id, "type": joker, "quantity": quantity, "reason": "audit", **extra},
            expected=expected)

    def own_jokers(self, key):
        return api.request("GET", "/game-jokers", credentials=self.credentials[key])

    def inventory(self, key, joker, duration=None):
        """The member's inventory of a joker type. A timed type has one item per held duration (API 15): name the
        ``duration`` in seconds when the member may hold several."""
        items = [item for item in self.own_jokers(key)["inventories"] if item["type"] == joker]
        if duration is not None:
            items = [item for item in items if item["durationSeconds"] == duration]
        assert len(items) == 1, (key, joker, duration, items)
        return items[0]

    def submit(self, key, body, expected=200):
        return api.request("POST", "/game-requests", body, credentials=self.credentials[key], expected=expected)

    def requests(self, key):
        return api.request("GET", "/game-requests", credentials=self.credentials[key])

    def operator_request(self, request_id):
        return next(item for item in api.request("GET", f"/game-sessions/{self.id}/requests?state=all")
                    if item["id"] == request_id)

    def claim(self, request_id):
        return api.request("POST", f"/game-sessions/{self.id}/requests/{request_id}/claim", {})

    def succeed(self, request_id, message="Done.", operations=(), **parts):
        return self.effects(requests=[{"id": request_id, "status": "succeeded", "message": message}],
                            operations=list(operations), **parts)

    def ledger(self, joker=None, duration=None):
        entries = api.request("GET", f"/game-sessions/{self.id}/jokers/ledger")
        return [entry["kind"] for entry in entries if (joker is None or entry["type"] == joker)
                and (duration is None or entry["durationSeconds"] == duration)]

    def reconcile(self):
        """Every joker balance equals the sum of its ledger entries (granted = grants - revocations, used = uses +
        uses beyond the allocation), and every use has its consumed reservation; timed jokers (API 15) are kept per
        duration."""
        def rows(statement):
            return [line.split("\t") for line in api.sql(statement).splitlines() if line]

        session = int(self.id)
        stored, ledger, consumed = {}, {}, {}
        for member, joker, duration, granted, used in rows(
                "SELECT memberid, type, durationseconds, granted, used FROM tc_game_jokers"
                f" WHERE gamesessionid = {session}"
                " UNION ALL SELECT NULL, type, 0, granted, used FROM tc_game_joker_pools"
                f" WHERE gamesessionid = {session}"):
            stored[(member, joker, duration)] = (int(granted), int(used))
        signs = {"grant": (1, 0), "revoke": (-1, 0), "use": (0, 1), "overuse": (0, 1)}
        for member, joker, duration, kind, total in rows(
                "SELECT memberid, type, durationseconds, kind, SUM(quantity) FROM tc_game_joker_ledger"
                f" WHERE gamesessionid = {session} GROUP BY memberid, type, durationseconds, kind"):
            granted, used = ledger.get((member, joker, duration), (0, 0))
            grant_sign, use_sign = signs.get(kind, (0, 0))
            ledger[(member, joker, duration)] = (granted + grant_sign * int(total), used + use_sign * int(total))
        for member, joker, duration, total in rows(
                "SELECT memberid, type, durationseconds, COUNT(*) FROM tc_game_joker_reservations"
                f" WHERE gamesessionid = {session} AND status = 'consumed' GROUP BY memberid, type, durationseconds"):
            consumed[(member, joker, duration)] = int(total)
        differences = []
        for key in {**stored, **ledger, **consumed}:
            balance = stored.get(key, (0, 0))
            if balance != ledger.get(key, (0, 0)) or balance[1] != consumed.get(key, 0):
                differences.append((key, balance, ledger.get(key, (0, 0)), consumed.get(key, 0)))
        assert differences == [], ("Balances differ from ledger", differences)


# Sessions, documents and deletion -------------------------------------------------------------------------------

def _refused_body(method, path, body, expected):
    """The JSON body of a refusal (``api.request`` returns no body for non-200 answers)."""
    headers = {"Authorization": "Basic " + base64.b64encode(f"{api.EMAIL}:{api.PASSWORD}".encode()).decode(),
               "Content-Type": "application/json"}
    if api.CONTROLLER["epoch"] is not None:
        headers[api.EPOCH_HEADER] = str(api.CONTROLLER["epoch"])
    message = urllib.request.Request(api.BASE + "/api" + path, data=json.dumps(body).encode(), headers=headers,
                                     method=method)
    try:
        urllib.request.urlopen(message, timeout=15)
    except urllib.error.HTTPError as error:
        assert error.code == expected, (error.code, error.read()[:300])
        return json.loads(error.read())
    raise AssertionError(f"{method} {path} was accepted, expected {expected}")


def audit_device_list(user_credentials):
    """The device list (phase 5): an empty list without one, the stored trimmed list, the idempotent retry, 409,
    422 with every failing row, 400 for a malformed body, nothing applied to members, operator-only access,
    fencing on the running session, and deletion with its session."""
    session_id = api.create_game_session("device-list")
    path = f"/game-sessions/{session_id}/device-list"
    assert api.request("GET", path) == {"revision": 0, "updatedAt": None, "document": {"devices": []}}
    api.request("GET", path, credentials=user_credentials, expected=403)
    devices = [{"name": " Anna ", "deviceIdentifier": "4711 ", "role": "player", "roleNumber": 1},
               {"name": "Hugo", "deviceIdentifier": "h-1", "role": "hunter", "roleNumber": 3}]
    stored = api.request("PUT", path, {"expectedRevision": 0, "document": {"devices": devices}})
    assert stored["revision"] == 1 and stored["updatedAt"], stored
    assert stored["document"]["devices"][0] == {"name": "Anna", "deviceIdentifier": "4711", "role": "player",
                                                "roleNumber": 1}, stored
    assert api.request("GET", path) == stored
    aggregate = api.request("GET", f"/game-sessions/{session_id}")["revision"]
    # The same write again (its answer lost): the stored list, no new revision.
    assert api.request("PUT", path, {"expectedRevision": 0, "document": {"devices": devices}}) == stored
    assert api.request("GET", f"/game-sessions/{session_id}")["revision"] == aggregate
    api.request("PUT", path, {"expectedRevision": 0, "document": {"devices": devices[:1]}}, expected=409)
    refused = _refused_body("PUT", path, {"expectedRevision": 1, "document": {"devices": [
        {"name": "Hugo", "deviceIdentifier": "h-1", "role": "hunter", "roleNumber": 1},
        {"name": "hugo", "deviceIdentifier": "h-1", "role": "Hunter", "roleNumber": 0}]}}, 422)
    assert refused["message"] == "The device list was rejected", refused
    assert [(item["index"], item["field"], item["code"]) for item in refused["errors"]] == [
        (1, "name", "duplicateName"), (1, "deviceIdentifier", "duplicateDeviceIdentifier"),
        (1, "role", "invalidRole"), (1, "roleNumber", "invalidRoleNumber"), (None, "role", "noPlayer")], refused
    # Names are unique within a group, ignoring case: two hunters cannot share a name.
    refused = _refused_body("PUT", path, {"expectedRevision": 1, "document": {"devices": [
        {"name": "Anna", "deviceIdentifier": "4711", "role": "player", "roleNumber": 1},
        {"name": "Hugo", "deviceIdentifier": "h-1", "role": "hunter", "roleNumber": 1},
        {"name": "hugo", "deviceIdentifier": "h-2", "role": "hunter", "roleNumber": 2}]}}, 422)
    assert [(item["index"], item["field"], item["code"]) for item in refused["errors"]] == [
        (2, "name", "duplicateName")], refused
    api.request("PUT", path, {"expectedRevision": 1, "document": {"devices": [], "extra": 1}}, expected=400)
    assert api.request("GET", path)["revision"] == 1, "a refused list stores nothing"
    # The list is the desired one: saving it plans no member.
    assert api.request("GET", f"/game-sessions/{session_id}/members") == []
    # On the running session a write needs the controlling Tool's epoch, like other configuration documents.
    api.execute(session_id)
    update = {"expectedRevision": 1, "document": {"devices": devices[:1]}}
    api.request("PUT", path, update, epoch=False, expected=423)
    assert api.request("PUT", path, update)["revision"] == 2
    # The same name in different groups is fine.
    shared = [{"name": "Anna", "deviceIdentifier": "4711", "role": "player", "roleNumber": 1},
              {"name": "anna", "deviceIdentifier": "h-1", "role": "hunter", "roleNumber": 1}]
    stored = api.request("PUT", path, {"expectedRevision": 2, "document": {"devices": shared}})
    assert stored["revision"] == 3 and stored["document"]["devices"] == shared, stored
    api.stop_game(session_id)
    api.request("DELETE", f"/game-sessions/{session_id}", expected=204)
    api.GAME_SESSION_IDS.remove(session_id)
    api.request("GET", path, expected=404)
    assert api.sql(f"SELECT COUNT(*) FROM tc_game_device_lists WHERE gamesessionid = {int(session_id)}") == "0"


def audit_http(fixtures, user_credentials):
    """Admin-only access, revisions, encryption at rest, timetable identity by member, logs, cascading deletion."""
    api.request("GET", "/game-sessions", credentials=user_credentials, expected=403)
    api.request("GET", "/game-sessions/capabilities", credentials=user_credentials, expected=403)
    assert api.request("GET", "/game-sessions/capabilities") == {"apiVersion": 22}
    session_id = api.create_game_session("http", {"pings_per_speedhunt": 4})
    api.request("POST", "/game-sessions", {"name": api.PREFIX + "-http", "schemaVersion": 5, "config": {}},
                expected=409)
    stored = api.request("GET", f"/game-sessions/{session_id}")
    assert stored["revision"] == 1 and stored["settings"]["revision"] == 1, stored
    update = {"expectedRevision": 1, "schemaVersion": 5, "document": {"game_settings": {"pings_per_speedhunt": 5}}}
    assert api.request("PUT", f"/game-sessions/{session_id}/config", update)["settings"]["revision"] == 2
    assert api.request("PUT", f"/game-sessions/{session_id}/config", update)["settings"]["revision"] == 2
    api.request("PUT", f"/game-sessions/{session_id}/config",
                {**update, "document": {"game_settings": {"pings_per_speedhunt": 6}}}, expected=409)

    secret = "audit-" + secrets.token_hex(8)
    api.request("PUT", f"/game-sessions/{session_id}/credentials",
                {"expectedRevision": 0, "document": {"user_passwords": {"player": secret}}})
    ciphertext = api.sql(f"SELECT ciphertext FROM tc_game_session_credentials WHERE gamesessionid={session_id};")
    assert ciphertext.startswith("v1:") and secret not in ciphertext, "Credentials are not encrypted at rest"
    assert api.request("GET", f"/game-sessions/{session_id}/credentials")["document"]["user_passwords"][
        "player"] == secret

    # The server timetable: cells keyed by slot and member, so a rename never moves them and edits keep IDs.
    anna = api.plan(session_id, "player", "Anna")
    ben = api.plan(session_id, "player", "Ben")
    hunter = api.plan(session_id, "hunter", "Hugo")
    timetable = f"/game-sessions/{session_id}/timetable"
    at = _iso((datetime.now(timezone.utc) + timedelta(hours=1)).replace(microsecond=0))
    changes = columns(session_id, anna["id"], ben["id"]) + [
        {"type": "addSlot", "key": "ten", "scheduledAt": at, "cells": {str(anna["id"]): "P", str(ben["id"]): "b"}}]
    first = timetable_changes(session_id, changes, change_id="audit-http-timetable-1", base=0)
    slot = first["slots"]["ten"]
    read = api.request("GET", timetable)
    assert read["revision"] == first["revision"] == 1 and read["execution"]["gameState"] == "stopped", read
    assert [item["memberId"] for item in read["participants"]] == [anna["id"], ben["id"]], read
    ids = [entry["id"] for entry in read["slots"][0]["entries"]]
    assert [entry["content"] for entry in read["slots"][0]["entries"]] == ["p", "b"], read
    # A retried changeset answers its recorded result; a stale base revision conflicts.
    assert timetable_changes(session_id, changes, change_id="audit-http-timetable-1", base=0)["replayed"]
    timetable_changes(session_id, changes[:1], change_id="audit-http-timetable-1", base=0, expected=409)
    timetable_changes(session_id, [], base=0, expected=409)
    second = timetable_changes(session_id, [{"type": "setCell", "slotId": slot, "memberId": anna["id"],
                                             "content": "47.1,8.5|2h"}])
    api.request("PUT", f"/game-sessions/{session_id}/members/{anna['id']}/name", {"displayName": "Anna B."})
    read = api.request("GET", timetable)
    assert [entry["id"] for entry in read["slots"][0]["entries"]] == ids, read
    assert read["slots"][0]["entries"][0]["content"] == "47.1,8.5|2H", read
    assert read["participants"][0]["displayName"] == "Anna B." and read["revision"] == second["revision"], read
    # A rejection lists every failing change and applies none.
    text = timetable_changes(session_id, [
        {"type": "setCell", "slotId": slot, "memberId": hunter["id"], "content": "p"},
        {"type": "setCell", "slotId": slot, "memberId": ben["id"], "content": "2Q"},
        {"type": "addSlot", "key": "soon", "scheduledAt": api.iso(seconds=5), "cells": {}}], expected=422)
    assert [error["code"] for error in text["errors"]] == ["inactiveMember", "invalidInstruction", "frozen"], text
    assert text["errors"][1]["index"] == 1 and text["errors"][1]["slotId"] == slot, text
    assert api.request("GET", timetable)["revision"] == second["revision"]
    api.request("PUT", f"{timetable}/execution", {"enabled": True})
    assert api.request("GET", timetable)["execution"]["enabled"]
    api.request("PUT", timetable, {"expectedRevision": 0, "columns": [], "entries": []}, expected=405)
    api.request("PUT", f"{timetable}/progress", {"entries": []}, expected=404)

    logs = f"/game-sessions/{session_id}/logs"
    entry = log_entry("audit-1", "Left the playing field")
    for _attempt in range(2):  # An entry sent again is stored once.
        api.request("POST", logs, {"entries": [entry]}, expected=204)
    for broken in ({**entry, "key": None}, {**entry, "key": "a b"}, {**entry, "category": "audit"},
                   {**entry, "data": {"type": "field.exit"}}, {**entry, "data": {**entry["data"], "x": "y" * 5000}}):
        api.request("POST", logs, {"entries": [log_entry("audit-2", "Lost"), broken]}, expected=400)
    stored = api.request("GET", logs + "?category=field")["items"]
    assert [(item["source"], item["key"], item["message"], item["data"]) for item in stored] \
        == [("tool", "audit-1", entry["message"], entry["data"])], stored
    # The toggle above wrote a timetable execution event; events list only the server's own rows.
    events = api.request("GET", logs + "?events=true")["items"]
    assert [(item["category"], item["data"]["type"], item["data"]["state"]) for item in events] \
        == [("timetable", "execution", "on")], events
    generation = api.request("POST", f"/game-notifications/session/{session_id}", {})["generation"]
    api.request("POST", "/game-notifications", {"gameSessionId": session_id, "generation": generation, "alert": {
        "id": "audit-1", "type": "notificationTest", "audience": "session", "occurredAt": api.iso(),
        "timeZone": "UTC", "message": "Audit"}})
    api.request("DELETE", f"/game-sessions/{session_id}", expected=204)
    api.GAME_SESSION_IDS.remove(session_id)
    for table in ("tc_game_notifications", "tc_game_timetable_entries", "tc_game_timetable_slots",
                  "tc_game_timetable_participants", "tc_game_timetables", "tc_game_session_members",
                  "tc_game_session_logs", "tc_game_session_credentials", "tc_game_session_settings"):
        assert api.sql(f"SELECT COUNT(*) FROM {table} WHERE gamesessionid={session_id};") == "0", table
    api.request("GET", f"/game-sessions/{session_id}", expected=404)


# Controller lease, fencing and effects -------------------------------------------------------------------------

def stored_device(device_id):
    return api.request("GET", f"/devices/{device_id}")


def audit_controller(fixtures, user_id, user_credentials):
    """Lease, fencing of game and standard endpoints, drift, takeover, effects, the push outbox and expiry."""
    lease = api.request("GET", "/game-controller")
    assert lease["active"] and lease["epoch"] == api.CONTROLLER["epoch"]
    epoch = api.CONTROLLER["epoch"]
    other = "audit-other-" + uuid4().hex[:16]
    api.request("POST", "/game-controller/acquire", {"instanceId": other, "label": "Other PC"},
                epoch=False, expected=423)

    session_id = api.create_game_session("controller")
    real = fixtures.device(api.PREFIX + "-ctl-real")
    mirror = fixtures.device(api.PREFIX + "-ctl-mirror", attributes={"traccarToolMirror": True})
    # Member and resource writes always need the epoch; configuration of a session that is not running does not.
    api.request("POST", f"/game-sessions/{session_id}/members", {"role": "player", "displayName": "Anna"},
                epoch=False, expected=423)
    anna = api.plan(session_id, "player", "Anna")
    api.request("PUT", f"/game-sessions/{session_id}/members/{anna['id']}/account", {"userId": user_id},
                epoch=False, expected=423)
    api.bind_account(session_id, anna["id"], user_id)
    api.bind_tracker(session_id, anna["id"], real["id"])
    api.request("POST", f"/game-sessions/{session_id}/resources/mirrors", {
        "deviceId": mirror["id"], "sourceMemberId": anna["id"], "destinationRole": "hunter"},
        epoch=False, expected=423)
    api.add_mirror(session_id, mirror["id"], anna["id"], destination_role="hunter")
    api.request("PUT", f"/game-sessions/{session_id}/config",
                {"expectedRevision": 1, "schemaVersion": 5, "document": {"game_settings": {}}}, epoch=False)
    api.execute(session_id)
    api.request("PUT", f"/game-sessions/{session_id}/config",
                {"expectedRevision": 2, "schemaVersion": 5, "document": {"game_settings": {"x": 1}}}, epoch=False, expected=423)
    api.request("PUT", f"/game-sessions/0{session_id}/config",
                {"expectedRevision": 2, "schemaVersion": 5, "document": {"game_settings": {"x": 1}}}, epoch=False,
                expected=423)

    # Standard mutations of game-owned resources need the epoch while a lease is held.
    renamed = {**mirror, "name": mirror["name"] + "-renamed"}
    api.request("PUT", f"/devices/{mirror['id']}", renamed, epoch=False, expected=423)
    api.request("PUT", f"/devices/{mirror['id']}", renamed)
    api.request("DELETE", f"/positions?deviceId={mirror['id']}&from=2020-01-01T00:00:00Z"
                "&to=2030-01-01T00:00:00Z", epoch=False, expected=423)
    api.request("POST", "/permissions", {"userId": user_id, "deviceId": real["id"]}, epoch=False, expected=423)
    unowned = fixtures.device(api.PREFIX + "-ctl-unowned")
    api.request("PUT", f"/devices/{unowned['id']}", {**unowned, "name": unowned["name"] + "-x"}, epoch=False)
    # The fence judges the object the resource changes: a body naming an owned device under an unowned path is
    # refused, path numbers are read as Jersey reads them, and permission keys as the permission resource does.
    api.request("PUT", f"/devices/{unowned['id']}", {**renamed, "name": "smuggled"}, epoch=False, expected=400)
    api.request("PUT", f"/devices/{unowned['id']}", {**renamed, "name": "smuggled"}, expected=400)
    assert stored_device(mirror["id"])["name"] == renamed["name"]
    api.request("PUT", f"/devices/0{mirror['id']}", renamed, epoch=False, expected=423)
    api.request("POST", "/permissions", {"UserId": user_id, "DeviceId": real["id"]}, epoch=False, expected=423)
    api.request("POST", "/permissions", {"userId": str(user_id), "deviceId": str(real["id"])}, epoch=False,
                expected=423)
    # Members update their own account (preferences) while a Tool controls the game.
    own = api.request("GET", f"/users/{user_id}", credentials=user_credentials)
    updated = api.request("PUT", f"/users/{user_id}", {**own, "attributes": {
        **(own.get("attributes") or {}), "auditPreference": "kept"}}, credentials=user_credentials)
    assert updated["attributes"]["auditPreference"] == "kept"
    # A request carrying a wrong epoch is refused whatever it changes.
    api.request("POST", "/groups", {"name": api.PREFIX + "-stale"}, epoch=epoch + 1000, expected=423)
    # Pushes that reach members of the running session, also sends without userId.
    message = {"subject": "Audit", "digest": "Audit", "body": "Audit", "priority": False}
    api.request("POST", f"/notifications/send/traccar?userId={user_id}", message, epoch=False, expected=423)
    api.request("POST", "/notifications/send/traccar", message, epoch=False, expected=423)
    assert "notificationTokens" not in (api.request("GET", f"/users/{user_id}").get("attributes") or {})

    # Effects: a ping intent's mirror position becomes latest and the device shows as online; repeats are not
    # applied. The server reads Anna's tracker and resolves her hunters' mirror itself (phase 4).
    report_fix(real, 47.1, 8.5)
    intent = {"path": "manual", "sourceMemberId": anna["id"], "audiences": ["hunters"]}
    delivery = {"deliveryId": "audit-" + uuid4().hex, "pings": [intent],
                "pushes": [{"memberId": anna["id"], "subject": "Audit", "message": "Speedhunt started",
                            "notificator": "traccar"}]}
    first = api.request("POST", f"/game-sessions/{session_id}/effects", delivery)
    written = first["pings"][0]["positions"]
    assert not first["replayed"] and first["pings"][0]["status"] == "sent", first
    assert [item["deviceId"] for item in written] == [mirror["id"]] and written[0]["latest"], first
    device = stored_device(mirror["id"])
    assert device["positionId"] == written[0]["positionId"] and device["status"] == "online"
    position = api.request("GET", f"/positions?id={device['positionId']}")[0]
    assert position["attributes"]["activity"] == "still" and position["protocol"] == "osmand"
    assert position["latitude"] == 47.1, position
    replay = api.request("POST", f"/game-sessions/{session_id}/effects", delivery)
    assert replay["replayed"] and replay["pings"] == first["pings"]
    api.request("POST", f"/game-sessions/{session_id}/effects",
                {**delivery, "pings": [{**intent, "audiences": ["hunters", "players"]}]}, expected=409)
    assert api.sql(f"SELECT COUNT(*) FROM tc_positions WHERE deviceid={mirror['id']}") == "1"
    # A delivery carries no positions any more: the property is refused, whatever it names.
    api.effects(session_id, positions=[{"deviceId": mirror["id"], "latitude": 47.2, "longitude": 8.6}],
                expected=400)
    deadline = time.monotonic() + 15
    while api.sql(f"SELECT status FROM tc_game_push_outbox WHERE gamesessionid={session_id}") in (
            "queued", "attempting"):
        assert time.monotonic() < deadline, "Outbox push was not attempted"
        time.sleep(0.5)
    pushed = api.sql(f"SELECT status, detail FROM tc_game_push_outbox WHERE gamesessionid={session_id}")
    assert pushed.split("\t")[0] == "sent", pushed
    assert stored_device(mirror["id"])["positionId"] == written[0]["positionId"]
    api.request("POST", f"/game-sessions/{session_id}/effects", {**delivery, "deliveryId": "audit-" + uuid4().hex},
                epoch=False, expected=423)

    # Takeover: the previous holder's delayed requests are refused; the game keeps running.
    takeover = api.request("POST", "/game-controller/takeover", {"instanceId": other, "label": "Other PC"},
                           epoch=False)
    assert takeover["lease"]["epoch"] == epoch + 1
    assert api.request("GET", f"/game-sessions/{session_id}/state")["state"] == "running"
    api.request("PUT", f"/game-sessions/{session_id}/members/{anna['id']}/name", {"displayName": "Late"},
                epoch=epoch, expected=423)
    api.request("POST", "/game-controller/renew", {"instanceId": api.CONTROLLER["instance"]},
                epoch=epoch, expected=423)
    # Resuming the old epoch is refused: another Tool acquired control since.
    api.request("POST", "/game-controller/acquire", {"instanceId": api.CONTROLLER["instance"], "label": "Audit",
                                                     "resumeEpoch": epoch}, epoch=False, expected=423)
    # Stopping the game without the epoch is refused while a lease is active.
    api.request("PUT", f"/game-sessions/{session_id}/state", {"state": "stopped"}, epoch=False, expected=423)
    api.request("POST", "/game-controller/release", {}, epoch=epoch + 1)
    api.request("POST", "/game-controller/acquire", {"instanceId": api.CONTROLLER["instance"], "label": "Audit",
                                                     "resumeEpoch": epoch}, epoch=False, expected=409)

    # Without a lease administrators may edit game resources and stop the game; the next acquisition reports it.
    api.request("PUT", f"/devices/{mirror['id']}", {**renamed, "name": mirror["name"]}, epoch=False)
    stopped = api.request("PUT", f"/game-sessions/{session_id}/state", {"state": "stopped"}, epoch=False)
    assert stopped["state"] == "stopped", stopped
    acquired = api.acquire_controller()
    assert acquired["lease"]["epoch"] == epoch + 2
    assert any(item["detail"] == f"PUT /api/devices/{mirror['id']}" for item in acquired["drift"]), \
        acquired["drift"]
    assert any(item["event"] == "gameStopped" for item in acquired["drift"]), acquired["drift"]
    events = api.request("GET", f"/game-sessions/{session_id}/logs?events=true")["items"]
    assert [item["data"]["type"] for item in events if item["category"] == "game"] \
        == ["gameStarted", "gameStopped"], events
    control = [item["data"]["type"] for item in events if item["category"] == "control"]
    assert "takenOver" in control and "released" in control, events

    # Expiry from the stored deadline: stop renewing, wait, and the epoch is refused.
    stop, api.CONTROLLER["stop"] = api.CONTROLLER["stop"], None
    stop.set()
    expiring = api.CONTROLLER["epoch"]
    time.sleep(api.request("GET", "/game-controller")["leaseSeconds"] + 2)
    assert api.request("GET", "/game-controller")["state"] == "expired"
    api.request("PUT", f"/game-sessions/{session_id}/members/{anna['id']}/name", {"displayName": "Late"},
                epoch=expiring, expected=423)
    # Nobody acquired control since: the expired epoch is resumed without a takeover.
    assert api.acquire_controller(resume=expiring)["lease"]["epoch"] == expiring + 1
    events = api.sql("SELECT event FROM tc_game_controller_history ORDER BY id DESC LIMIT 20").split()
    for event in ("expired", "acquired", "takeover", "takenOver", "released", "gameStarted",
                  "gameStopped", "unfencedEdit"):
        assert event in events, (event, events)
    # Deleting the session leaves the Traccar resources it managed.
    api.request("DELETE", f"/game-sessions/{session_id}", expected=204)
    api.GAME_SESSION_IDS.remove(session_id)
    assert stored_device(mirror["id"])["id"] == mirror["id"]


# Requests, jokers, breaks and fakes ----------------------------------------------------------------------------

def audit_requests(game, tool_source):
    """Hunters' requests: membership, role-filtered status, revisions, approval, claim, outcome, privacy."""
    api.execute(game.id)
    hunter_view = game.status("hunter")
    assert hunter_view["running"] and hunter_view["role"] == "hunter", hunter_view
    revision = game.revision("anna")
    player_view = game.status("anna")
    assert player_view["status"]["speedhunt"] == {"active": False}, player_view
    assert "participants" not in player_view["status"], "players must not learn the speedhunt target"
    api.request("GET", "/game-status", expected=403)

    submission = {"type": "speedhuntStaticPing", "targetMemberId": game.member_id("anna"), "baseRevision": revision}
    game.submit("anna", submission, expected=403)
    assert refusal("/game-requests", {**submission, "baseRevision": revision + 7}, game.credentials["hunter"]) \
        == "The speedhunt changed meanwhile; refresh and try again"
    assert refusal("/game-requests", submission, game.credentials["hunter"]) == NO_SPEEDHUNT_JOKER
    game.change(None, "speedhunt", 2)
    pending = game.submit("hunter", submission)
    # Hunters see participants by their game label (role and number), never their names.
    assert pending["status"] == "pending" and pending["targetLabel"] == "Player 1", pending
    game.submit("hunter", submission, expected=409)
    assert game.requests("anna") == [] and game.requests("ben") == []
    pool = game.inventory("hunter", "speedhunt")
    assert pool["reserved"] == 1 and pool["available"] == 1, pool

    base = f"/game-sessions/{game.id}/requests/{pending['id']}"
    api.request("POST", base + "/decision", {"decision": "await"}, epoch=False, expected=423)
    api.request("POST", base + "/decision", {"decision": "await", "message": "Waiting for the operator",
                                             "detail": "limit"})
    assert game.requests("hunter")[0]["approvalRequired"] is True
    api.request("POST", base + "/decision", {"decision": "approve"})
    assert game.claim(pending["id"])["status"] == "executing"
    api.request("POST", base + "/claim", {}, expected=409)
    outcome = game.effects(requests=[{"id": pending["id"], "status": "succeeded", "message": "Ping 1 of 4 sent.",
                                      "detail": "operator only"}],
                           operations=[{"type": "pingDelivered", "targetMemberId": game.member_id("anna"),
                                        "number": 1, "mode": "static", "source": "real", "toHunters": True,
                                        "toPlayers": True, "toSupporters": True, "requestId": pending["id"]}])
    assert outcome["requests"] == [{"id": pending["id"], "status": "succeeded"}], outcome
    assert outcome["operations"][0]["runId"] and outcome["operations"][0]["number"] == 1, outcome
    seen = game.requests("hunter")[0]
    # Hunters see the outcome; the Tool's message and the detail stay with the operators.
    assert seen["status"] == "succeeded" and seen["message"] is None and seen["detail"] is None, seen
    operator_view = game.operator_request(pending["id"])
    assert operator_view["detail"] == "operator only" and operator_view["message"] == "Ping 1 of 4 sent."
    pool = game.inventory("hunter", "speedhunt")
    assert pool["used"] == 1 and pool["reserved"] == 0 and pool["available"] == 1, pool
    anna = game.participant("hunter", "anna")["speedhunt"]
    assert anna["running"] and anna["pings"] == 1 and anna["revision"] > revision, anna
    for key in ("anna", "ben", "sue"):
        speedhunt = game.status(key)["status"]["speedhunt"]
        assert speedhunt["active"] and speedhunt["pingCount"] == 1 and speedhunt["pingLimit"] == 4, speedhunt
    history = api.request("GET", "/game-status/speedhunt-history", credentials=game.credentials["hunter"])
    assert history["runs"][0]["status"] == "inProgress" and history["runs"][0]["pings"][0]["mode"] == "static"
    # Ping 2 is the next number; the source stays with the operators.
    game.ping("anna", 3, expected=409)
    game.ping("anna", 2)
    snapshot = api.request("GET", f"/game-sessions/{game.id}/snapshot")
    assert "real" in json.dumps(snapshot["state"]), "operators read ping sources"
    for key in ("anna", "ben", "hunter", "spectator"):
        assert '"source"' not in json.dumps(game.status(key)), "ping sources must stay with the operators"
    game.end_run("anna", "terminated")
    assert not game.status("ben")["status"]["speedhunt"]["active"]
    if tool_source:
        audit_tool_requests(tool_source, game)


def granted_alerts(game, key):
    """The texts of the member's alerts about granted jokers, without their time; each has its push."""
    items = [item for item in api.page(game.id, game.credentials[key], limit=500)["items"]
             if item["type"] == "jokerGranted"]
    for item in items:
        assert item["recipientMemberId"] == item["sourceMemberId"] == game.member_id(key), item
        assert api.sql(f"SELECT subject FROM tc_game_push_outbox WHERE gamesessionid={game.id}"
                       f" AND recipientmemberid={game.member_id(key)} AND alertid='{item['id']}'") == "Jokers", item
    return [item["message"].split("] ", 1)[1] for item in items]


def audit_jokers(game):
    """Get hunter positions jokers: grants, reservations, consumption, over-allocation and release."""
    change = f"/game-sessions/{game.id}/jokers/change"
    grant = {"memberId": game.member_id("anna"), "type": "hunterPositions", "quantity": 1, "reason": "audit"}
    api.request("POST", change, grant, epoch=False, expected=423)
    api.request("POST", change, {**grant, "type": "teleport"}, expected=400)
    api.request("POST", change, grant)
    # Hunters read only the speedhunt jokers of their shared pool, never a participant's jokers.
    pool_view = game.own_jokers("hunter")
    assert [item["type"] for item in pool_view["inventories"]] == ["speedhunt"], pool_view
    assert game.inventory("anna", "hunterPositions")["available"] == 1
    joker = {"type": "jokerHunterPositions"}
    request = game.submit("anna", joker)
    assert request["targetMemberId"] == game.member_id("anna") and request["status"] == "pending", request
    inventory = game.inventory("anna", "hunterPositions")
    assert inventory["reserved"] == 1 and inventory["available"] == 0, inventory
    game.submit("anna", joker, expected=409)
    assert all(item["type"] != "jokerHunterPositions" for item in game.requests("hunter")), "jokers are private"

    # The Tool fulfils it with a relay intent carrying the request's completion: the server reads each hunter's
    # latest position and writes it with its own fix time; the request succeeds in the same transaction.
    relay = game.relay_mirror("anna")
    game.claim(request["id"])
    fix_time = (datetime.now(timezone.utc) - timedelta(minutes=3)).replace(microsecond=0)
    report_fix(game.trackers["hunter"], 47.3, 8.6, fix_time)
    outcome = game.effects(pings=[{"path": "relay", "recipientMemberId": game.member_id("anna"),
                                   "onDelivered": {"requests": [{"id": request["id"], "status": "succeeded",
                                                                 "message": "Positions sent."}]},
                                   "onNotDelivered": {"requests": [{"id": request["id"], "status": "failed",
                                                                    "message": "No hunter position."}]}}])
    relayed = outcome["pings"][0]
    assert relayed["status"] == "sent" and relayed["hunters"] == [game.member_id("hunter")], relayed
    assert relayed["requests"] == [{"id": request["id"], "status": "succeeded"}], relayed
    assert relayed["positions"][0]["latest"], relayed
    assert relayed["positions"][0]["fixTime"].startswith(_iso(fix_time)[:19]), relayed
    position = api.request("GET", f"/positions?id={stored_device(relay['id'])['positionId']}")[0]
    assert position["fixTime"].startswith(_iso(fix_time)[:19]) and position["latitude"] == 47.3, position
    assert game.operator_request(request["id"])["status"] == "succeeded"
    inventory = game.inventory("anna", "hunterPositions")
    assert inventory["used"] == 1 and inventory["available"] == 0, inventory
    # The server keeps the one-off relay, so the last relay delivery survives a reload of the Tool.
    record = api.request("GET", f"/game-sessions/{game.id}/snapshot")["state"]["relays"][-1]
    assert record["recipientMemberId"] == game.member_id("anna") and record["requestId"] == request["id"], record

    # An operator relay without a joker left needs a confirmed use beyond the allocation.
    use = {"memberId": game.member_id("anna"), "type": "hunterPositions", "overAllocate": False,
           "detail": "Manual relay"}
    game.effects(jokers=[use], expected=409)
    over = game.effects(jokers=[{**use, "overAllocate": True}])
    assert over["jokers"][0]["overAllocated"] is True and over["jokers"][0]["memberId"] == game.member_id("anna")
    inventory = game.inventory("anna", "hunterPositions")
    assert inventory["overAllocated"] == 1 and inventory["available"] == 0, inventory
    game.submit("anna", joker, expected=409)

    # Caught: the open request ends and its reserved joker returns; released players play on.
    game.change("anna", "hunterPositions", 2)
    pending = game.submit("anna", joker)
    game.effects(operations=[{"type": "catch", "memberId": game.member_id("anna"), "actor": "audit"}])
    ended = next(item for item in game.requests("anna") if item["id"] == pending["id"])
    assert ended["status"] in ("cancelled", "failed", "expired"), ended
    assert game.inventory("anna", "hunterPositions")["reserved"] == 0
    assert refusal("/game-requests", joker, game.credentials["anna"]) == "You are out of the game"
    overview = game.status("ben")["status"]["participantOverview"]
    assert next(item for item in overview if item["memberId"] == game.member_id("anna"))["caught"] is True
    game.effects(operations=[{"type": "catch", "memberId": game.member_id("anna")}], expected=409)
    game.effects(operations=[{"type": "release", "memberId": game.member_id("anna")}])
    game.effects(operations=[{"type": "release", "memberId": game.member_id("anna")}], expected=409)
    kinds = game.ledger("hunterPositions")
    assert kinds[:7] == ["release", "reserve", "grant", "overuse", "use", "reserve", "grant"], kinds
    told = granted_alerts(game, "anna")
    assert told[-1].startswith("You have 2 more jokers to get the "), told
    game.change("anna", "hunterPositions", -1)
    assert granted_alerts(game, "anna") == told, "jokers taken back are not told"
    game.reconcile()


def audit_speedhunt_jokers(game):
    """The hunters' pool: used by a run's first ping, and beyond the allocation only when confirmed."""
    game.change("anna", "speedhunt", 1, expected=400)
    pool_before = game.inventory("hunter", "speedhunt")
    # Players never see the hunters' pool.
    assert all(item["type"] != "speedhunt" for item in game.own_jokers("anna")["inventories"])
    # A speedhunt the operator starts uses the pool; with none left only beyond the allocation.
    while game.inventory("hunter", "speedhunt")["available"] > 0:
        game.ping("ben", 1)
        game.end_run("ben")
    game.ping("ben", 1, expected=409)
    assert game.ping("ben", 1, overAllocate=True)["operations"][0]["runId"]
    pool = game.inventory("hunter", "speedhunt")
    assert pool["overAllocated"] == pool_before["overAllocated"] + 1 and pool["available"] == 0, pool
    game.end_run("ben", "completed")
    assert game.ledger("speedhunt")[0] == "overuse"
    # The following audits ping too: leave jokers in the pool. Every hunter is told about them, and nobody else.
    told, others = granted_alerts(game, "hunter"), granted_alerts(game, "anna")
    receipt = game.change(None, "speedhunt", 5)
    assert granted_alerts(game, "hunter") == told + [
        f"Your group has 5 more speedhunt jokers. {receipt['available']} available."], granted_alerts(game, "hunter")
    assert granted_alerts(game, "anna") == others, "the hunters' pool is private"
    game.reconcile()


def break_events(game, after):
    """The break execution events after an event ID, oldest first."""
    return [item for item in api.request("GET", f"/game-sessions/{game.id}/logs?events=true&after={after}")["items"]
            if item["category"] == "break"]


def last_event_id(game):
    return api.request("GET", f"/game-sessions/{game.id}/timetable")["execution"]["lastEventId"] or 0


def _moment(text):
    return datetime.fromisoformat(text.replace("Z", "+00:00"))


def audit_breaks(game, tool_source=None):
    """Break jokers of their own durations (API 15): none without a duration, two durations held side by side, a
    request that must choose one, one refusal for everyone during speedhunts, the computed break lasting its own
    joker's length, which the server ends at its deadline."""
    short, long = 6, 15
    grant = {"memberId": game.member_id("anna"), "type": "break", "quantity": 1, "reason": "audit"}
    change = f"/game-sessions/{game.id}/jokers/change"
    # Without a default duration in the settings or a duration in the grant, no break joker is granted.
    assert "Set a default break duration" in api.refusal("POST", change, grant), "a grant needs a duration"
    for invalid in (0, 86401):
        api.request("POST", change, {**grant, "durationSeconds": invalid}, expected=400)
    api.request("POST", change, {**grant, "type": "hunterPositions", "durationSeconds": 10}, expected=400)
    # One joker each of two durations: inventories, receipts and the ledger keep them apart.
    game.change("anna", "break", 1, durationSeconds=short)
    game.change("anna", "break", 1, durationSeconds=long)
    held = [item for item in game.own_jokers("anna")["inventories"] if item["type"] == "break"]
    assert [item["durationSeconds"] for item in held] == [short, long], held
    assert all(item["granted"] == 1 and item["available"] == 1 for item in held), held
    overview = [item for item in api.request("GET", f"/game-sessions/{game.id}/jokers")["inventories"]
                if item["type"] == "break" and item["memberId"] == game.member_id("anna")]
    assert [item["durationSeconds"] for item in overview] == [short, long], overview
    grants = [entry["durationSeconds"] for entry in api.request("GET", f"/game-sessions/{game.id}/jokers/ledger")
              if entry["type"] == "break" and entry["kind"] == "grant"]
    assert sorted(grants) == [short, long], grants
    assert all(item["durationSeconds"] is None for item in game.own_jokers("anna")["inventories"]
               if item["type"] == "hunterPositions"), "an untimed joker has no duration"
    last = last_event_id(game)

    pause = {"type": "jokerBreak"}
    # While any speedhunt runs, the answer is the same whether it targets the requester or someone else.
    game.ping("anna", 1)
    on_self = refusal("/game-requests", pause, game.credentials["anna"])
    game.end_run("anna")
    game.ping("ben", 1)
    on_other = refusal("/game-requests", pause, game.credentials["anna"])
    game.end_run("ben")
    assert on_self == on_other == BREAK_UNAVAILABLE, (on_self, on_other)
    assert game.inventory("anna", "break", short)["reserved"] == 0, "a refused break reserves nothing"

    # With two durations held the request must choose one that has an available joker.
    creds = game.credentials["anna"]
    text = api.refusal("POST", "/game-requests", pause, credentials=creds)
    assert text == f"Choose a duration: {short} s, {long} s", repr(text)
    wrong = {**pause, "parameters": {"durationSeconds": 7}}
    assert api.refusal("POST", "/game-requests", wrong, credentials=creds) \
        == f"No break joker of this duration is available; choose {short} s, {long} s"
    api.request("POST", "/game-requests", {**pause, "parameters": {"durationSeconds": 0}}, credentials=creds,
                expected=400)
    assert all(item["reserved"] == 0 for item in game.own_jokers("anna")["inventories"] if item["type"] == "break")

    request = game.submit("anna", {**pause, "parameters": {"durationSeconds": long}})
    assert request["targetMemberId"] == game.member_id("anna") and request["type"] == "jokerBreak", request
    assert request["parameters"]["durationSeconds"] == long, request
    assert game.inventory("anna", "break", long)["reserved"] == 1
    assert game.inventory("anna", "break", short)["reserved"] == 0
    if tool_source:
        run_break_through_tool(tool_source, game, long)
        active = [item for item in api.request("GET", f"/game-sessions/{game.id}/jokers")["reservations"]
                  if item["type"] == "break" and item["status"] == "reserved"]
        assert not active, active
    else:
        game.claim(request["id"])
        game.succeed(request["id"], f"Your break runs for {long} s.",
                     operations=[{"type": "breakStarted", "requestId": request["id"]}])
    began = time.time()
    done = next(item for item in game.requests("anna") if item["id"] == request["id"])
    assert done["status"] == "succeeded", done
    inventory = game.inventory("anna", "break", long)
    assert inventory["used"] == 1 and inventory["reserved"] == 0 and inventory["available"] == 0, inventory
    assert game.inventory("anna", "break", short)["available"] == 1, "the other duration stays untouched"

    # The participant sees their own break and its deadline; hunters see who is on a break.
    own = game.status("anna")["status"]
    assert own["break"]["active"] and own["break"]["endsAt"], own
    # The break lasts its joker's duration, not any session setting (the Tool starts it with whole seconds).
    assert abs((_moment(own["break"]["endsAt"]) - _moment(own["break"]["startedAt"])).total_seconds() - long) <= 1, own
    assert "participants" not in own
    assert not game.status("ben")["status"]["break"]["active"], "a break is private to its owner"
    hunter_view = game.participant("hunter", "anna")
    assert hunter_view["break"]["active"], hunter_view
    ping = {"type": "speedhuntStaticPing", "targetMemberId": game.member_id("anna"),
            "baseRevision": hunter_view["speedhunt"]["revision"]}
    assert refusal("/game-requests", ping, game.credentials["hunter"]) == "This participant is on a break"
    assert refusal("/game-requests", pause, game.credentials["anna"]) == "You are already on a break"
    game.ping("anna", 1, expected=409)

    # The server ends the break at its deadline: hunters may act on the participant again. Ending, waiting, missing
    # and starting a planned break are no Tool operations any more.
    snapshot = api.request("GET", f"/game-sessions/{game.id}/snapshot")
    active = [item for item in snapshot["state"]["breaks"] if item["state"] == "active"]
    assert len(active) == 1, snapshot["state"]["breaks"]
    break_id = active[0]["id"]
    assert active[0]["durationSeconds"] == long, active[0]
    # A breakStarted names no deadline any more.
    game.effects(operations=[{"type": "breakStarted", "requestId": request["id"], "deadline": _iso(
        datetime.now(timezone.utc) + timedelta(minutes=1))}], expected=400)
    for operation in ({"type": "breakEnded", "breakId": break_id}, {"type": "breakWaiting", "breakId": break_id},
                      {"type": "breakMissed", "breakId": break_id}, {"type": "breakStarted", "breakId": break_id}):
        game.effects(operations=[operation], expected=400)
    deadline = time.time() + 40
    while time.time() < deadline and game.status("anna")["status"]["break"]["active"]:
        time.sleep(1)
    assert not game.status("anna")["status"]["break"]["active"]
    assert time.time() - began >= long - 3, "the break ended before its own length"
    ended = [item for item in break_events(game, last) if item["data"]["breakId"] == break_id]
    assert [item["data"]["type"] for item in ended] == ["ended"], ended
    assert ended[0]["data"]["endReason"] == "deadline" and ended[0]["data"]["memberId"] == game.member_id("anna")
    assert ended[0]["message"] == "The break of Anna ended (time is up).", ended[0]
    resumed = game.submit("hunter", {**ping, "baseRevision": game.revision("anna")})
    api.request("POST", f"/game-requests/{resumed['id']}/cancel", {}, credentials=game.credentials["hunter"])

    # The remaining joker is of the other duration: a request without a duration takes it (the only one held with
    # an available joker), and that break ends after its own, shorter length.
    last = last_event_id(game)
    request = game.submit("anna", pause)
    assert request["parameters"]["durationSeconds"] == short, request
    game.claim(request["id"])
    game.succeed(request["id"], f"Your break runs for {short} s.",
                 operations=[{"type": "breakStarted", "requestId": request["id"]}])
    began = time.time()
    own = game.status("anna")["status"]["break"]
    assert own["active"] and abs((_moment(own["endsAt"]) - _moment(own["startedAt"])).total_seconds() - short) <= 1, own
    deadline = time.time() + 30
    while time.time() < deadline and game.status("anna")["status"]["break"]["active"]:
        time.sleep(0.5)
    assert not game.status("anna")["status"]["break"]["active"]
    assert short - 3 <= time.time() - began < long, "the short break must end after its own length"
    assert [item["data"]["type"] for item in break_events(game, last)] == ["ended"]
    for duration in (short, long):
        assert game.ledger("break", duration)[:3] == ["use", "reserve", "grant"], game.ledger("break", duration)
        assert game.inventory("anna", "break", duration)["used"] == 1

    # A revocation names the duration once several are held with unused jokers.
    game.change("anna", "break", 1, durationSeconds=short)
    game.change("anna", "break", 1, durationSeconds=long)
    assert api.refusal("POST", change, {**grant, "quantity": -1}) \
        == f"Choose the duration to revoke: {short} s, {long} s"
    game.change("anna", "break", -1, durationSeconds=short)
    game.change("anna", "break", -1, durationSeconds=long)
    assert all(item["available"] == 0 for item in game.own_jokers("anna")["inventories"] if item["type"] == "break")
    # The default duration of the settings only fills a grant that names none.
    api.config(game.id, {"pings_per_speedhunt": 4, "break_duration_minutes": 15})
    audit_planned_breaks(game, tool_source)


def audit_planned_breaks(game, tool_source=None):
    """Planned breaks: accepted during a speedhunt, private, never overlapping, cancelled, started or missed."""
    plan_endpoint = f"/game-sessions/{game.id}/jokers/breaks"
    game.change("anna", "break", 1)
    game.ping("ben", 1)
    later = datetime.now(timezone.utc).replace(microsecond=0) + timedelta(hours=1)
    planned = {"type": "jokerBreak", "parameters": {"startsAt": _iso(later)}}

    def plans():
        return game.status("anna")["status"]["plannedBreaks"]

    # While a speedhunt runs a break that starts now is refused for everyone, but a planned one is accepted.
    assert refusal("/game-requests", {"type": "jokerBreak"}, game.credentials["anna"]) == BREAK_UNAVAILABLE
    request = game.submit("anna", planned)
    assert request["parameters"]["startsAt"] == _iso(later), request
    game.claim(request["id"])
    game.succeed(request["id"], "Your break is planned.")
    planned_breaks = plans()
    assert len(planned_breaks) == 1 and planned_breaks[0]["startsAt"] == _iso(later), planned_breaks
    assert planned_breaks[0]["state"] == "planned" and planned_breaks[0]["plannedBy"] == "participant"
    # The plan carries its joker's own duration (the default of the settings filled the grant).
    assert planned_breaks[0]["durationSeconds"] == 900, planned_breaks
    inventory = game.inventory("anna", "break", 900)
    assert inventory["reserved"] == 1 and inventory["available"] == 0, inventory
    # Private: hunters and other players see neither the plan nor the request.
    for key in ("hunter", "ben", "spectator"):
        assert _iso(later) not in json.dumps(game.status(key)), key
        assert all(item["type"] != "jokerBreak" for item in game.requests(key))
    # Breaks of one participant never overlap, each by its own duration. The server resolves the duration first, so a
    # second joker is held while the overlap is probed (and taken back).
    game.change("anna", "break", 1, durationSeconds=900)
    overlapping = {"type": "jokerBreak", "parameters": {"startsAt": _iso(later + timedelta(minutes=5))}}
    assert refusal("/game-requests", overlapping, game.credentials["anna"]).startswith("This break would overlap")
    after = {"type": "jokerBreak", "parameters": {"startsAt": _iso(later + timedelta(minutes=16))}}
    probe = game.submit("anna", after)
    assert probe["parameters"]["durationSeconds"] == 900, "a break 16 min later does not overlap one of 15 min"
    api.request("POST", f"/game-requests/{probe['id']}/cancel", {}, credentials=game.credentials["anna"])
    game.change("anna", "break", -1, durationSeconds=900)
    reservation = planned_breaks[0]["reservationId"]
    assert api.request("POST", f"/game-jokers/reservations/{reservation}/cancel", {},
                       credentials=game.credentials["anna"])["status"] == "released"
    assert plans() == [] and game.inventory("anna", "break", 900)["available"] == 1

    # An operator plans breaks: with the available joker, then beyond the allocation only when confirmed.
    first = api.request("POST", plan_endpoint, {"memberId": game.member_id("anna"), "startsAt": _iso(later)})
    api.request("POST", plan_endpoint, {"memberId": game.member_id("anna"),
                                        "startsAt": _iso(later + timedelta(minutes=5)), "overAllocate": True},
                expected=409)
    second_start = later + timedelta(hours=1)
    api.request("POST", plan_endpoint, {"memberId": game.member_id("anna"), "startsAt": _iso(second_start)},
                expected=409)
    # Beyond the allocation the operator picks any duration (here 20 min, not the default 15).
    second = api.request("POST", plan_endpoint, {"memberId": game.member_id("anna"),
                                                 "startsAt": _iso(second_start), "overAllocate": True,
                                                 "durationSeconds": 1200})
    # A member's fenced write answers 403: a failed lease check tells only administrators about the lease.
    api.request("POST", plan_endpoint, {"memberId": game.member_id("anna"), "startsAt": _iso(later)},
                credentials=game.credentials["anna"], expected=403)
    by_start = {item["startsAt"]: item for item in plans()}
    assert set(by_start) == {_iso(later), _iso(second_start)}, by_start
    assert all(item["plannedBy"] == "operator" for item in by_start.values())
    assert (by_start[_iso(later)]["durationSeconds"], by_start[_iso(second_start)]["durationSeconds"]) == (900, 1200), \
        by_start
    first_break, second_break = by_start[_iso(later)]["breakId"], by_start[_iso(second_start)]["breakId"]
    assert first and second
    # API 16: an operator changes a planned break's length, counted from its planned start; its joker stays as it is.
    breaks = f"/game-sessions/{game.id}/jokers/breaks"
    changed = api.request("POST", f"{breaks}/{first_break}/duration", {"durationSeconds": 1800})
    assert changed["id"] == first_break and changed["state"] == "planned" and changed["durationSeconds"] == 1800, \
        changed
    assert {item["breakId"]: item["durationSeconds"] for item in plans()}[first_break] == 1800
    overview = api.request("GET", f"/game-sessions/{game.id}/jokers")
    held = next(item for item in overview["reservations"] if (item.get("plannedBreak") or {}).get("breakId")
                == first_break)
    assert held["durationSeconds"] == 900 and held["plannedBreak"]["durationSeconds"] == 1800, held
    assert game.inventory("anna", "break", 900)["reserved"] == 1
    # Still never overlapping: 61 min from the first start reaches the second plan.
    assert refusal(f"{breaks}/{first_break}/duration", {"durationSeconds": 3660}).startswith(
        "This break would overlap")
    refusal(f"{breaks}/{first_break}/duration", {"durationSeconds": 0}, expected=400)
    refusal(f"{breaks}/{first_break}/duration", {}, expected=400)
    assert refusal(f"{breaks}/{first_break}/stop", {}).endswith("has not started; cancel it instead")
    refusal(f"{breaks}/{first_break + 100000}/stop", {}, expected=404)
    # Operator plans cannot be cancelled by the participant (no reservation of their own request).
    # The operator cancels both (the server starts, waits and misses planned breaks: audit_break_timers).
    game.end_run("ben")
    for break_id in (first_break, second_break):
        game.effects(operations=[{"type": "breakCancelled", "breakId": break_id,
                                  "detail": "Cancelled by the operator"}])
    game.effects(operations=[{"type": "breakCancelled", "breakId": first_break}], expected=409)
    assert plans() == []
    inventory = game.inventory("anna", "break", 900)
    assert inventory["reserved"] == 0 and inventory["overAllocated"] == 0, inventory
    assert refusal(f"{breaks}/{first_break}/duration", {"durationSeconds": 600}).endswith("was cancelled")

    # API 16: a running break gets a new length from its start, then an operator stops it; its joker stays used.
    last = last_event_id(game)
    used = inventory["used"]
    request = game.submit("anna", {"type": "jokerBreak"})
    game.claim(request["id"])
    running = game.succeed(request["id"], "Your break runs.", operations=[
        {"type": "breakStarted", "requestId": request["id"]}])["operations"][0]["id"]
    changed = api.request("POST", f"{breaks}/{running}/duration", {"durationSeconds": 1200})
    assert changed["state"] == "active" and changed["durationSeconds"] == 1200, changed
    assert (_moment(changed["deadline"]) - _moment(changed["startedAt"])).total_seconds() == 1200, changed
    own = game.status("anna")["status"]["break"]
    assert own["active"] and _moment(own["endsAt"]) == _moment(changed["deadline"]), own
    stopped = api.request("POST", f"{breaks}/{running}/stop", {})
    assert stopped["state"] == "ended" and stopped["endedAt"] is not None, stopped
    assert not game.status("anna")["status"]["break"]["active"]
    assert refusal(f"{breaks}/{running}/stop", {}).endswith("has already ended")
    assert refusal(f"{breaks}/{running}/duration", {"durationSeconds": 1800}).endswith("has already ended")
    assert game.inventory("anna", "break", 900)["used"] == used + 1
    events = [item["data"] for item in break_events(game, last) if item["data"]["breakId"] == running]
    assert [(item["type"], item.get("endReason")) for item in events] == [("durationChanged", None),
                                                                         ("ended", "stopped")], events
    assert events[0]["previousDurationSeconds"] == 900 and events[0]["durationSeconds"] == 1200, events
    if tool_source:
        sys.path.insert(0, tool_source)
        from traccar_game_manager.application.game_actions.planned_breaks import planned_breaks as tool_plans
        assert tool_plans(api.request("GET", f"/game-sessions/{game.id}/jokers")) == {}
    game.reconcile()


def audit_break_timers(game):
    """The server runs break timers while no Tool holds the lease: a break ends at its deadline, a planned break waits
    while a speedhunt (a Live Ping) runs and starts with its full duration once it ended, each step a break event
    the Tool catches up on by ID."""
    api.config(game.id, {"pings_per_speedhunt": 4, "break_duration_minutes": 0.2})
    ben, sue = game.member_id("ben"), game.member_id("sue")
    game.change("ben", "break", 1)
    # Ben's joker takes the default duration (12 s); Sue's is granted a 9 s one, whatever the default is.
    game.change("sue", "break", 1, durationSeconds=9)
    # Dora's tracker never sends a position: her Live Ping reaches nobody and ends at its deadline.
    dora = game.add("dora", "player", "Dora")["id"]
    last = last_event_id(game)
    request = game.submit("ben", {"type": "jokerBreak"})
    game.claim(request["id"])
    started = game.succeed(request["id"], "Your break runs for 12 s.",
                           operations=[{"type": "breakStarted", "requestId": request["id"]}])
    ben_break = started["operations"][0]["id"]
    sue_start = datetime.now(timezone.utc).replace(microsecond=0) + timedelta(seconds=6)
    api.request("POST", f"/game-sessions/{game.id}/jokers/breaks", {"memberId": sue, "startsAt": _iso(sue_start)})
    assert game.status("sue")["status"]["plannedBreaks"][0]["durationSeconds"] == 9
    sue_break = next(item["breakId"] for item in game.status("sue")["status"]["plannedBreaks"])
    live = game.effects(operations=[{
        "type": "liveUploadStarted", "purpose": "speedhuntPing", "sourceMemberId": dora, "toHunters": True,
        "toPlayers": False, "toSupporters": False, "intervalSeconds": 2, "deadline": api.iso(seconds=16),
        "overAllocate": True}])["operations"][0]["id"]

    epoch = api.CONTROLLER["epoch"]
    api.release_controller()
    try:
        assert not api.request("GET", "/game-controller")["active"]
        deadline = time.time() + 60
        events = []
        while time.time() < deadline:
            events = break_events(game, last)
            if any(item["data"]["breakId"] == sue_break and item["data"]["type"] == "ended" for item in events):
                break
            time.sleep(1)
        by_break = {}
        for item in events:
            by_break.setdefault(item["data"]["breakId"], []).append(item["data"])
        assert [item["type"] for item in by_break.get(ben_break, ())] == ["ended"], by_break
        assert [item["type"] for item in by_break.get(sue_break, ())] == ["waiting", "started", "ended"], by_break
        waiting, start, end = by_break[sue_break]
        assert waiting["reason"] == "speedhunt" and waiting["plannedStart"] == _iso(sue_start), waiting
        assert start["waited"] is True and start["late"] is False and start["plannedBy"] == "operator", start
        live_end = next(item for item in api.request("GET", f"/game-sessions/{game.id}/logs?events=true&after="
                                                            f"{last}")["items"]
                        if item["data"].get("liveUploadId") == live and item["data"]["type"] == "ended")
        assert live_end["data"]["endReason"] == "deadline" and not live_end["data"].get("runCompleted"), live_end
        assert start["startedAt"] >= live_end["occurredAt"][:19], (start, live_end)
        length = (datetime.fromisoformat(start["deadline"].replace("Z", "+00:00"))
                  - datetime.fromisoformat(start["startedAt"].replace("Z", "+00:00"))).total_seconds()
        assert length == 9, start
        assert end["endReason"] == "deadline", end
        assert game.inventory("sue", "break", 9)["used"] == 1 and game.inventory("ben", "break", 12)["used"] == 1
    finally:
        api.acquire_controller(resume=epoch)
    assert api.CONTROLLER["epoch"] == epoch + 1
    api.config(game.id, {"pings_per_speedhunt": 4, "break_duration_minutes": 15})
    api.request("POST", f"/game-sessions/{game.id}/members/{dora}/retire", {})
    game.reconcile()


def audit_mirror_only_access(game):
    """With break or fake jokers in the session, hunters never get real participant trackers."""
    fixtures = game.fixtures
    parent = fixtures.group(api.PREFIX + "-real-parent")
    real = api.request("POST", "/groups", {"name": api.PREFIX + "-real", "groupId": parent["id"]})
    fixtures.groups.insert(0, real["id"])
    view = fixtures.group(api.PREFIX + "-hunter-view")
    tracker = game.trackers["anna"]
    hunter_id, player_id = game.users["hunter"]["id"], game.users["ben"]["id"]
    device = api.request("GET", f"/devices/{tracker['id']}")
    second_user, _ = fixtures.account(api.PREFIX + "-hunter2")
    try:
        api.request("PUT", f"/devices/{tracker['id']}", {**device, "groupId": real["id"]})
        # Direct access, access inherited from a parent group, and moves into a group a hunter sees are refused.
        api.request("POST", "/permissions", {"userId": hunter_id, "deviceId": tracker["id"]}, expected=422)
        api.request("POST", "/permissions", {"UserId": hunter_id, "DeviceId": tracker["id"]}, expected=422)
        api.request("POST", "/permissions/bulk", [{"USERID": str(hunter_id), "DEVICEID": str(tracker["id"])}],
                    expected=422)
        api.request("POST", "/permissions", {"userId": hunter_id, "groupId": parent["id"]}, expected=422)
        api.request("POST", "/permissions", {"userId": hunter_id, "groupId": view["id"]}, expected=204)
        group = api.request("GET", f"/groups/{real['id']}")
        api.request("PUT", f"/groups/{real['id']}", {**group, "groupId": view["id"]}, expected=422)
        api.request("PUT", f"/devices/{tracker['id']}", {**device, "groupId": view["id"]}, expected=422)
        # Other members keep their real access.
        api.request("POST", "/permissions", {"userId": player_id, "groupId": parent["id"]}, expected=204)
        api.request("DELETE", "/permissions", {"userId": player_id, "groupId": parent["id"]}, expected=204)

        # Access granted behind the server's back blocks new break jokers and bindings that add a hunter with it.
        api.sql(f"INSERT INTO tc_user_device(userid,deviceid) VALUES({hunter_id},{tracker['id']});")
        refusal(f"/game-sessions/{game.id}/jokers/change", {
            "memberId": game.member_id("anna"), "type": "break", "quantity": 1})
        refusal(f"/game-sessions/{game.id}/jokers/change", {
            "memberId": game.member_id("anna"), "type": "fakePing", "quantity": 1})
        game.change("anna", "hunterPositions", 1)
        game.change("anna", "hunterPositions", -1)
        api.sql(f"INSERT INTO tc_user_device(userid,deviceid) VALUES({second_user['id']},{tracker['id']});")
        hunter2 = api.plan(game.id, "hunter", "Hunter 2")
        api.bind_account(game.id, hunter2["id"], second_user["id"], expected=422)
        assert api.member(game.id, hunter2["id"])["userId"] is None, "a refused binding changes nothing"
        api.request("POST", f"/game-sessions/{game.id}/members/{hunter2['id']}/retire", {})
    finally:
        api.sql(f"DELETE FROM tc_user_device WHERE userid IN ({hunter_id},{second_user['id']}) "
                f"AND deviceid={tracker['id']};")
        api.request("PUT", f"/devices/{tracker['id']}", {**device, "groupId": 0})


def audit_timetable_fakes(game):
    """Timetable fakes: eligible pings, plans private to their owner, released when their ping moves, no longer
    reaches the hunters or is cancelled, and by their owner."""
    game.change("anna", "fakePing", 3)
    base = (datetime.now(timezone.utc) + timedelta(hours=1)).replace(second=0, microsecond=0)
    anna, ben = game.member_id("anna"), game.member_id("ben")
    cells = {anna: ["p", "2H", "b", "47.1,8.5|2H", "2P2H"], ben: ["p", "2H"]}
    timetable = f"/game-sessions/{game.id}/timetable"
    changes = columns(game.id, anna, ben)
    for index in range(5):
        changes.append({"type": "addSlot", "key": f"row{index}", "scheduledAt": _iso(base + timedelta(minutes=10 * index)),
                        "cells": {str(member): row[index] for member, row in cells.items() if index < len(row)}})
    slots = timetable_changes(game.id, changes)["slots"]
    ids = timetable_entries(game.id)

    def arm(entry_id, expected=200):
        request = game.submit("anna", {"type": "jokerFakePing", "parameters": {
            "entryId": entry_id, "latitude": PRIVATE_LATITUDE, "longitude": 8.5}}, expected=expected)
        if expected != 200:
            return None
        game.claim(request["id"])
        game.succeed(request["id"], "Your fake ping is armed.")
        return next(item["reservationId"] for item in game.status("anna")["status"]["fakes"]
                    if item.get("entryId") == entry_id)

    own = game.own_jokers("anna")["timetableEntries"]
    # p cells and hunter target codes reach the hunters; an operator coordinate is not the player's to fake.
    assert {item["entryId"] for item in own} == {ids[(anna, "p")], ids[(anna, "2H")], ids[(anna, "2P2H")]}, own
    game.submit("anna", {"type": "jokerFakePing", "parameters": {"entryId": ids[(anna, "47.1,8.5|2H")],
                                                                  "latitude": 47, "longitude": 8}}, expected=409)
    game.submit("anna", {"type": "jokerFakePing", "parameters": {"entryId": ids[(anna, "b")],
                                                                  "latitude": 47, "longitude": 8}}, expected=409)
    game.submit("anna", {"type": "jokerFakePing", "parameters": {"entryId": ids[(ben, "p")],
                                                                  "latitude": 47, "longitude": 8}}, expected=400)
    first = arm(ids[(anna, "p")])
    game.submit("anna", {"type": "jokerFakePing", "parameters": {"entryId": ids[(anna, "p")],
                                                                  "latitude": 47, "longitude": 8}}, expected=409)
    # Spectators hold no jokers (403); the others read their own; the operators' timetable names the fake.
    api.request("GET", "/game-jokers", credentials=game.credentials["spectator"], expected=403)
    for key in ("ben", "hunter", "spectator"):
        text = json.dumps([game.status(key), game.own_jokers(key) if key != "spectator" else None,
                           game.requests(key), api.request("GET", "/game-timetable",
                                                           credentials=game.credentials[key])])
        assert str(PRIVATE_LATITUDE) not in text, f"Anna's fake plan leaked to {key}"
    armed = [entry for slot in api.request("GET", timetable)["slots"] for entry in slot["entries"]
             if entry.get("fakeReservationId")]
    assert [(entry["id"], entry["fakeReservationId"]) for entry in armed] == [(ids[(anna, "p")], first)], armed
    # The operators' read derives the joker's effect (API 12): the hunters get the fake, the others the real ping.
    effect = armed[0]["effect"]
    assert effect["fakeJoker"] == {"reservationId": first, "latitude": PRIVATE_LATITUDE, "longitude": 8.5}, effect
    assert (effect["real"], effect["fake"], effect["withheld"], effect["break"]) == (
        ["players", "supporters"], ["hunters"], [], None), effect
    assert armed[0]["content"] == "p", armed
    # A move releases the fake; so does content that no longer reaches the hunters, and the owner's cancellation.
    timetable_changes(game.id, [{"type": "moveSlot", "slotId": slots["row0"],
                                 "scheduledAt": _iso(base + timedelta(minutes=5))}])
    second = arm(ids[(anna, "2H")])
    timetable_changes(game.id, [{"type": "setCell", "slotId": slots["row1"], "memberId": anna, "content": "b"}])
    third = arm(ids[(anna, "2P2H")])
    assert api.request("POST", f"/game-jokers/reservations/{third}/cancel", {},
                       credentials=game.credentials["anna"])["status"] == "released"
    ledger = api.request("GET", f"/game-sessions/{game.id}/jokers/ledger")
    released = {entry["reservationId"] for entry in ledger if entry["kind"] == "release"}
    assert {first, second, third} <= released, ledger
    inventory = game.inventory("anna", "fakePing")
    assert inventory["used"] == 0 and inventory["reserved"] == 0 and inventory["available"] == 3, inventory
    # The guarded positions and fake operations of the Tool-run timetable are gone.
    mirror = game.mirrors["anna"]
    game.effects(operations=[{"type": "fakeUsed", "reservationId": first}], expected=400)
    game.effects(positions=[{"deviceId": mirror["id"], "latitude": 1, "longitude": 1, "fakeReservationId": first,
                             "fallbackLatitude": 47.3, "fallbackLongitude": 8.3}], expected=400)  # no positions at all
    timetable_changes(game.id, [{"type": "removeSlot", "slotId": slot} for slot in slots.values()])
    game.reconcile()


def report_fix(device, latitude, longitude, fix_time=None):
    """Uploads a tracker position through the OsmAnd port and waits until the server holds it as the latest."""
    extra = {"timestamp": fix_time.isoformat()} if fix_time is not None else {}
    api.upload(device["uniqueId"], latitude, longitude, **extra)
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        latest = api.request("GET", f"/positions?deviceId={device['id']}")
        if latest and latest[-1]["latitude"] == latitude:
            return latest[-1]
        time.sleep(0.2)
    raise AssertionError(f"Position {latitude} of {device['uniqueId']} was not stored")


def wait_until(moment):
    delay = (moment - datetime.now(timezone.utc)).total_seconds()
    if delay > 0:
        time.sleep(delay)


def audit_timetable_execution(game):
    """The server runs the timetable: a slot due while no Tool holds the lease is executed on time, the armed fake
    reaches the hunters' mirror and is used, every outcome is an execution event the Tool catches up on by ID, and
    the timetable switches itself off when no slot is left."""
    state = api.request("GET", f"/game-sessions/{game.id}/state")
    assert state["state"] == "running", state
    anna, ben, sue = game.member_id("anna"), game.member_id("ben"), game.member_id("sue")
    timetable = f"/game-sessions/{game.id}/timetable"
    game.change("anna", "fakePing", 1)
    used = game.inventory("anna", "fakePing")["used"]
    due = datetime.now(timezone.utc).replace(microsecond=0) + timedelta(seconds=40)
    stale = [{"type": "removeSlot", "slotId": slot["id"]} for slot in api.request("GET", timetable)["slots"]
             if slot["state"] == "scheduled"]
    result = timetable_changes(game.id, stale + columns(game.id, anna, ben, sue) + [
        {"type": "addSlot", "key": "due", "scheduledAt": _iso(due),
         "cells": {str(anna): "2H", str(ben): "2h", str(sue): " "}}])
    slot_id = result["slots"]["due"]
    entry = next(item for slot in api.request("GET", timetable)["slots"] if slot["id"] == slot_id
                 for item in slot["entries"] if item["memberId"] == anna)
    request = game.submit("anna", {"type": "jokerFakePing", "parameters": {
        "entryId": entry["id"], "latitude": PRIVATE_LATITUDE, "longitude": 8.5}})
    game.claim(request["id"])
    game.succeed(request["id"], "Your fake ping is armed.")
    last = api.request("GET", timetable)["execution"]["lastEventId"]
    assert not api.request("GET", timetable)["execution"]["enabled"]
    assert api.request("PUT", f"{timetable}/execution", {"enabled": True})["enabled"]

    # The Tool drops out before the slot is due: no lease is held while it runs.
    epoch = api.CONTROLLER["epoch"]
    api.release_controller()
    try:
        assert not api.request("GET", "/game-controller")["active"]
        wait_until(due - timedelta(seconds=15))
        for key, latitude in (("anna", 46.95), ("ben", 46.96)):
            api.upload(game.trackers[key]["uniqueId"], latitude, 7.45)
        deadline = time.time() + 75
        while time.time() < deadline:
            read = api.request("GET", timetable)
            if not read["execution"]["enabled"]:
                break
            time.sleep(1)
        slot = next(item for item in read["slots"] if item["id"] == slot_id)
        assert slot["state"] == "done", slot
        outcomes = {item["memberId"]: (item["status"], item.get("reason")) for item in slot["entries"]}
        assert outcomes == {anna: ("sent", None), ben: ("sent", None)}, outcomes  # Sue's blank cell is no cell
        # The hunters received Anna's fake, never her real position; Ben's real position.
        hunters = api.request("GET", f"/positions?deviceId={game.mirrors['anna']['id']}")
        assert [item["latitude"] for item in hunters] == [PRIVATE_LATITUDE], hunters
        assert api.request("GET", f"/positions?deviceId={game.mirrors['ben']['id']}")[0]["latitude"] == 46.96
        events = api.request("GET", f"/game-sessions/{game.id}/logs?events=true&after={last}")["items"]
        timetable_events = [item for item in events if item["category"] == "timetable"]
        assert [item["data"]["type"] for item in timetable_events] == [
            "execution", "slotStarted", "ping", "ping", "slotFinished", "execution"], timetable_events
        assert [item["data"].get("state") for item in timetable_events if item["data"]["type"] == "execution"] \
            == ["on", "completed"], timetable_events
        pings = {item["data"]["memberId"]: item["data"] for item in timetable_events
                 if item["data"]["type"] == "ping"}
        assert pings[anna]["fake"]["status"] == "consumed" and pings[anna]["delaySeconds"] < 10, pings[anna]
        assert pings[ben]["content"] == "2H" and not pings[ben]["position"]["stale"], pings[ben]
        assert read["execution"]["lastEventId"] == events[-1]["id"], read["execution"]
    finally:
        api.acquire_controller(resume=epoch)
    assert api.CONTROLLER["epoch"] == epoch + 1
    assert game.inventory("anna", "fakePing")["used"] == used + 1
    game.reconcile()


def positions_since(device_id, since):
    """Every position of a device from ``since`` on, oldest first."""
    return api.request("GET", f"/positions?deviceId={device_id}&from={_iso(since)}"
                              f"&to={_iso(datetime.now(timezone.utc) + timedelta(minutes=1))}")


def audit_live_uploads(game):
    """The server runs live uploads and relays: a manual live upload and a live hunter relay keep running while no
    Tool holds the lease, the relay uses its joker with its first tick that delivers, hunters keep seeing the live
    share, each step is a live or relay execution event the Tool catches up on, and the stops end them."""
    anna, ben = game.member_id("anna"), game.member_id("ben")
    relay_mirror = game.relay_mirror("ben")
    game.change("ben", "hunterPositions", 1)
    used = game.inventory("ben", "hunterPositions")["used"]
    last = api.request("GET", f"/game-sessions/{game.id}/timetable")["execution"]["lastEventId"] or 0
    since = datetime.now(timezone.utc) - timedelta(seconds=1)
    started = game.effects(operations=[
        {"type": "liveUploadStarted", "purpose": "manual", "sourceMemberId": anna, "toHunters": True,
         "toPlayers": False, "toSupporters": False, "intervalSeconds": 2, "deadline": api.iso(minutes=3),
         "reason": "Audit share"},
        {"type": "liveUploadStarted", "purpose": "hunterRelay", "recipientMemberId": ben, "toHunters": False,
         "toPlayers": False, "toSupporters": False, "intervalSeconds": 2, "useJoker": True}])
    live_id, relay_id = [item["id"] for item in started["operations"]]
    # Samples are the server's own ticks; a live ping is delivered by the server too.
    game.effects(expected=400, operations=[{"type": "liveUploadSample", "liveUploadId": live_id}])
    game.effects(expected=400, operations=[{"type": "pingDelivered", "targetMemberId": anna, "number": 1,
                                            "mode": "live", "source": "real", "liveUploadId": live_id}])

    # The Tool drops out: no lease is held while the uploads run.
    epoch = api.CONTROLLER["epoch"]
    api.release_controller()
    try:
        assert not api.request("GET", "/game-controller")["active"]
        api.upload(game.trackers["anna"]["uniqueId"], 46.91, 7.41)
        api.upload(game.trackers["hunter"]["uniqueId"], 46.92, 7.42)
        deadline = time.time() + 30
        while time.time() < deadline:
            shared = positions_since(game.mirrors["anna"]["id"], since)
            relayed = positions_since(relay_mirror["id"], since)
            # Wait for the uploaded fixes themselves: the first ticks may still share the previous fix while the
            # server processes the new one.
            if len(shared) >= 2 and shared[-1]["latitude"] == 46.91 and relayed \
                    and relayed[-1]["latitude"] == 46.92:
                break
            time.sleep(1)
        assert len(shared) >= 2 and shared[-1]["latitude"] == 46.91, shared
        assert relayed and relayed[-1]["latitude"] == 46.92, relayed
        assert game.inventory("ben", "hunterPositions")["used"] == used + 1
        shares = game.status("hunter")["status"]["liveShares"]
        assert [(item["memberId"], item["reason"]) for item in shares] == [(anna, "Audit share")], shares
        # A new position goes out with the next tick, still without a lease; the joker is used once.
        api.upload(game.trackers["anna"]["uniqueId"], 46.93, 7.43)
        deadline = time.time() + 15
        while time.time() < deadline and positions_since(game.mirrors["anna"]["id"], since)[-1]["latitude"] != 46.93:
            time.sleep(1)
        assert positions_since(game.mirrors["anna"]["id"], since)[-1]["latitude"] == 46.93
        time.sleep(3)
        assert game.inventory("ben", "hunterPositions")["used"] == used + 1
    finally:
        api.acquire_controller(resume=epoch)
    assert api.CONTROLLER["epoch"] == epoch + 1
    game.effects(operations=[{"type": "liveUploadEnded", "liveUploadId": live_id, "endReason": "stopped"},
                             {"type": "liveUploadEnded", "liveUploadId": relay_id, "endReason": "stopped"}])
    state = api.request("GET", f"/game-sessions/{game.id}/snapshot")["state"]
    rows = {item["id"]: item for item in state["liveUploads"]}
    assert rows[live_id]["state"] == "ended" and rows[live_id]["endReason"] == "stopped", rows[live_id]
    assert rows[relay_id]["reservationId"] and rows[relay_id]["lastSampleAt"], rows[relay_id]
    assert "controllerEpoch" not in rows[live_id], rows[live_id]
    events = api.request("GET", f"/game-sessions/{game.id}/logs?events=true&after={last}")["items"]
    live = [item["data"]["type"] for item in events if item["data"].get("liveUploadId") == live_id]
    relay = [item for item in events if item["data"].get("liveUploadId") == relay_id]
    assert live[0] == "started" and live[-1] == "ended" and "sample" in live, live
    assert all(item["category"] == "relay" for item in relay), relay
    sample = next(item["data"] for item in relay if item["data"]["type"] == "sample")
    assert sample["joker"]["overAllocated"] is False and sample["hunters"] >= 1, sample
    assert relay[-1]["data"]["type"] == "ended" and relay[-1]["data"]["jokerUsed"] is True, relay[-1]
    assert not game.status("hunter")["status"]["liveShares"]
    game.reconcile()


def audit_speedhunt_fakes(game):
    """Speedhunt fakes: armed for the next run, bound at its first ping, applied to the hunters' mirror, private."""
    game.change("anna", "fakePing", 1)
    game.change("ben", "fakePing", 1)
    before = {key: game.inventory(key, "fakePing") for key in ("anna", "ben")}

    def arm(key, latitude, **parameters):
        request = game.submit(key, {"type": "jokerFakePing", "parameters": {
            "pingNumber": 2, "latitude": latitude, "longitude": 8.5, **parameters}})
        game.claim(request["id"])
        game.succeed(request["id"], "Your fake is armed.")
        return next(item for item in game.status(key)["status"]["fakes"] if item["use"] == "speedhunt")

    game.submit("anna", {"type": "jokerFakePing", "parameters": {"pingNumber": 5, "latitude": 1, "longitude": 1}},
                expected=409)
    anna_fake = arm("anna", PRIVATE_LATITUDE)
    ben_fake = arm("ben", 46.5)
    game.submit("anna", {"type": "jokerFakePing", "parameters": {"pingNumber": 3, "latitude": 1, "longitude": 1}},
                expected=409)
    # The run's first ping binds every armed speedhunt fake (both owners alike); ping 2 delivers the target's fake.
    sockets = [game.fixtures.socket(game.credentials[key]) for key in ("anna", "ben")]
    for socket in sockets:
        api.drain(socket)
    started = game.ping("anna", 1)
    announced = [sorted(set(api.invalidations(socket))) for socket in sockets]
    assert announced[0] == announced[1] and "game-jokers" in announced[0], announced
    assert {item["reservationId"]: item["status"] for item in started["fakes"]} == {
        anna_fake["reservationId"]: "bound", ben_fake["reservationId"]: "bound"}, started
    for key in ("anna", "ben"):
        assert all(item["use"] != "speedhunt" for item in game.status(key)["status"]["fakes"]), key
        bound = [item for item in game.own_jokers(key)["reservations"] if (item.get("fake") or {}).get("bound")]
        assert len(bound) == 1 and "boundRunId" not in bound[0]["fake"], bound
    # Ping 2 is a static ping intent: the server reads Anna's real position and gives her hunters' mirror her fake.
    report_fix(game.trackers["anna"], 47.0, 8.0)
    anna = game.member_id("anna")
    delivered = game.effects(pings=[{
        "path": "speedhunt", "sourceMemberId": anna, "audiences": ["hunters"],
        "onDelivered": {"operations": [{"type": "pingDelivered", "targetMemberId": anna, "number": 2,
                                        "mode": "static", "source": "real"}]},
        "onNotDelivered": {"operations": [{"type": "pingFailed", "targetMemberId": anna}]}}])["pings"][0]
    assert delivered["operations"][0]["source"] == "jokerFake", delivered
    position = api.request("GET", f"/positions?id={delivered['positions'][0]['positionId']}")[0]
    assert position["latitude"] == PRIVATE_LATITUDE, position
    for key in ("hunter", "spectator", "ben", "anna"):
        assert "jokerFake" not in json.dumps(game.status(key)), "the ping source stays with the operators"
    game.end_run("anna")
    # A bound fake is never refunded, also for the owner who was not the target.
    for key in ("anna", "ben"):
        inventory = game.inventory(key, "fakePing")
        assert inventory["available"] == before[key]["available"] - 1, (key, before[key], inventory)
        assert inventory["used"] + inventory["reserved"] == before[key]["used"] + before[key]["reserved"] + 1
    game.reconcile()


def audit_retired_target(game):
    """Retiring a speedhunt's target ends its run, the requests on it and its live uploads; nothing waits for it."""
    zoe = game.add("zoe", "player", "Zoe")
    game.change("ben", "break", 1)
    game.ping("zoe", 1, overAllocate=True)
    game.effects(operations=[{"type": "liveUploadStarted", "purpose": "manual", "sourceMemberId": zoe["id"],
                              "toHunters": True, "toPlayers": False, "toSupporters": False, "intervalSeconds": 15,
                              "deadline": api.iso(minutes=5), "reason": "audit"}])
    pending = game.submit("hunter", {"type": "speedhuntStaticPing", "targetMemberId": zoe["id"],
                                     "baseRevision": game.revision("zoe")})
    assert refusal("/game-requests", {"type": "jokerBreak"}, game.credentials["ben"]) == BREAK_UNAVAILABLE
    api.request("POST", f"/game-sessions/{game.id}/members/{zoe['id']}/retire", {})
    assert not game.status("ben")["status"]["speedhunt"]["active"]
    assert game.operator_request(pending["id"])["status"] == "expired"
    state = api.request("GET", f"/game-sessions/{game.id}/snapshot")["state"]
    run = next(item for item in state["runs"] if item["run"]["targetMemberId"] == zoe["id"])["run"] \
        if isinstance(state["runs"][0], dict) and "run" in state["runs"][0] else \
        next(item for item in state["runs"] if item["targetMemberId"] == zoe["id"])
    assert run["outcome"] == "terminated", run
    assert all(item["state"] != "active" for item in state["liveUploads"] if item["sourceMemberId"] == zoe["id"])
    request = game.submit("ben", {"type": "jokerBreak"})
    api.request("POST", f"/game-requests/{request['id']}/cancel", {}, credentials=game.credentials["ben"])
    game.change("ben", "break", -1)
    game.reconcile()


def audit_control_changes(game):
    """A change of control ends no request; an executing one returns to approved; stopping the game ends them."""
    waiting = game.submit("hunter", {"type": "speedhuntTerminate", "targetMemberId": game.member_id("ben"),
                                     "baseRevision": game.revision("ben")}, expected=200)
    claimed = game.claim(waiting["id"])
    assert claimed["status"] == "executing", claimed
    epoch = api.CONTROLLER["epoch"]
    other = "audit-req-" + uuid4().hex[:16]
    api.request("POST", "/game-controller/takeover", {"instanceId": other, "label": "Other PC"}, epoch=False)
    returned = game.operator_request(waiting["id"])
    assert returned["status"] == "approved" and returned["epoch"] is None, returned
    assert game.status("hunter")["running"]
    # A recorded delivery is found under any epoch; an unknown one is 404.
    delivery = "audit-lookup-" + uuid4().hex
    api.request("GET", f"/game-sessions/{game.id}/effects/{delivery}", expected=404)
    api.request("POST", "/game-controller/release", {}, epoch=epoch + 1)
    api.acquire_controller()
    api.request("POST", f"/game-sessions/{game.id}/effects", {"deliveryId": delivery, "logs": [
        log_entry("audit-lookup", "Lookup")]})
    assert api.request("GET", f"/game-sessions/{game.id}/effects/{delivery}")["replayed"]
    # A test event reaches the log as an execution event.
    event = api.request("POST", f"/game-sessions/{game.id}/events/test", {"message": "Audit drill"}, epoch=False)
    assert event["category"] == "game" and event["data"]["type"] == "test", event
    after = api.request("GET", f"/game-sessions/{game.id}/logs?events=true&after={event['id'] - 1}")["items"]
    assert [item["id"] for item in after] == [event["id"]], after
    # Stopping the game ends the open requests; members cannot submit until it runs again.
    api.stop_game(game.id)
    ended = game.operator_request(waiting["id"])
    assert ended["status"] == "cancelled" and ended["message"] == "The game was stopped", ended
    assert not game.status("hunter")["running"]
    game.submit("hunter", {"type": "speedhuntTerminate", "targetMemberId": game.member_id("ben"),
                           "baseRevision": game.revision("ben")}, expected=409)
    api.execute(game.id)
    game.reconcile()


def audit_participant_privacy(fixtures):
    """Leakage between participants: own data only, nobody acts for another, nothing reveals a speedhunt target.

    Anna is the speedhunt target, Ben is not; both must see exactly the same thing apart from their own jokers.
    """
    game = Game(fixtures, "privacy", {"break_duration_minutes": 10, "pings_per_speedhunt": 4},
                [("hunter", "hunter", "Hunter"), ("anna", "player", "Anna"), ("ben", "player", "Ben"),
                 ("spectator", "spectator", "Spectator")])
    api.execute(game.id)
    game.change(None, "speedhunt", 3)
    for key in ("anna", "ben"):
        for joker in ("hunterPositions", "groupHunterPing", "break", "fakePing"):
            game.change(key, joker, 1)

    def arm(key, latitude):
        request = game.submit(key, {"type": "jokerFakePing", "parameters": {
            "pingNumber": 2, "latitude": latitude, "longitude": 8.5}})
        game.claim(request["id"])
        game.succeed(request["id"], "Your fake is armed.")
        return next(item["id"] for item in game.own_jokers(key)["reservations"] if item["armed"])

    anna, ben = game.credentials["anna"], game.credentials["ben"]
    anna_request = game.submit("anna", {"type": "jokerHunterPositions"})
    # Acting for another participant: jokers are always the requester's own.
    ben_request = game.submit("ben", {"type": "jokerHunterPositions", "targetMemberId": game.member_id("anna")})
    assert ben_request["targetMemberId"] == game.member_id("ben"), ben_request
    anna_fake = arm("anna", PRIVATE_LATITUDE)
    ben_own = game.own_jokers("ben")
    assert {item["memberId"] for item in ben_own["inventories"] + ben_own["reservations"]} \
        == {game.member_id("ben")}, ben_own
    assert str(PRIVATE_LATITUDE) not in json.dumps(ben_own), "another participant's fake plan leaked"
    assert anna_request["id"] not in {item["id"] for item in game.requests("ben")}
    ben_status = game.status("ben")
    assert "participants" not in ben_status["status"] and ben_status["status"]["fakes"] == [], ben_status
    assert str(PRIVATE_LATITUDE) not in json.dumps(ben_status)
    api.request("POST", f"/game-requests/{anna_request['id']}/cancel", {}, credentials=ben, expected=403)
    # Another owner's reservation is answered like one that does not exist: probing tells nothing.
    assert refusal(f"/game-jokers/reservations/{anna_fake}/cancel", {}, ben, 404) \
        == refusal(f"/game-jokers/reservations/{anna_fake + 1000000}/cancel", {}, ben, 404)
    assert any(item["id"] == anna_fake and item["armed"] for item in game.own_jokers("anna")["reservations"])
    assert next(item for item in game.requests("anna") if item["id"] == anna_request["id"])["status"] == "pending"
    hunter_view = json.dumps([game.status("hunter"), game.requests("hunter"), game.own_jokers("hunter")])
    assert str(PRIVATE_LATITUDE) not in hunter_view and '"fakes"' not in hunter_view \
        and "jokerHunterPositions" not in hunter_view, hunter_view
    for credentials, request in ((anna, anna_request), (ben, ben_request)):
        api.request("POST", f"/game-requests/{request['id']}/cancel", {}, credentials=credentials)
    arm("ben", 46.5)

    # Nothing tells Anna that a speedhunt targets her: not the status, a refusal, her jokers or the timing of what
    # the server announces.
    def own_views():
        return {key: (game.own_jokers(key), game.requests(key)) for key in ("anna", "ben")}

    def member_views():
        views = {}
        for key in ("anna", "ben"):
            view = game.status(key)
            view["status"].pop("fakes")
            views[key] = {name: value for name, value in view.items()
                          if name not in ("serverTime", "memberId", "number", "displayName")}
        return views

    before = own_views()
    sockets = [fixtures.socket(anna), fixtures.socket(ben)]
    for socket in sockets:
        api.drain(socket)
    revision = game.revision("anna")
    hunter_request = game.submit("hunter", {"type": "speedhuntStaticPing", "targetMemberId": game.member_id("anna"),
                                            "baseRevision": revision})
    announced = [sorted(set(api.invalidations(socket))) for socket in sockets]
    assert announced[0] == announced[1], announced
    assert hunter_request["id"] not in {item["id"] for item in game.requests("anna")}
    game.claim(hunter_request["id"])
    game.succeed(hunter_request["id"], "Ping 1 of 4 sent.", operations=[{
        "type": "pingDelivered", "targetMemberId": game.member_id("anna"), "number": 1, "mode": "static",
        "source": "real", "toHunters": True, "toPlayers": True, "toSupporters": True,
        "requestId": hunter_request["id"]}])
    announced = [sorted(set(api.invalidations(socket))) for socket in sockets]
    assert announced[0] == announced[1] and "game-status" in announced[0], announced
    views = member_views()
    # The anonymous speedhunt status and its hash are the same for the target and everyone else.
    assert views["anna"]["status"] == views["ben"]["status"] and views["anna"]["hash"] == views["ben"]["hash"], views
    assert views["anna"]["status"]["speedhunt"]["active"] is True, views
    after = own_views()
    for key in ("anna", "ben"):
        assert after[key][1] == before[key][1], "a participant's requests changed when a speedhunt started"
        bound = [item for item in after[key][0]["reservations"] if (item.get("fake") or {}).get("bound")]
        assert len(bound) == 1 and "boundRunId" not in bound[0]["fake"], bound
    assert refusal("/game-requests", {"type": "jokerBreak"}, anna) \
        == refusal("/game-requests", {"type": "jokerBreak"}, ben) == BREAK_UNAVAILABLE
    game.end_run("anna")
    views = member_views()
    assert views["anna"]["status"] == views["ben"]["status"] and views["anna"]["hash"] == views["ben"]["hash"]
    audit_timetable_privacy(game, sockets)


def audit_timetable_privacy(game, sockets):
    """Timetable pings: own fake-eligible pings for each player, every hunter-facing ping for hunters and
    spectators, without cell content, so an operator coordinate or a fake looks exactly like a real ping."""
    game.change("anna", "fakePing", 1)
    base = (datetime.now(timezone.utc) + timedelta(hours=1)).replace(second=0, microsecond=0)
    anna, ben = game.member_id("anna"), game.member_id("ben")
    cells = {anna: ["p", "2H", "b", "", "47.1,8.5|2H", "2P2S"], ben: ["p", "2H"]}
    changes = columns(game.id, anna, ben)
    for index in range(6):
        changes.append({"type": "addSlot", "key": f"row{index}", "scheduledAt": _iso(base + timedelta(minutes=10 * index)),
                        "cells": {str(member): row[index] for member, row in cells.items() if index < len(row)}})
    timetable_changes(game.id, changes)
    ids = timetable_entries(game.id)
    faked = ids[(anna, "p")]
    request = game.submit("anna", {"type": "jokerFakePing", "parameters": {
        "entryId": faked, "latitude": PRIVATE_LATITUDE, "longitude": 8.5}})
    game.claim(request["id"])
    game.succeed(request["id"], "Your fake ping is armed.")

    hunter_facing = {ids[(anna, cell)] for cell in ("p", "2H", "47.1,8.5|2H")} | {ids[(ben, cell)] for cell in ("p", "2H")}
    # Hunters see only the distinct times of the pings that reach them: no entry, participant or state.
    hunter_pings = api.request("GET", "/game-timetable", credentials=game.credentials["hunter"])
    facing_times = sorted({_iso(base + timedelta(minutes=10 * index)) for index in (0, 1, 4)})
    assert [item["scheduledAt"][:16] for item in hunter_pings] == [value[:16] for value in facing_times], \
        hunter_pings
    assert all(sorted(item) == ["scheduledAt"] for item in hunter_pings), hunter_pings
    # Spectators see each of those pings with its state; the faked ping, the operator's coordinate and a real
    # ping differ only in entry, time and member.
    spectator_pings = api.request("GET", "/game-timetable", credentials=game.credentials["spectator"])
    assert {item["entryId"] for item in spectator_pings} == hunter_facing, spectator_pings
    text = json.dumps([hunter_pings, spectator_pings])
    assert "47.1" not in text and str(PRIVATE_LATITUDE) not in text and "content" not in text, text
    assert all(sorted(item) == sorted(spectator_pings[0]) and item.get("fakeAllowed") is None
               and item["state"] == "scheduled" for item in spectator_pings), spectator_pings
    for key, expected in (("anna", [(ids[(anna, "p")], False), (ids[(anna, "2H")], True)]),
                          ("ben", [(ids[(ben, "p")], True), (ids[(ben, "2H")], True)])):
        own = api.request("GET", "/game-timetable", credentials=game.credentials[key])
        assert [(item["entryId"], item["fakeAllowed"]) for item in own] == expected, own
        assert {item["memberId"] for item in own} == {game.member_id(key)}, own

    # A timetable change is announced to every member alike, whoever's cells it touched.
    sockets.append(game.fixtures.socket(game.credentials["hunter"]))
    for socket in sockets:
        api.drain(socket, 0.5)
    slot = next(item["id"] for item in api.request("GET", f"/game-sessions/{game.id}/timetable")["slots"]
                if any(entry["id"] == ids[(ben, "2H")] for entry in item["entries"]))
    timetable_changes(game.id, [{"type": "setCell", "slotId": slot, "memberId": ben, "content": ""}])
    announced = [sorted(set(api.invalidations(socket))) for socket in sockets]
    assert all(item == announced[0] for item in announced) and "game-timetable" in announced[0], announced


# Traccar Tool against the server ------------------------------------------------------------------------------

def audit_one_off_pings(tool_source, game):
    """Phase 4: every one-off action the Tool takes is a ping intent built and read by the Tool's own services. A
    manual ping, a speedhunt static and operator-fake ping, a one-off relay with its joker, and a lost answer
    reconciled by lookup after a change of control, never sent twice."""
    sys.path.insert(0, tool_source)
    from types import SimpleNamespace
    import requests
    from traccar_game_manager.application.game_actions.relay import (
        HunterRelayActionService, HunterRelayRuntimeState)
    from traccar_game_manager.application.live_session.notifications import (
        create_game_alert, hunter_positions_received_message)
    from traccar_game_manager.application.tracking.manual import ManualUploadSelection, ManualUploadService
    from traccar_game_manager.application.tracking.pings import effects as ping_effects
    from traccar_game_manager.application.tracking.pings import participant_ping, ping_outcomes
    from traccar_game_manager.domain.game.log_wording import WordingContext, entry_from_row
    from traccar_game_manager.infrastructure.traccar.effects import EffectsDeliveryError, SessionEffects
    from traccar_game_manager.infrastructure.traccar.game_sessions import GameSessionApi

    # The privacy audit ran a game of its own; pings are execution, refused (409) while this game is stopped.
    api.execute(game.id)
    game.reconcile()
    client = tool_api(tool_source)
    deliveries = SessionEffects(client, game.id, epoch_provider=lambda: api.CONTROLLER["epoch"])
    clock = SimpleNamespace(now=lambda: datetime.now(timezone.utc))
    trackers = {game.trackers[key]["id"]: game.member_id(key) for key in game.trackers}
    logs = []
    context = WordingContext()

    def record(kind, title, detail="", **_fields):
        logs.append((kind, title, detail))

    sue, hunter = game.member_id("sue"), game.member_id("hunter")
    report_fix(game.trackers["sue"], 47.31, 8.31)
    report_fix(game.trackers["hunter"], 47.41, 8.41)

    # A manual ping: the server reads Sue's tracker; an operator coordinate for Ben needs no position.
    manual = ManualUploadService(
        clock, lambda pings: deliveries.deliver(pings=pings), members=trackers.get,
        prepare_targets=lambda _device: {"hunters": True, "players": False, "supporters": False},
        has_any_target=lambda _device, config: any(config.values()),
        record=record, wording=lambda: context)
    sue_device = {"id": game.trackers["sue"]["id"], "name": "Sue"}
    ben_device = {"id": game.trackers["ben"]["id"], "name": "Ben"}
    results = manual.upload([ManualUploadSelection(sue_device), ManualUploadSelection(ben_device, (46.71, 7.71))])
    assert [item.uploaded for item in results] == [True, True], logs
    assert api.request("GET", f"/positions?deviceId={game.mirrors['sue']['id']}")[-1]["latitude"] == 47.31
    assert api.request("GET", f"/positions?deviceId={game.mirrors['ben']['id']}")[-1]["latitude"] == 46.71
    assert logs == [("manual.sent", "Manual ping sent", "To hunters"),
                    ("manual.sent", "Manual ping sent", "A chosen location (46.71000, 7.71000) to hunters")], logs

    # A speedhunt static ping and an operator fake: pingDelivered commits with the positions.

    def speedhunt(number, source, coordinate=None):
        delivered = {"type": "pingDelivered", "targetMemberId": sue, "number": number, "mode": "static",
                     "source": source}
        if number == 1:
            # As the Tool: a speedhunt the operator starts was confirmed when no pool joker is left.
            delivered.update(toHunters=True, toPlayers=False, toSupporters=False, overAllocate=True)
        return ping_outcomes(deliveries.deliver(pings=[participant_ping(
            "speedhunt", sue, ("hunters",), coordinate=coordinate,
            on_delivered=ping_effects(operations=[delivered]),
            on_not_delivered=ping_effects(operations=[{"type": "pingFailed", "targetMemberId": sue}]))]))[0]

    first = speedhunt(1, "real")
    assert first.delivered == ("hunters",) and first.operation("pingDelivered")["number"] == 1, first
    fake = speedhunt(2, "operatorFake", (46.61, 7.61))
    assert fake.fake_audiences == ("hunters",) and fake.operation("pingDelivered")["source"] == "operatorFake"
    assert api.request("GET", f"/positions?deviceId={game.mirrors['sue']['id']}")[-1]["latitude"] == 46.61
    sue_status = game.participant("hunter", "sue")["speedhunt"]
    assert sue_status["running"] and sue_status["pings"] == 2, sue_status
    game.end_run("sue")

    # A one-off relay through the Tool's relay service: one joker, used with the delivery, and a server record.
    relay_mirror = game.relay_mirror("sue")
    game.change("sue", "hunterPositions", 1)
    state = HunterRelayRuntimeState()
    relay = HunterRelayActionService(
        state, clock=clock, deliver=lambda pings: deliveries.deliver(pings=pings), members=trackers.get,
        hunters=lambda: [{"id": game.trackers["hunter"]["id"], "name": "Hunter"}],
        counters_changed=lambda _device: None, record=record, local_tz=timezone.utc)
    logs.clear()
    before = max(item["id"] for item in client.events_after(game.id))
    outcome = relay.relay(sue_device)
    assert (outcome.delivered, outcome.failed) == (1, 0), logs
    # The server records what was sent, with the joker; the Tool only what was not.
    assert logs == [], logs
    sent = [entry_from_row(item, context) for item in client.events_after(game.id, before)]
    assert [(item.type, item.title) for item in sent] == [("relay.sent", "Hunter positions sent")], sent
    assert "one joker used" in sent[0].detail, sent
    assert api.request("GET", f"/positions?deviceId={relay_mirror['id']}")[-1]["latitude"] == 47.41
    assert game.inventory("sue", "hunterPositions")["used"] == 1
    records = [item for item in api.request("GET", f"/game-sessions/{game.id}/snapshot")["state"]["relays"]
               if item["recipientMemberId"] == sue]
    assert len(records) == 1 and records[0]["reservationId"] and records[0]["hunters"] == 1, records

    # A group hunter ping Sue asked for: her own group by default, then both participant groups.
    ben, others = game.member_id("ben"), ("anna", "ben")
    mirrors = {key: game.relay_mirror(key)["id"] for key in ("sue", *others)}
    game.change("sue", "groupHunterPing", 2)
    assert game.own_jokers("sue")["groupHunterPingRecipients"] == "ownGroup"

    def group_ping(latitude):
        report_fix(game.trackers["hunter"], latitude, 8.41)
        asked = game.submit("sue", {"type": "jokerGroupHunterPing"})
        game.claim(asked["id"])
        outcome = ping_outcomes(deliveries.deliver(pings=[{
            "path": "groupRelay", "recipientMemberId": sue,
            "onDelivered": {"requests": [{"id": asked["id"], "status": "succeeded", "message": "Sent"}]},
            "onNotDelivered": {"requests": [{"id": asked["id"], "status": "failed", "message": "Not sent"}]}}]))[0]
        return outcome, {item["recipientMemberId"] for item in api.request(
            "GET", f"/game-sessions/{game.id}/snapshot")["state"]["relays"] if item["requestId"] == asked["id"]}

    def shown(key):
        """The hunter's latitude as a participant sees it, if any arrived."""
        positions = api.request("GET", f"/positions?deviceId={mirrors[key]}")
        return positions[-1]["latitude"] if positions else None

    outcome, reached = group_ping(47.415)
    assert outcome.status == "sent" and reached == {sue}, (outcome, reached)
    assert game.inventory("sue", "groupHunterPing")["used"] == 1
    assert shown("sue") == 47.415
    assert all(shown(key) != 47.415 for key in others), "Anna and Ben are in the other group"
    rules = api.request("GET", f"/game-sessions/{game.id}")["settings"]["settings"]["game_settings"]
    api.config(game.id, {**rules, "group_hunter_ping_recipients": "bothGroups"})
    outcome, reached = group_ping(47.418)
    assert outcome.status == "sent" and reached == {sue, *map(game.member_id, others)}, (outcome, reached)
    assert {shown(key) for key in mirrors} == {47.418}
    assert game.inventory("sue", "groupHunterPing")["used"] == 2

    # Ben, whom Sue's group ping reached, is told by an alert with a push that Sue used the joker; nobody else is.
    message = hunter_positions_received_message("Sue", {})
    generation = api.request("POST", f"/game-notifications/session/{game.id}", {})["generation"]

    def told(member_id):
        return create_game_alert("hunterPositionsReceived", "user", message, alert_id=f"group-ping-audit-{member_id}",
                                 recipient_member_id=member_id, source_member_id=member_id)

    alert = told(ben)
    delivered = game.effects(notifications={"generation": generation, "alerts": [alert]}, pushes=[
        {"memberId": ben, "subject": "Hunter positions", "message": alert["message"], "alertId": alert["id"]}])
    assert delivered["alerts"] == [{"alertId": alert["id"], "created": True}], delivered
    assert [(item["memberId"], item["status"]) for item in delivered["pushes"]] == [(ben, "queued")], delivered
    for key in ("ben", "sue", "hunter"):
        messages = [item["message"] for item in api.page(game.id, game.credentials[key], limit=100)["items"]
                    if item["type"] == "hunterPositionsReceived"]
        assert messages == ([alert["message"]] if key == "ben" else []), (key, messages)
    game.effects(expected=400, notifications={"generation": generation, "alerts": [told(hunter)]})

    # A lost answer: the delivery committed, its response never arrived, and control changed meanwhile. The Tool
    # looks it up under the new epoch and never sends it again.
    posted = []

    class LosingTransport:
        get, put, delete = staticmethod(requests.get), staticmethod(requests.put), staticmethod(requests.delete)

        @staticmethod
        def post(url, **kwargs):
            response = requests.post(url, **kwargs)
            if url.endswith("/effects"):
                posted.append(kwargs["json"]["deliveryId"])
                raise requests.ConnectionError("answer lost")
            return response

    losing = GameSessionApi(api.BASE, api.EMAIL, api.PASSWORD, transport=LosingTransport(),
                            epoch_provider=lambda: api.CONTROLLER["epoch"])
    uncertain = SessionEffects(losing, game.id, retries=0, sleep=lambda _seconds: None,
                               epoch_provider=lambda: api.CONTROLLER["epoch"])
    game.change("sue", "hunterPositions", 1)
    used = game.inventory("sue", "hunterPositions")["used"]
    report_fix(game.trackers["hunter"], 47.42, 8.42)

    try:
        uncertain.deliver(pings=[{"path": "relay", "recipientMemberId": sue, "onDelivered": {"jokers": [{
            "memberId": sue, "type": "hunterPositions", "overAllocate": False, "detail": "Manual hunter relay"}]}}])
        raise AssertionError("The answer was meant to be lost")
    except EffectsDeliveryError as error:
        assert error.uncertain, error
        lost_id = error.delivery_id
    epoch = api.CONTROLLER["epoch"]
    api.release_controller()
    api.acquire_controller(resume=epoch)
    assert api.CONTROLLER["epoch"] == epoch + 1
    reconciled = uncertain.reconcile()
    assert [delivery for delivery, _outcome in reconciled] == [lost_id], reconciled
    recorded = ping_outcomes(reconciled[0][1])[0]
    assert recorded.delivered == ("hunters",) and recorded.jokers[0]["memberId"] == sue, recorded
    assert posted == [lost_id], "the delivery was looked up, never posted again"
    assert game.inventory("sue", "hunterPositions")["used"] == used + 1, "the joker was used once"
    assert api.request("GET", f"/positions?deviceId={relay_mirror['id']}")[-1]["latitude"] == 47.42

    game.reconcile()


def tool_api(tool_source):
    sys.path.insert(0, tool_source)
    import requests
    from traccar_game_manager.infrastructure.traccar.game_sessions import GameSessionApi

    class Transport:
        get, post, put, delete = (staticmethod(requests.get), staticmethod(requests.post),
                                  staticmethod(requests.put), staticmethod(requests.delete))

    return GameSessionApi(api.BASE, api.EMAIL, api.PASSWORD, transport=Transport(),
                          epoch_provider=lambda: api.CONTROLLER["epoch"])


def tool_gateway(tool_source, game):
    """The Tool's request gateway and effects for the audit's session, as ``ServerConnection.requests_for``."""
    sys.path.insert(0, tool_source)
    from traccar_game_manager.infrastructure.traccar.effects import SessionEffects
    from traccar_game_manager.infrastructure.traccar.game_requests import GameRequestGateway

    client = tool_api(tool_source)
    effects = SessionEffects(client, game.id)
    return client, GameRequestGateway(client, game.id, effects)


def audit_tool_requests(tool_source, game):
    """The Tool's request processor and gateway against the real server: revisions, approval, a delivered ping."""
    from traccar_game_manager.application.game_requests.processor import (
        GameRequestProcessor, RequestCheck, RequestResult)
    from traccar_game_manager.application.tracking.pings import effects, participant_ping
    from traccar_game_manager.domain.game.settings import normalize_game_settings

    client, gateway = tool_gateway(tool_source, game)
    report_fix(game.trackers["ben"], 47.21, 8.21)
    member_id = game.member_id("ben")
    executed, logs = [], []

    class Actions:
        def participant(self, target):
            return {"id": game.trackers["ben"]["id"], "name": "Ben", "caught": False} if target == member_id \
                else None

        def check(self, kind, item, parameters):
            return RequestCheck()

        def execute(self, kind, item, parameters):
            executed.append(kind)
            # As the speedhunt service: the ping is an intent; its pingDelivered or pingFailed and the request's
            # completion (added by the processor) commit with the positions the server writes.
            intent = participant_ping("speedhunt", member_id, ("hunters",), on_delivered=effects(operations=[{
                "type": "pingDelivered", "targetMemberId": member_id, "number": 1, "mode": "static",
                "source": "real", "toHunters": True, "toPlayers": True, "toSupporters": True,
                "requestId": int(parameters["requestId"])}]), on_not_delivered=effects(operations=[{
                    "type": "pingFailed", "targetMemberId": member_id}]))
            return RequestResult(True, "Ping 1 of 4 sent.", pings=(intent,),
                                 failure_message="No one could receive this ping.")

    def revisions():
        return {member.id: member.state_revision for member in gateway.members()}

    settings = normalize_game_settings({})
    processor = GameRequestProcessor(gateway, Actions(), settings=lambda: settings, revisions=revisions,
                                     record=lambda *entry, **_fields: logs.append(entry))
    # A request based on an old revision is rejected automatically with the stale message.
    revision = game.revision("ben")
    stale = game.submit("hunter", {"type": "speedhuntStaticPing", "targetMemberId": member_id,
                                   "baseRevision": revision})
    game.effects(operations=[{"type": "catch", "memberId": member_id}])
    game.effects(operations=[{"type": "release", "memberId": member_id}])
    processor.sync(gateway.list_open())
    assert game.operator_request(stale["id"])["status"] in ("rejected", "cancelled", "failed"), \
        game.operator_request(stale["id"])
    request = game.submit("hunter", {"type": "speedhuntStaticPing", "targetMemberId": member_id,
                                     "baseRevision": game.revision("ben")})
    processor.sync(gateway.list_open())
    awaiting = processor.awaiting()
    assert [item["id"] for item in awaiting] == [request["id"]], (awaiting, logs)
    assert game.requests("hunter")[0]["approvalRequired"] is True
    processor.approve(request["id"])
    done = game.operator_request(request["id"])
    assert done["status"] == "succeeded" and done["message"] == "Ping 1 of 4 sent.", (done, logs)
    assert executed == ["speedhuntStaticPing"]
    # The ping and the request's completion were one delivery: the hunters' mirror shows Ben's real position.
    assert api.request("GET", f"/positions?deviceId={game.mirrors['ben']['id']}")[-1]["latitude"] == 47.21
    ben = game.participant("hunter", "ben")["speedhunt"]
    assert ben["running"] and ben["pings"] == 1, ben
    game.end_run("ben")


def run_break_through_tool(tool_source, game, seconds):
    """The Tool's request processor and break service approve the break and start it with the outcome; the break
    lasts the duration the request names (its joker's, API 15), not a session setting."""
    from traccar_game_manager.application.game_actions.breaks import BreakService
    from traccar_game_manager.application.game_requests.processor import (
        GameRequestProcessor, RequestCheck, RequestResult)
    from traccar_game_manager.domain.game.settings import normalize_game_settings

    class Clock:
        def now(self):
            return datetime.now(timezone.utc)

    client, gateway = tool_gateway(tool_source, game)
    settings = normalize_game_settings({})
    breaks = BreakService({}, clock=Clock())
    tracker = game.trackers["anna"]["id"]
    logs = []

    class Actions:
        def participant(self, member_id):
            return {"id": tracker, "name": "Anna", "caught": False} \
                if member_id == game.member_id("anna") else None

        def check(self, kind, item, parameters):
            return RequestCheck(error=breaks.activation_error(
                item["id"], duration_seconds=parameters.get("durationSeconds"), speedhunt_running=False))

        def execute(self, kind, item, parameters):
            record = breaks.start(item["id"], duration_seconds=parameters.get("durationSeconds"))
            # The server sets the deadline (now + the joker's duration); a breakStarted with one is refused.
            operation = {"type": "breakStarted", "requestId": int(parameters["requestId"])}

            def recorded(outcome):
                result = next(entry for entry in outcome["operations"] if entry["operation"] == "breakStarted")
                breaks.identify(item["id"], result["id"])

            return RequestResult(True, f"Your break runs for {seconds} s.", operations=(operation,),
                                 on_outcome=recorded)

    def revisions():
        return {member.id: member.state_revision for member in gateway.members()}

    processor = GameRequestProcessor(gateway, Actions(), settings=lambda: settings, revisions=revisions,
                                     record=lambda *entry, **_fields: logs.append(entry))
    processor.sync(gateway.list_open())
    awaiting = processor.awaiting()
    assert [item["type"] for item in awaiting] == ["jokerBreak"], (awaiting, logs)
    processor.approve(awaiting[0]["id"])
    record = breaks.get(tracker)
    assert record is not None and record.break_id, (record, logs)
    assert (record.ends_at - record.started_at).total_seconds() == seconds, record
    # The server set the deadline itself: its start is a moment after the Tool's estimate, its length the same.
    own = game.status("anna")["status"]["break"]
    assert own["active"] and abs((_moment(own["endsAt"]) - record.ends_at).total_seconds()) <= 5, (own, record)
    return record


def audit_tool(tool_source):
    """Create, save, reload, plan members and delete a session through the Tool's repository."""
    sys.path.insert(0, tool_source)
    from traccar_game_manager.domain.game.session_log import new_entry
    from traccar_game_manager.domain.session.document import validate_session_document
    from traccar_game_manager.domain.session.factory import default_session_template
    from traccar_game_manager.infrastructure.persistence.server_jobs import ServerJobQueue
    from traccar_game_manager.infrastructure.persistence.server_sessions import (
        ServerSessionLogStore,
        ServerSessionRepository,
    )
    from traccar_game_manager.infrastructure.persistence.session_preferences import JsonSessionPreferences
    import tempfile
    from pathlib import Path

    client = tool_api(tool_source)
    client.check_compatible()
    server = {"web_url": api.BASE, "client_url": api.UPLOAD, "username": api.EMAIL, "password": api.PASSWORD}
    jobs = ServerJobQueue()
    with tempfile.TemporaryDirectory() as tmp:
        repository = ServerSessionRepository(
            client, server=server, preferences=JsonSessionPreferences(Path(tmp) / "prefs.json"), jobs=jobs)
        name = api.PREFIX + "-tool"
        draft = default_session_template(name)
        draft["user_passwords"]["player"] = "player-" + secrets.token_hex(4)
        session = repository.create(name, validate_session_document(draft, name))
        session_id = repository.session_id(name)
        api.GAME_SESSION_IDS.append(session_id)
        session["game_settings"]["pings_per_speedhunt"] = 7
        repository.save(name, session)
        repository.plan_members(name, {"anna-tracker": {"role": "player", "number": 1, "display_name": "Anna"},
                                       "ben-tracker": {"role": "player", "number": 2, "display_name": "Ben"},
                                       "hunter-tracker": {"role": "hunter", "number": 1, "display_name": "H"}})
        members = api.request("GET", f"/game-sessions/{session_id}/members")
        assert sorted((item["role"], item["number"], item["displayName"]) for item in members) == [
            ("hunter", 1, "H"), ("player", 1, "Anna"), ("player", 2, "Ben")], members
        logs = ServerSessionLogStore(client, jobs, repository.session_id)
        entry = new_entry("field.exit", "Left the playing field", at=datetime.now(timezone.utc), key="audit-1")
        logs.store(name, entry)
        assert jobs.flush(30), "Background writes did not finish"
        assert jobs.drain_events() == []
        reloaded = ServerSessionRepository(
            client, server=server, preferences=JsonSessionPreferences(Path(tmp) / "other.json"),
            jobs=ServerJobQueue()).load(name)
        assert reloaded["game_settings"]["pings_per_speedhunt"] == 7
        assert reloaded["user_passwords"]["player"] == draft["user_passwords"]["player"]
        assert "device_list_path" not in reloaded, "The device list is a server document, not a local path"
        assert "game_status" not in reloaded
        stored = api.request("GET", f"/game-sessions/{session_id}")
        assert api.PASSWORD not in json.dumps(stored), "The Traccar admin password must not be stored centrally"
        logs.prefetch(name)
        assert [(row["source"], row["key"], row["message"], row["data"]["type"]) for row in logs.rows(name)
                if row["source"] == "tool"] == [("tool", "audit-1", entry.title, "field.exit")], logs.rows(name)
        assert repository.delete(name)
        api.GAME_SESSION_IDS.remove(session_id)
        jobs.close(5)


def main(tool_source=None):
    if tool_source:
        sys.path.insert(0, tool_source)
    api.wait_for_server()
    admin_id = api.create_admin()
    user_email = api.PREFIX + "-user@example.invalid"
    user_password = secrets.token_hex(24)
    user_id = api.create_user(api.PREFIX + "-user", user_email, user_password, False)
    fixtures = api.Fixtures()
    try:
        api.acquire_controller()
        audit_http(fixtures, (user_email, user_password))
        audit_device_list((user_email, user_password))
        audit_controller(fixtures, user_id, (user_email, user_password))
        game = Game(fixtures, "game", {"pings_per_speedhunt": 4},
                    [("hunter", "hunter", "Hunter"), ("anna", "player", "Anna"), ("ben", "player", "Ben"),
                     ("sue", "supporter", "Sue"), ("spectator", "spectator", "Spectator")])
        audit_requests(game, tool_source)
        audit_jokers(game)
        audit_speedhunt_jokers(game)
        audit_breaks(game, tool_source)
        audit_break_timers(game)
        audit_mirror_only_access(game)
        audit_timetable_fakes(game)
        audit_timetable_execution(game)
        audit_live_uploads(game)
        audit_speedhunt_fakes(game)
        audit_retired_target(game)
        audit_control_changes(game)
        audit_participant_privacy(fixtures)
        if tool_source:
            audit_one_off_pings(tool_source, game)
            audit_tool(tool_source)
        print("MySQL/HTTP game-session audit passed: admin-only access, API version 22 (operator break stops and length changes), the device list (stored "
              "trimmed, retry, 409, 422 with every failing row, fenced while running, deleted with its session), "
              "one-off pings as "
              "intents through the Tool (manual, speedhunt static and operator fake, relay with its joker and "
              "record, a lost answer reconciled by lookup), revision conflicts and "
              "idempotent retries, credential encryption at rest, timetable changesets (cells keyed by slot and "
              "member, canonical content, 422 rejections, retries), logs, "
              "cascading deletion, controller lease with fenced game and standard endpoints (path and body IDs, "
              "Jersey path numbers, permission keys as the resource reads them), push fencing and the outbox, "
              "drift reporting, takeover, expiry and resume, the game state (start, stop without control, one "
              "running game), execution events, idempotent effects with latest-position and online status and "
              "their lookup, hunters' requests with role-filtered status, stale revisions, approval, claim, "
              "outcome, requests that survive a change of control and end when the game stops, ping numbering and private sources, hunter positions, speedhunt pool and break "
              "jokers, catch and release, planned and cancelled breaks, break timers the server runs while no "
              "lease is held (a break ended at its deadline, a planned break waiting for a Live Ping and starting "
              "with its full duration, events caught up by ID), mirror-only hunter "
              "access for permissions, group and device moves and bindings, timetable fakes (released on moves, "
              "ineligible content and cancellation), a timetable slot the server executes while no lease is held "
              "(fake used, events caught up by ID, completion), a live upload and a live relay the server runs while "
              "no lease is held (joker used with the first delivering tick, live share kept, events, stops), "
              "speedhunt fakes bound at a run's first ping and applied to the "
              "hunters' mirror, a retired speedhunt target ending its run, requests and live uploads, participant privacy (identical status, hash, refusals and announcements for a "
              "speedhunt's target), and timetable pings without cell content"
              + (", plus the Tool's request processor, break service and repository round trip." if tool_source
                 else "."))
    finally:
        fixtures.remove()
        api.delete_game_sessions()
        api.release_controller()
        api.sql(f"DELETE FROM tc_users WHERE id={user_id} AND email=" + api.literal(user_email) + ";")
        api.delete_admin(admin_id)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tool-source", help="Traccar Tool src directory for the Tool's services")
    main(parser.parse_args().tool_source)
