"""Local MySQL/HTTP notification audit of game data model 2. Creates and removes only its own fixtures.

Run against the full Docker profile (``docker compose --profile full up -d --build --wait``) with Python that has
``websocket-client`` (and ``requests`` for ``--tool-source``), for example Traccar Tool's virtual environment.
``TRACCAR_AUDIT_BASE`` and ``TRACCAR_AUDIT_UPLOAD`` override the server (default ``http://localhost:8083``) and the
tracker upload endpoint (default ``http://localhost:5056``). Never calls the push endpoint, reads existing accounts,
or resets volumes. The server restart uses ``docker compose --profile full restart traccar``.

This module also holds the helpers the other audits import (``import game_notification_integration as api``):
an isolated temporary administrator, the controller lease, game sessions, invited people and the setup call that makes
them members, uploads with a member's key, effects deliveries, member WebSockets and the server restart. Pass ``--tool-source /path/to/Traccar-Tool/src`` to also verify the
Tool's monitoring against the server, including the hunter proximity joker's alerts (game-session API 15, its length changes API 16): the
server never produces them, the Tool's monitoring does, so without ``--tool-source`` the audit checks only the
server's side of that joker.
"""

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
import hashlib
import http.client
import http.cookiejar
import json
import os
import re
from pathlib import Path
import secrets
import subprocess
import sys
import threading
import time
from types import SimpleNamespace
import urllib.error
import urllib.parse
import urllib.request
from uuid import uuid4

import websocket


BASE = os.environ.get("TRACCAR_AUDIT_BASE", "http://localhost:8083").rstrip("/")
UPLOAD = os.environ.get("TRACCAR_AUDIT_UPLOAD", "http://localhost:5056").rstrip("/")
SOCKET_URL = ("wss" if BASE.startswith("https") else "ws") + "://" + BASE.split("://", 1)[1] + "/api/socket"
COMPOSE_DIRECTORY = Path(__file__).resolve().parent.parent
PREFIX = "notification-audit-" + uuid4().hex
PASSWORD = secrets.token_hex(24)
EMAIL = PREFIX + "@example.invalid"
SCHEMA_VERSION = 5


def literal(value):
    return "CONVERT(0x" + str(value).encode().hex() + " USING utf8mb4)"


def sql(statement):
    result = subprocess.run([
        "docker", "compose", "exec", "-T", "database", "sh", "-c",
        'MYSQL_PWD="$MYSQL_PASSWORD" mysql -N -B -u "$MYSQL_USER" "$MYSQL_DATABASE"',
    ], input=statement, text=True, capture_output=True, check=False, cwd=COMPOSE_DIRECTORY)
    if result.returncode:
        raise RuntimeError("Local integration fixture SQL failed (credentials/output withheld)")
    return result.stdout.strip()


def create_user(name, email, password, administrator):
    """A fixture account written directly, so the audit never needs an existing administrator's password."""
    salt = secrets.token_bytes(24)
    digest = hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 200000, 24).hex().upper()
    sql("INSERT INTO tc_users(name,email,hashedpassword,salt,administrator,attributes) VALUES("
        + ",".join([literal(name), literal(email), literal("PBKDF2WithHmacSHA256$200000$" + digest),
                    literal(salt.hex().upper()), "1" if administrator else "0", literal("{}")]) + ");")
    return int(sql("SELECT id FROM tc_users WHERE email=" + literal(email) + ";"))


def create_admin():
    """The audit's own temporary administrator (``EMAIL``/``PASSWORD``)."""
    return create_user(PREFIX, EMAIL, PASSWORD, True)


def delete_admin(admin_id):
    """Removes exactly the audit's administrator, never a broad cleanup."""
    try:
        request("DELETE", "/users/" + str(admin_id), expected=204)
    finally:
        sql("DELETE FROM tc_users WHERE id=" + str(int(admin_id)) + " AND email=" + literal(EMAIL) + ";")


# The audit holds the game controller lease like a Tool instance; fenced admin
# requests carry its epoch.
EPOCH_HEADER = "X-Game-Controller-Epoch"
CONTROLLER = {"epoch": None, "instance": "audit-" + uuid4().hex[:24], "stop": None}


def request(method, path, body=None, *, credentials=(EMAIL, PASSWORD), expected=200, opener=None, epoch=None):
    headers = {"Accept": "application/json"} if path.startswith("/reports/") else {}
    if credentials:
        headers["Authorization"] = "Basic " + base64.b64encode(":".join(credentials).encode()).decode()
    if epoch is None and credentials == (EMAIL, PASSWORD):
        epoch = CONTROLLER["epoch"]
    if epoch is not None and epoch is not False:
        headers[EPOCH_HEADER] = str(epoch)
    if isinstance(body, (dict, list)):
        headers["Content-Type"] = "application/json"
        body = json.dumps(body).encode()
    message = urllib.request.Request(BASE + "/api" + path, data=body, headers=headers, method=method)
    try:
        response = (opener.open if opener else urllib.request.urlopen)(message, timeout=15)
        status, data = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, data = error.code, error.read()
    if status != expected:
        detail = data.decode(errors="replace").strip().splitlines()[0][:300] if data else ""
        raise AssertionError(f"{method} {path.split('?')[0]} returned {status}, expected {expected}: {detail}")
    if not data or status != 200:
        return None
    try:
        return json.loads(data)
    except json.JSONDecodeError:
        return data.decode()


def refusal(method, path, body=None, *, expected=409, **kwargs):
    """The first line of a refusal's error text, without the server's exception class name. A refusal that members read
    comes in both languages: its English text."""
    try:
        request(method, path, body, expected=-1, **kwargs)
    except AssertionError as error:
        text = str(error)
        assert f"returned {expected}," in text, text
        detail = text.split(": ", 1)[1] if ": " in text else ""
        if detail.startswith('{"message"'):
            both = json.loads(detail)
            assert both["messageDe"] and both["messageDe"] != both["message"], both
            return both["message"]
        return re.sub(r"^[A-Za-z_][\w.$]*(?:Exception|Error): ", "", detail)
    raise AssertionError("unreachable")


def acquire_controller(resume=None):
    """Acquire the lease (never by force; with ``resume`` as the epoch held before) and keep renewing it."""
    body = {"instanceId": CONTROLLER["instance"], "label": PREFIX}
    if resume is not None:
        body["resumeEpoch"] = resume
    try:
        result = request("POST", "/game-controller/acquire", body, epoch=False)
    except AssertionError as error:
        raise RuntimeError("Another Tool instance controls the development server. Release control in "
                           "Tool (start window) before running the audit.") from error
    assert result["acquired"], result
    CONTROLLER["epoch"] = result["lease"]["epoch"]
    if CONTROLLER["stop"] is None:
        stop = threading.Event()
        CONTROLLER["stop"] = stop

        def renew():
            while not stop.wait(5):
                epoch = CONTROLLER["epoch"]
                if epoch is None:
                    continue
                try:
                    request("POST", "/game-controller/renew", {"instanceId": CONTROLLER["instance"]}, epoch=epoch)
                except (OSError, AssertionError, http.client.HTTPException):
                    pass
        threading.Thread(target=renew, daemon=True).start()
    return result


def release_controller():
    stop, CONTROLLER["stop"] = CONTROLLER["stop"], None
    if stop is not None:
        stop.set()
    epoch, CONTROLLER["epoch"] = CONTROLLER["epoch"], None
    if epoch is not None:
        try:
            request("POST", "/game-controller/release", {}, epoch=epoch)
        except (OSError, AssertionError, http.client.HTTPException):
            pass


class FencedRequests:
    """``requests``-compatible transport for Tool code that carries the audit's epoch."""

    def _kwargs(self, kwargs):
        if CONTROLLER["epoch"] is not None:
            kwargs["headers"] = {**(kwargs.get("headers") or {}), EPOCH_HEADER: str(CONTROLLER["epoch"])}
        return kwargs

    def get(self, url, **kwargs):
        import requests
        return requests.get(url, **self._kwargs(kwargs))

    def post(self, url, **kwargs):
        import requests
        return requests.post(url, **self._kwargs(kwargs))

    def put(self, url, **kwargs):
        import requests
        return requests.put(url, **self._kwargs(kwargs))

    def delete(self, url, **kwargs):
        import requests
        return requests.delete(url, **self._kwargs(kwargs))


GAME_SESSION_IDS = []


def create_game_session(label, game_settings=None):
    """An open game session of model 2 with its settings; deleted by ``delete_game_sessions``. It opens without
    members, so each person takes part as soon as the setup names them."""
    session = request("POST", "/game-sessions", {
        "name": PREFIX + "-" + label, "schemaVersion": SCHEMA_VERSION,
        "config": {"game_settings": game_settings or {}}})
    GAME_SESSION_IDS.append(session["id"])
    assert request("POST", f"/game-sessions/{session['id']}/open", {})["phase"] == "open"
    return session["id"]


def delete_session(session_id):
    """Deletes a session with its trackers, copies and groups; one request works for a few seconds only."""
    deadline = time.monotonic() + 60
    while True:
        try:
            request("DELETE", f"/game-sessions/{session_id}", expected=204)
            break
        except AssertionError as error:
            if "returned 202" not in str(error) or time.monotonic() > deadline:
                raise
    if session_id in GAME_SESSION_IDS:
        GAME_SESSION_IDS.remove(session_id)


def delete_game_sessions():
    while GAME_SESSION_IDS:
        session_id = GAME_SESSION_IDS[-1]
        try:
            stop_game(session_id)
        except AssertionError:
            # Without the lease (an audit that failed meanwhile), an administrator still stops it while no
            # lease is active.
            request("PUT", f"/game-sessions/{session_id}/state", {"state": "stopped"}, epoch=False)
        delete_session(session_id)


def execute(session_id):
    """Starts the session's game (requests and status need it); the audit's previous game stops first."""
    running = sql("SELECT gamesessionid FROM tc_game_session_state WHERE runningkey = 1")
    if running and int(running) != session_id:
        if int(running) not in GAME_SESSION_IDS:
            raise RuntimeError("Another game is running on the development server. Stop it in Tool before "
                               "running the audit.")
        stop_game(int(running))
    result = request("PUT", f"/game-sessions/{session_id}/state", {"state": "running"})
    assert result["state"] == "running" and result["gameSessionId"] == session_id, result
    return result


def stop_game(session_id):
    """Stops the session's game (fenced with the audit's epoch); stopping a stopped game changes nothing."""
    result = request("PUT", f"/game-sessions/{session_id}/state", {"state": "stopped"})
    assert result["state"] == "stopped", result
    return result


GROUP_NAMES = {"player": "Players", "supporter": "Supporters", "hunter": "Hunters"}
# The current upload key of each member with a tracker.
KEYS = {}


def setup(session_id, change, expected=200, access=None, **options):
    """Saves the session's setup with its places as ``change(places)`` leaves them, like the Tool. ``access`` is a new
    list of who sees whose real trackers."""
    path = f"/game-sessions/{session_id}/setup"
    current = request("GET", path)
    places = [{name: item[name] for name in ("id", "role", "number", "displayName", "personId")}
              for item in current["members"]]
    change(places)
    return request("PUT", path, {
        "expectedRevision": current["revision"], "members": places,
        "groups": {role: (current["groups"] or {}).get(role) or name for role, name in GROUP_NAMES.items()},
        "realDeviceAccess": current["realDeviceAccess"] if access is None else access}, expected=expected, **options)


def add_members(session_id, *people):
    """Adds members, each ``(role, name, account ID or None)``, and returns them in this order. The server makes their
    trackers and copies, and each tracker gets its key to upload with. A session needs a player from the start."""
    path = f"/game-sessions/{session_id}/members"
    numbers = dict.fromkeys((*GROUP_NAMES, "spectator"), 0)
    for item in request("GET", path):
        numbers[item["role"]] = max(numbers[item["role"]], item["number"])
    places = []
    for role, name, account_id in people:
        numbers[role] += 1
        places.append({"id": None, "role": role, "number": numbers[role], "displayName": name, "personId": account_id})
    setup(session_id, lambda current: current.extend(places))
    listed = {(item["role"], item["number"]): item for item in request("GET", path)}
    members = [listed[(place["role"], place["number"])] for place in places]
    new_keys(session_id, *(item["id"] for item in members if item["trackerId"]))
    return members


def add_member(session_id, role, name, account_id=None):
    return add_members(session_id, (role, name, account_id))[0]


def _place(places, member_id):
    return next(item for item in places if item["id"] == member_id)


def rename(session_id, member_id, name, expected=200, **options):
    setup(session_id, lambda places: _place(places, member_id).update(displayName=name), expected, **options)


def set_person(session_id, member_id, account_id):
    """Another person plays the member, or nobody; the key of the person before ends."""
    setup(session_id, lambda places: _place(places, member_id).update(personId=account_id))
    KEYS.pop(member_id, None)


def retire(session_id, member_id):
    setup(session_id, lambda places: places.remove(_place(places, member_id)))
    KEYS.pop(member_id, None)


def replace_tracker(session_id, member_id):
    """Gives the member another tracker: the server makes a new one when another session uses the present one too.
    Returns the device ID of the new one. Only the database can still share a tracker."""
    other = create_game_session("shares-" + str(member_id))
    before = member(session_id, member_id)["trackerId"]
    holder = add_member(other, "player", "Holder")
    sql(f"UPDATE tc_game_session_members SET trackerid = {int(before)} WHERE id = {int(holder['id'])};")
    # Nobody has the holder's own tracker any more, so deleting the session would leave it.
    request("DELETE", f"/devices/{holder['trackerId']}", expected=204)
    setup(session_id, lambda places: None)
    after = member(session_id, member_id)["trackerId"]
    assert after not in (None, before), (before, after)
    return after


def member(session_id, member_id):
    members = request("GET", f"/game-sessions/{session_id}/members")
    return next(item for item in members if item["id"] == member_id)


def copy_of(session_id, source_member_id, role=None, member_id=None):
    """The device ID of the copy that shows a member to a role, or to one member."""
    mirrors = request("GET", f"/game-sessions/{session_id}/resources")["mirrors"]
    found = [item["deviceId"] for item in mirrors if item["state"] == "active"
             and (item["sourceMemberId"], item["destinationRole"], item["destinationMemberId"])
             == (source_member_id, role, member_id)]
    assert len(found) == 1, (source_member_id, role, member_id, mirrors)
    return found[0]


def new_keys(session_id, *member_ids):
    """Keys to upload locations of these members with; they end the ones before."""
    if member_ids:
        made = request("POST", f"/game-sessions/{session_id}/simulation-keys", {"memberIds": list(member_ids)})
        KEYS.update({item["memberId"]: item["key"] for item in made})
        # The key of a member who joined after the opening counts from the next full second only.
        time.sleep(1 - time.time() % 1)


def effects(session_id, expected=200, **parts):
    """One effects delivery under a fresh delivery ID (or ``deliveryId``)."""
    body = {"deliveryId": parts.pop("deliveryId", "audit-" + uuid4().hex), **parts}
    return request("POST", f"/game-sessions/{session_id}/effects", body, expected=expected)


def config(session_id, game_settings):
    """Replaces the session's game settings."""
    current = request("GET", f"/game-sessions/{session_id}")["settings"]
    return request("PUT", f"/game-sessions/{session_id}/config", {
        "expectedRevision": current["revision"], "schemaVersion": SCHEMA_VERSION,
        "document": {**current["settings"], "game_settings": game_settings}})


def iso(moment=None, **delta):
    moment = (moment or datetime.now(timezone.utc)) + timedelta(**delta)
    return moment.isoformat(timespec="milliseconds").replace("+00:00", "Z")


def login_cookie(email, password):
    cookies = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cookies))
    request("POST", "/session", urllib.parse.urlencode({"email": email, "password": password}).encode(),
            credentials=None, opener=opener)
    return "; ".join(cookie.name + "=" + cookie.value for cookie in cookies)


def member_socket(credentials, timeout=10):
    """A signed-in account's live-update WebSocket."""
    return websocket.create_connection(SOCKET_URL, timeout=timeout, origin=BASE,
                                       cookie=login_cookie(*credentials))


def invalidations(socket, seconds=1.5):
    """Every resource the socket was told to reload within the given time."""
    names = []
    deadline = time.monotonic() + seconds
    try:
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break
            socket.settimeout(remaining)
            try:
                message = json.loads(socket.recv())
            except websocket.WebSocketTimeoutException:
                break
            names.extend(message.get("invalidate", []))
    finally:
        socket.settimeout(10)
    return names


def drain(socket, seconds=0.3):
    invalidations(socket, seconds)


def wait_for_invalidation(socket, name, seconds=10):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if name in invalidations(socket, min(1.0, max(0.05, deadline - time.monotonic()))):
            return
    raise AssertionError(f"No {name} invalidation within {seconds} s")


def wait_for_server():
    for attempt in range(90):
        try:
            request("GET", "/health", credentials=None)
            return
        except (OSError, http.client.HTTPException, AssertionError):
            if attempt == 89:
                raise
            time.sleep(1)


def restart_server():
    """Restarts the Docker server; a restart ends the lease (the old epoch is refused until control resumes)."""
    subprocess.run(["docker", "compose", "--profile", "full", "restart", "traccar"], check=True,
                   capture_output=True, cwd=COMPOSE_DIRECTORY)
    wait_for_server()


def upload(member_id, latitude, longitude, **extra):
    """One OsmAnd upload of a member's location, with the member's key as a phone sends it."""
    parameters = urllib.parse.urlencode({"id": KEYS[member_id], "lat": latitude, "lon": longitude, "speed": 0,
                                         "timestamp": datetime.now(timezone.utc).isoformat(), **extra})
    with urllib.request.urlopen(UPLOAD + "/?" + parameters, timeout=15) as response:
        assert response.status == 200


class Fixtures:
    """Traccar resources an audit creates, removed in reverse kinds at the end."""

    def __init__(self):
        self.devices, self.groups, self.users, self.geofences, self.sockets = [], [], [], [], []
        self.people = []

    def device(self, name, **fields):
        device = request("POST", "/devices", {"name": name, "uniqueId": name, **fields})
        self.devices.append(device["id"])
        return device

    def group(self, name):
        group = request("POST", "/groups", {"name": name})
        self.groups.append(group["id"])
        return group

    def account(self, name, **fields):
        email = name + "@example.invalid"
        user = request("POST", "/users", {"name": name, "email": email, "password": PASSWORD, **fields})
        self.users.append(user["id"])
        return user, (email, PASSWORD)

    def person(self, name):
        """Somebody who can be a member: the account is made by accepting an invitation."""
        code = request("POST", "/game-invitations", {"maxUses": 1})["code"]
        user = request("POST", "/game-invitations/accept", {"code": code, "name": name, "password": PASSWORD},
                       credentials=None)
        self.people.append(user["id"])
        return user, (user["email"], PASSWORD)

    def socket(self, credentials):
        socket = member_socket(credentials)
        self.sockets.append(socket)
        return socket

    def close_sockets(self):
        for socket in self.sockets:
            try:
                socket.close()
            except Exception:  # noqa: BLE001 - closing a dead socket during cleanup
                pass
        self.sockets.clear()

    def remove(self):
        """After the sessions are deleted: nobody who takes part in one can be deleted."""
        self.close_sockets()
        wait_for_server()
        for person_id in self.people:
            request("DELETE", "/game-people/" + str(person_id), expected=204)
        for device_id in self.devices:
            request("DELETE", "/devices/" + str(device_id), expected=204)
        if self.devices:
            # Positions and events do not cascade with their device: remove the fixtures' own rows.
            ids = ",".join(str(int(device_id)) for device_id in self.devices)
            sql(f"DELETE FROM tc_positions WHERE deviceid IN ({ids}); DELETE FROM tc_events WHERE deviceid IN ({ids});")
        for geofence_id in self.geofences:
            request("DELETE", "/geofences/" + str(geofence_id), expected=204)
        for group_id in self.groups:
            request("DELETE", "/groups/" + str(group_id), expected=204)
        for user_id in self.users:
            request("DELETE", "/users/" + str(user_id), expected=204)


def page(session_id, credentials=(EMAIL, PASSWORD), expected=200, **parameters):
    query = urllib.parse.urlencode({"gameSessionId": session_id, **parameters})
    return request("GET", "/game-notifications?" + query, credentials=credentials, expected=expected)


def audit_geofence_monitoring(session_id, trackers, roles, sockets, fixtures, tool_source):
    """Real geofence events without native subscriptions, optionally polled by the Tool's monitoring."""
    geofence = request("POST", "/geofences", {
        "name": PREFIX + "-monitoring",
        "area": "POLYGON ((47.4 8.4, 47.4 8.6, 47.6 8.6, 47.6 8.4, 47.4 8.4))",
    })
    fixtures.geofences.append(geofence["id"])
    source_ids = {key: tracked["trackerId"] for key, tracked in trackers.items()}
    for device_id in source_ids.values():
        request("POST", "/permissions", {"deviceId": device_id, "geofenceId": geofence["id"]}, expected=204)
    assert sql("SELECT COUNT(*) FROM tc_device_notification WHERE deviceid IN ("
               + ",".join(map(str, source_ids.values())) + ")") == "0"
    # MySQL's native eventTime column can round to seconds. Include that second
    # rather than excluding the first upload behind a microsecond query cutoff.
    started = datetime.now(timezone.utc) - timedelta(seconds=1)

    def native_events():
        parameters = urllib.parse.urlencode({
            "deviceId": list(source_ids.values()),
            "type": ["geofenceEnter", "geofenceExit"],
            "from": started.isoformat(),
            "to": datetime.now(timezone.utc).isoformat(),
        }, doseq=True)
        return request("GET", "/reports/events?" + parameters)

    def upload_all(latitude):
        for tracked in trackers.values():
            upload(tracked["id"], latitude, 8.5)

    for latitude, event_type in ((47.5, "geofenceEnter"), (48.5, "geofenceExit")):
        upload_all(latitude)
        deadline = time.monotonic() + 15
        while True:
            events = native_events()
            detected = {event["deviceId"] for event in events
                        if event["type"] == event_type and event["geofenceId"] == geofence["id"]}
            if detected == set(source_ids.values()):
                break
            assert time.monotonic() < deadline, f"Missing {event_type} reports without native links: {detected}"
            time.sleep(0.1)
    assert len(events) == 8 and all(event["id"] > 0 for event in events)
    # The hunter socket still receives positions, but no native events.
    deadline = time.monotonic() + 15
    while True:
        message = json.loads(sockets["hunter1"].recv())
        assert not message.get("events"), "Unexpected native geofence alert without subscription"
        if any(position["deviceId"] == source_ids["hunter1"] and position["latitude"] == 48.5
               for position in message.get("positions", [])):
            break
        assert time.monotonic() < deadline, "Hunter position websocket did not receive the exit position"
    if not tool_source:
        return

    sys.path.insert(0, tool_source)
    import requests
    from traccar_game_manager.application.monitoring.service import MonitoringService
    from traccar_game_manager.infrastructure.platform.runtime import SystemClock
    from traccar_game_manager.infrastructure.traccar.client import TraccarClient

    class Scheduler:
        def call_later(self, delay_ms, callback):
            return object()

        def cancel(self, handle):
            pass

    received = []
    with requests.Session() as transport:
        if CONTROLLER["epoch"] is not None:
            transport.headers[EPOCH_HEADER] = str(CONTROLLER["epoch"])
        client = TraccarClient(BASE, UPLOAD, EMAIL, PASSWORD, transport=transport)
        service = MonitoringService(
            client, SystemClock(), Scheduler(), stream_enabled=False,
            thread_factory=threading.Thread,
            event_sink=lambda kind, payload: received.append((kind, payload)),
            persist=lambda snapshot: None,
        )
        service.configure(
            participant_ids=(source_ids["player"], source_ids["supporter"]),
            hunter_ids=(source_ids["hunter1"], source_ids["hunter2"]),
            roles={source_ids[key]: roles[key] for key in source_ids},
            geofences=({**geofence, "linked_device_ids": list(source_ids.values())},),
        )
        service.running = service.connected = True
        service.last_event_poll_utc = started
        service.last_pong_utc = datetime.now(timezone.utc)
        service.apply_payload(message)
        admin_socket = None
        try:
            assert service.poll_rest(), "Healthy websocket must not suppress REST event polling"
            service._rest_thread.join(timeout=15)
            service.drain_queue()
            normalized = [payload for kind, payload in received if kind == "geofence_event"]
            assert {event["event_id"] for event in normalized} == {event["id"] for event in events}
            assert sum(event["event_type"] == "geofenceExit" for event in normalized) == 4
            service.apply_payload({"events": events})
            assert service.poll_rest()
            service._rest_thread.join(timeout=15)
            service.drain_queue()
            assert sum(kind == "geofence_event" for kind, payload in received) == 8
            subscription_ids = client.ensure_monitoring_notifications(
                session_id, source_ids.values(), lambda message: None)
            assert len(subscription_ids) == 3
            assert client.ensure_monitoring_notifications(
                session_id, source_ids.values(), lambda message: None) == subscription_ids
            admin = request("POST", "/session", urllib.parse.urlencode({
                "email": EMAIL, "password": PASSWORD}).encode(), credentials=None)
            for notification_id in subscription_ids:
                native = request("GET", "/notifications/" + str(notification_id))
                assert native["notificators"] == "web" and not native["always"]
                permissions = request("GET", "/permissions?userId=0&notificationId=" + str(notification_id))
                assert [{key.casefold(): value for key, value in link.items()} for link in permissions] == [
                    {"userid": admin["id"], "notificationid": notification_id}]
            admin_socket = websocket.create_connection(
                SOCKET_URL, timeout=10, origin=BASE, cookie=client.get_websocket_cookie_header())
            native_ids = set()
            for latitude, event_type in ((47.5, "geofenceEnter"), (48.5, "geofenceExit")):
                upload_all(latitude)
                detected = set()
                deadline = time.monotonic() + 20
                while detected != set(source_ids.values()):
                    message = json.loads(admin_socket.recv())
                    for event in message.get("events", []):
                        assert event["type"] == event_type
                        assert event["deviceId"] in source_ids.values()
                        native_ids.add(event["id"])
                        detected.add(event["deviceId"])
                    service.apply_payload(message)
                    assert time.monotonic() < deadline, "Admin websocket events were not delivered"
            assert len(native_ids) == 8
            assert sum(kind == "geofence_event" for kind, payload in received) == 16
            assert service.poll_rest()
            service._rest_thread.join(timeout=15)
            service.drain_queue()
            assert sum(kind == "geofence_event" for kind, payload in received) == 16
            for socket in sockets.values():
                socket.settimeout(0.2)
                try:
                    while True:
                        assert not json.loads(socket.recv()).get("events"), "Native monitoring leaked to a member"
                except websocket.WebSocketTimeoutException:
                    pass
                finally:
                    socket.settimeout(10)
        finally:
            service.stop()
            if admin_socket is not None:
                admin_socket.close()
            client.delete_monitoring_notifications(session_id, lambda message: None)


# Hunter proximity joker (API 15) -----------------------------------------------------------------------------------

HUNTER_PROXIMITY_RADIUS = 150
HUNTER_PROXIMITY_DEFAULT_MINUTES = 5
HUNTER_PROXIMITY_SHORT_SECONDS = 6
HUNTER_GROUP_NAMES = {"hunter": "Tschugger"}
METRES_PER_DEGREE = 111195.0
BASE_LATITUDE, BASE_LONGITUDE = 47.3, 8.5


def north(metres):
    """The latitude a number of metres north of the audit's base point."""
    return BASE_LATITUDE + metres / METRES_PER_DEGREE


def place(tracked, latitude):
    """One real upload of a member's tracker, awaited until the server serves it as the latest position."""
    upload(tracked["id"], latitude, BASE_LONGITUDE)
    deadline = time.monotonic() + 15
    while True:
        positions = request("GET", f"/positions?deviceId={tracked['trackerId']}")
        if positions and abs(positions[-1]["latitude"] - latitude) < 1e-6:
            return positions[-1]
        assert time.monotonic() < deadline, "The uploaded position was not stored"
        time.sleep(0.1)


def moment(text):
    return datetime.fromisoformat(text.replace("Z", "+00:00"))


def execution_events(session_id, after, category):
    """The execution events of a category after an event ID, oldest first."""
    return [item for item in request("GET", f"/game-sessions/{session_id}/logs?events=true&after={after}")["items"]
            if item["category"] == category]


def last_event_id(session_id):
    return request("GET", f"/game-sessions/{session_id}/timetable")["execution"]["lastEventId"] or 0


def wait_until(condition, seconds, message):
    deadline = time.monotonic() + seconds
    while True:
        result = condition()
        if result:
            return result
        assert time.monotonic() < deadline, message
        time.sleep(0.5)


def audit_hunter_proximity(fixtures, tool_source=None):
    """The hunter proximity joker (API 15): the alert radius and default duration, grants per duration, a request the
    controller approves with ``hunterProximityStarted``, the status countdown for the holder, spectators and hunters,
    operator start and stop, a catch, the end at the deadline, the alerts' contract and, with ``--tool-source``, the
    Tool's alerts: real positions of moved trackers go through the Tool's ``MonitoringService`` and
    ``HunterProximityWatcher``, the events are published through the Tool's alert delivery and gateway, and the audit
    reads the archive and the push outbox. The server never produces these alerts: the Tool does."""
    session_id = create_game_session("hunter-proximity")
    execute(session_id)
    base = f"/game-sessions/{session_id}"
    change, start = base + "/jokers/change", base + "/jokers/hunter-proximity"
    credentials, sockets, people = {}, {}, []
    watcher = None
    for key, role, name in (("player", "player", "Mia"), ("hunter", "hunter", "Hunter"),
                            ("spectator", "spectator", "Spectator"), ("nora", "player", "Nora")):
        user, credentials[key] = fixtures.person(PREFIX + "-hp-" + key)
        people.append((role, name, user["id"]))
    members = dict(zip(credentials, add_members(session_id, *people)))
    player = members["player"]["id"]
    # A player whose tracker is gone: an operator cannot start a joker for them (the Tool could not watch it).
    request("DELETE", f"/devices/{members['nora']['trackerId']}", expected=204)
    if tool_source:
        watcher = ToolWatch(tool_source, session_id, members)
    for key in ("player", "hunter"):
        sockets[key] = fixtures.socket(credentials[key])

    def status(key):
        return request("GET", "/game-status", credentials=credentials[key])["status"]

    def own_jokers():
        return request("GET", "/game-jokers", credentials=credentials["player"])

    def inventory(duration, key="player"):
        items = [item for item in request("GET", "/game-jokers", credentials=credentials[key])["inventories"]
                 if item["type"] == "hunterProximity" and item["durationSeconds"] == duration]
        assert len(items) == 1, (duration, items)
        return items[0]

    def overview():
        return request("GET", base + "/jokers")["hunterProximity"]

    def outbox():
        return int(sql(f"SELECT COUNT(*) FROM tc_game_push_outbox WHERE gamesessionid={session_id}"
                       " AND subject='Hunter proximity'"))

    # Settings: the alert radius and the default duration; out-of-range values are refused.
    grant = {"memberId": player, "type": "hunterProximity", "quantity": 1, "reason": "audit"}
    text = refusal("POST", change, grant)
    assert text == "Set an alert radius in the game settings first", repr(text)
    current = request("GET", base)["settings"]
    for key, value in (("hunter_proximity_radius_m", 4), ("hunter_proximity_radius_m", 5001),
                       ("hunter_proximity_duration_minutes", 1441), ("hunter_proximity_duration_minutes", 0)):
        request("PUT", base + "/config", {"expectedRevision": current["revision"], "schemaVersion": SCHEMA_VERSION,
                                          "document": {**current["settings"], "game_settings": {key: value}}},
                expected=400)
    config(session_id, {"hunter_proximity_radius_m": HUNTER_PROXIMITY_RADIUS})
    assert "Set a default hunter proximity duration" in refusal("POST", change, grant)
    request("POST", change, {**grant, "durationSeconds": 0}, expected=400)
    config(session_id, {"hunter_proximity_radius_m": HUNTER_PROXIMITY_RADIUS,
                        "hunter_proximity_duration_minutes": HUNTER_PROXIMITY_DEFAULT_MINUTES})
    request("POST", change, {**grant, "memberId": None}, expected=400)

    joker_request_type = {"type": "jokerHunterProximity"}
    # Grants: one with the default duration (5 min), one of an explicit 6 s for the deadline.
    default = HUNTER_PROXIMITY_DEFAULT_MINUTES * 60
    short = HUNTER_PROXIMITY_SHORT_SECONDS
    receipt = request("POST", change, grant)
    assert (receipt["type"], receipt["durationSeconds"], receipt["granted"], receipt["available"]) \
        == ("hunterProximity", default, 1, 1), receipt
    request("POST", change, {**grant, "durationSeconds": short})
    held = [item for item in own_jokers()["inventories"] if item["type"] == "hunterProximity"]
    assert [item["durationSeconds"] for item in held] == [short, default], held
    assert own_jokers()["hunterProximity"] is None
    assert all(item["type"] == "speedhunt" for item in request("GET", "/game-jokers",
                                                               credentials=credentials["hunter"])["inventories"])
    assert overview() == []
    assert status("player")["hunterProximity"] == {"active": False}
    assert status("hunter").get("hunterProximity") is None and "hunterProximity" not in json.dumps(status("hunter"))
    assert status("spectator")["hunterProximity"] == []

    # Without a tracker: an operator's start is refused (409), a member's own request stays 403.
    assert refusal("POST", start, {"memberId": members["nora"]["id"], "durationSeconds": short,
                                   "overAllocate": True}).endswith(" has no tracker")
    request("POST", "/game-requests", {**joker_request_type, "parameters": {"durationSeconds": short}},
            credentials=credentials["nora"], expected=403)

    # The request must choose a duration while two are held, then the controller approves it.
    last = last_event_id(session_id)
    joker_request = joker_request_type
    assert refusal("POST", "/game-requests", joker_request, credentials=credentials["player"]) \
        == f"Choose a duration: {short} s, 5 min"
    request("POST", "/game-requests", {**joker_request, "parameters": {"durationSeconds": 0}},
            credentials=credentials["player"], expected=400)
    submitted = request("POST", "/game-requests", {**joker_request, "parameters": {"durationSeconds": default}},
                        credentials=credentials["player"])
    assert submitted["type"] == "jokerHunterProximity" and submitted["status"] == "pending", submitted
    assert submitted["parameters"]["durationSeconds"] == default, submitted
    assert inventory(default)["reserved"] == 1 and inventory(short)["reserved"] == 0
    request("POST", f"{base}/requests/{submitted['id']}/claim", {})
    # The start and the request's success belong to one delivery: either alone is refused, and nothing changes.
    done = {"id": submitted["id"], "status": "succeeded", "message": "Your hunter proximity joker is on."}
    starting = {"type": "hunterProximityStarted", "requestId": submitted["id"]}
    effects(session_id, operations=[starting], expected=400)
    effects(session_id, requests=[done], expected=400)
    assert request("GET", f"{base}/requests?state=all")[0]["status"] == "executing"
    assert inventory(default)["reserved"] == 1 and overview() == []
    # The alert radius cannot be cleared while a joker is held or reserved; another value is fine.
    def put_config(game_settings, expected=200):
        current = request("GET", base)["settings"]
        return request("PUT", base + "/config", {
            "expectedRevision": current["revision"], "schemaVersion": SCHEMA_VERSION,
            "document": {**current["settings"], "game_settings": game_settings}}, expected=expected)

    kept = {"hunter_proximity_radius_m": HUNTER_PROXIMITY_RADIUS,
            "hunter_proximity_duration_minutes": HUNTER_PROXIMITY_DEFAULT_MINUTES}
    assert refusal("PUT", base + "/config", {
        "expectedRevision": request("GET", base)["settings"]["revision"], "schemaVersion": SCHEMA_VERSION,
        "document": {**request("GET", base)["settings"]["settings"], "game_settings": {
            "hunter_proximity_duration_minutes": HUNTER_PROXIMITY_DEFAULT_MINUTES}}}) \
        == "The alert radius cannot be cleared while members hold, have reserved or have on hunter proximity jokers"
    put_config({**kept, "hunter_proximity_radius_m": HUNTER_PROXIMITY_RADIUS + 50})
    put_config(kept)
    outcome = effects(session_id, requests=[done], operations=[starting])
    result = outcome["operations"][0]
    assert result["operation"] == "hunterProximityStarted" and result["status"] == "active", result
    joker_id = result["id"]
    assert request("GET", "/game-requests", credentials=credentials["player"])[0]["status"] == "succeeded"
    used = inventory(default)
    assert used["used"] == 1 and used["reserved"] == 0 and used["available"] == 0, used

    # The joker object (operators, holder), the holder's countdown and the other members' views.
    listed = overview()
    assert len(listed) == 1, listed
    joker = listed[0]
    assert (joker["id"], joker["memberId"], joker["state"], joker["durationSeconds"], joker["requestId"],
            joker["endedAt"], joker["endReason"], joker["overAllocated"]) \
        == (joker_id, player, "active", default, submitted["id"], None, None, False), joker
    assert abs((moment(joker["deadline"]) - moment(joker["startedAt"])).total_seconds() - default) < 1, joker
    own = own_jokers()["hunterProximity"]
    assert own["id"] == joker_id and own["state"] == "active" and own["durationSeconds"] == default, own
    assert "requestId" not in own and "reservationId" not in own, own
    countdown = status("player")["hunterProximity"]
    assert countdown["active"] and countdown["radiusMeters"] == HUNTER_PROXIMITY_RADIUS, countdown
    assert abs((moment(countdown["startedAt"]) - moment(joker["startedAt"])).total_seconds()) < 1, countdown
    assert abs((moment(countdown["endsAt"]) - moment(joker["deadline"])).total_seconds()) < 1, countdown
    # The controller (this audit) holds the lease and the game runs: the Tool watches.
    assert countdown["watching"] is True and "pausedReason" not in countdown, countdown
    remaining = (moment(countdown["endsAt"]) - datetime.now(timezone.utc)).total_seconds()
    assert default - 30 < remaining <= default, remaining
    watched = status("spectator")["hunterProximity"]
    assert [item["memberId"] for item in watched] == [player] and watched[0]["watching"] is True, watched
    assert watched[0]["radiusMeters"] == HUNTER_PROXIMITY_RADIUS, watched
    assert abs((moment(watched[0]["endsAt"]) - moment(joker["deadline"])).total_seconds()) < 1, watched
    assert "hunterProximity" not in json.dumps(status("hunter")), "hunters never see a hunter proximity joker"
    assert joker["deadline"] not in json.dumps(request("GET", "/game-jokers", credentials=credentials["hunter"]))
    # One at a time: a second start (request or operator) is refused while it is on.
    on = refusal("POST", "/game-requests", {**joker_request, "parameters": {"durationSeconds": short}},
                 credentials=credentials["player"])
    assert on.startswith("Your hunter proximity joker is"), on
    request("POST", start, {"memberId": player, "durationSeconds": short}, expected=409)
    started = [item for item in execution_events(session_id, last, "hunterProximity")
               if item["data"]["type"] == "started"]
    assert len(started) == 1, started
    assert {key: started[0]["data"][key] for key in ("hunterProximityId", "memberId", "durationSeconds", "requestId",
                                                      "overAllocated")} \
        == {"hunterProximityId": joker_id, "memberId": player, "durationSeconds": default,
            "requestId": submitted["id"], "overAllocated": False}, started
    assert started[0]["data"]["trackerId"] == members["player"]["trackerId"]

    # The alerts' contract: archived for the holder only, an entry alert with a push, the clear alert without.
    generation = request("POST", f"/game-notifications/session/{session_id}", {})["generation"]
    contract = {"id": "hp-contract-enter", "type": "hunterProximityEnter", "audience": "user", "occurredAt": iso(),
                "timeZone": "UTC", "message": "[12:00:00] 1 hunter within 150 m of you.",
                "recipientMemberId": player, "sourceMemberId": player}
    payload = {"gameSessionId": session_id, "generation": generation}
    for bad in ({"recipientMemberId": members["hunter"]["id"], "sourceMemberId": members["hunter"]["id"]},
                {"recipientMemberId": members["spectator"]["id"], "sourceMemberId": members["spectator"]["id"]},
                {"sourceMemberId": members["hunter"]["id"]}, {"audience": "session"},
                {"audience": "hunters"}, {"type": "hunterProximityClear", "audience": "nonHunters"}):
        request("POST", "/game-notifications", {**payload, "alert": {**contract, **bad}}, expected=400)
    for socket in sockets.values():
        drain(socket)
    pushes_before = outbox()
    delivered = effects(session_id, notifications={"generation": generation, "alerts": [contract]},
                        pushes=[{"memberId": player, "subject": "Hunter proximity", "message": contract["message"],
                                 "alertId": contract["id"]}])
    assert delivered["alerts"] == [{"alertId": contract["id"], "created": True}], delivered
    assert [item["status"] for item in delivered["pushes"]] == ["queued"], delivered
    wait_for_invalidation(sockets["player"], "game-notifications")
    assert "game-notifications" not in invalidations(sockets["hunter"], 0.5), "an alert for the holder leaked"
    clear = {**contract, "id": "hp-contract-clear", "type": "hunterProximityClear",
             "message": "[12:00:01] No hunter within 150 m any more."}
    effects(session_id, notifications={"generation": generation, "alerts": [clear]})
    assert outbox() == pushes_before + 1, "the clear alert sends no push"
    own_ids = {item["id"]: item["type"] for item in page(session_id, credentials["player"], limit=100)["items"]}
    assert (own_ids["hp-contract-enter"], own_ids["hp-contract-clear"]) \
        == ("hunterProximityEnter", "hunterProximityClear"), own_ids
    for key in ("hunter", "spectator"):
        assert not {"hp-contract-enter", "hp-contract-clear"} & {
            item["id"] for item in page(session_id, credentials[key], limit=100)["items"]}, key

    # Hunters inside (§15): the controlling Tool publishes the count with the holder's monitoring row; the server
    # shows it to the holder and the spectators, never to hunters. Here a row is published as the Tool would.
    proximity = f"/game-proximity/session/{session_id}"

    def publish_rows(rows, expected=200):
        state = request("GET", proximity)
        return request("PUT", proximity, {"expectedRevision": state["revision"], "grants": [], "circles": [],
                                          "members": rows}, expected=expected)

    def row(**fields):
        return {"memberId": player, "expiresAt": iso(minutes=5), **fields}

    def holder_view():
        return status("player")["hunterProximity"]

    def spectator_view():
        return next(item for item in status("spectator")["hunterProximity"] if item["memberId"] == player)

    since = iso(seconds=-30)
    for socket in sockets.values():
        drain(socket)
    publish_rows([row(huntersInside=2, huntersInsideSince=since, huntersOutdated=False)])
    wait_for_invalidation(sockets["player"], "game-status")
    assert "game-status" not in invalidations(sockets["hunter"], 0.5), "hunters were told about the count"
    for view in (holder_view(), spectator_view()):
        assert view["watching"] is True and view["huntersInside"] == 2 and "outdated" not in view, view
        assert abs((moment(view["huntersInsideSince"]) - moment(since)).total_seconds()) < 1, view
    assert "huntersInside" not in json.dumps(status("hunter")), "hunters never see the count"
    assert "huntersInside" not in json.dumps(request("GET", "/game-jokers", credentials=credentials["hunter"]))
    # A row that only counts is no monitoring state.
    assert "monitoring" not in status("player") and status("spectator")["monitoring"] == [], status("player")
    publish_rows([row(huntersInside=3, huntersInsideSince=iso(seconds=-5), huntersOutdated=False)])
    assert holder_view()["huntersInside"] == 3
    # Old locations keep the joker watching and say that the result may be wrong; a missing one pauses it.
    for location, hunters_old, outdated in (("stale", False, "own"), (None, True, "hunters"), ("stale", True, "both")):
        publish_rows([row(location=location, huntersInside=0, huntersOutdated=hunters_old)])
        for view in (holder_view(), spectator_view()):
            assert view["watching"] is True and view["outdated"] == outdated, view
        assert "outdated" not in json.dumps(status("hunter")), "hunters never see old locations"
    publish_rows([row(location="missing", huntersInside=0, huntersOutdated=True)])
    assert holder_view()["pausedReason"] == "ownGps" and "outdated" not in holder_view(), holder_view()
    assert spectator_view()["watching"] is False and "outdated" not in spectator_view()
    publish_rows([row(huntersInside=0, huntersOutdated=False)])
    assert holder_view()["huntersInside"] == 0 and "huntersInsideSince" not in holder_view(), holder_view()
    assert spectator_view()["huntersInside"] == 0 and "huntersInsideSince" not in spectator_view()
    # Invalid rows are refused, and the published row stays.
    for bad in ({"huntersInside": 1001, "huntersInsideSince": since, "huntersOutdated": False},
                {"huntersInside": -1, "huntersOutdated": False}, {"huntersInside": 2, "huntersOutdated": False},
                {"huntersInside": 0, "huntersInsideSince": since, "huntersOutdated": False},
                {"huntersInside": None, "huntersInsideSince": since}, {"huntersInside": 0},
                {"location": "stale", "huntersOutdated": False}, {}):
        publish_rows([row(**bad)], expected=400)
    assert holder_view()["huntersInside"] == 0
    publish_rows([])
    assert "huntersInside" not in holder_view() and "huntersInside" not in spectator_view()

    if watcher:
        watcher.alerts(joker_id, credentials, outbox, sockets)

    # API 16: an operator changes its length, counted from its start; the deadline moves, the accounting stays.
    changed = request("POST", f"{start}/{joker_id}/duration", {"durationSeconds": default * 2})
    assert changed["id"] == joker_id and changed["state"] == "active" and changed["durationSeconds"] == default * 2
    assert abs((moment(changed["deadline"]) - moment(changed["startedAt"])).total_seconds() - default * 2) < 1, \
        changed
    assert abs((moment(status("player")["hunterProximity"]["endsAt"]) - moment(changed["deadline"]))
               .total_seconds()) < 1
    assert abs((moment(status("spectator")["hunterProximity"][0]["endsAt"]) - moment(changed["deadline"]))
               .total_seconds()) < 1
    assert "hunterProximity" not in json.dumps(status("hunter"))
    assert inventory(default)["used"] == 1 and inventory(default)["available"] == 0
    assert refusal("POST", f"{start}/{joker_id}/duration", {"durationSeconds": 1}).endswith("stop it instead")
    request("POST", f"{start}/{joker_id}/duration", {"durationSeconds": 86401}, expected=400)
    request("POST", f"{start}/{joker_id + 100000}/duration", {"durationSeconds": 600}, expected=404)
    changes = wait_until(lambda: [item for item in execution_events(session_id, last, "hunterProximity")
                                  if item["data"]["type"] == "durationChanged"], 15, "No durationChanged event")
    assert changes[0]["data"]["previousDurationSeconds"] == default, changes

    # An operator stops it: it ends with "stopped" and is not returned; a second stop is refused.
    if tool_source:
        tool_client = tool_api_client(tool_source)
        ended = tool_client.stop_hunter_proximity(session_id, joker_id)
    else:
        ended = request("POST", f"{start}/{joker_id}/stop", {})
    assert ended["id"] == joker_id and ended["state"] == "ended" and ended["endReason"] == "stopped", ended
    request("POST", f"{start}/{joker_id}/stop", {}, expected=409)
    request("POST", f"{start}/{joker_id + 100000}/stop", {}, expected=404)
    request("POST", f"{start}/{joker_id}/duration", {"durationSeconds": default * 3}, expected=409)
    assert status("player")["hunterProximity"] == {"active": False}
    assert own_jokers()["hunterProximity"] is None
    assert status("spectator")["hunterProximity"] == []
    assert overview()[0]["state"] == "ended" and overview()[0]["endReason"] == "stopped"
    after_stop = inventory(default)
    assert after_stop["used"] == 1 and after_stop["available"] == 0, "a used joker is never returned"
    stopped_events = wait_until(lambda: [item for item in execution_events(session_id, last, "hunterProximity")
                                         if item["data"]["type"] == "ended"], 15, "No ended event")
    assert stopped_events[0]["data"]["endReason"] == "stopped", stopped_events
    if watcher:
        watcher.ended(stopped_events[0]["data"]["hunterProximityId"])

    # Beyond the allocation: any duration, only with overAllocate (here 1 min). While no Tool holds the lease the
    # holder is told that nobody watches. A catch ends the joker.
    refused = refusal("POST", start, {"memberId": player, "durationSeconds": 60})
    assert refused == f"No hunter proximity joker of this duration is available; choose {short} s", refused
    if tool_source:
        over = tool_client.start_hunter_proximity(session_id, player, 60, True)
    else:
        over = request("POST", start, {"memberId": player, "durationSeconds": 60, "overAllocate": True})
    assert over["state"] == "active" and over["durationSeconds"] == 60 and over["overAllocated"] is True, over
    assert over["requestId"] is None, over
    assert status("player")["hunterProximity"]["watching"] is True
    epoch = CONTROLLER["epoch"]
    release_controller()
    try:
        assert not request("GET", "/game-controller")["active"]
        paused = status("player")["hunterProximity"]
        assert paused["active"] and paused["watching"] is False and paused["pausedReason"] == "noController", paused
        assert status("spectator")["hunterProximity"][0]["watching"] is False
    finally:
        acquire_controller(resume=epoch)
    assert status("player")["hunterProximity"]["watching"] is True
    effects(session_id, operations=[{"type": "catch", "memberId": player, "actor": "audit"}])
    caught = overview()[0]
    assert caught["id"] == over["id"] and caught["state"] == "ended" and caught["endReason"] == "caught", caught
    refusal("POST", start, {"memberId": player, "durationSeconds": 60, "overAllocate": True})
    effects(session_id, operations=[{"type": "release", "memberId": player}])
    assert status("player")["hunterProximity"] == {"active": False}
    assert inventory(60)["overAllocated"] == 1 and inventory(60)["granted"] == 0

    # The deadline: a 6 s joker ends by itself; the status stops counting down, the server writes the event.
    last = last_event_id(session_id)
    quick = request("POST", start, {"memberId": player, "durationSeconds": short})
    assert quick["state"] == "active" and quick["durationSeconds"] == short and quick["overAllocated"] is False, quick
    assert abs((moment(quick["deadline"]) - moment(quick["startedAt"])).total_seconds() - short) < 1, quick
    began = time.monotonic()
    assert status("player")["hunterProximity"]["active"] is True
    if watcher:
        watcher.during(quick["id"])
    wait_until(lambda: not status("player")["hunterProximity"]["active"], 30, "The joker did not end")
    assert time.monotonic() - began >= short - 2, "the joker ended before its own length"
    assert status("player")["hunterProximity"] == {"active": False}
    assert status("spectator")["hunterProximity"] == []
    finished = wait_until(lambda: [item for item in execution_events(session_id, last, "hunterProximity")
                                   if item["data"]["type"] == "ended"], 20, "No ended event at the deadline")
    assert finished[0]["data"]["endReason"] == "deadline" and finished[0]["data"]["hunterProximityId"] == quick["id"]
    ended = next(item for item in overview() if item["id"] == quick["id"])
    assert ended["state"] == "ended" and ended["endReason"] == "deadline" and ended["endedAt"], ended
    request("POST", f"{start}/{quick['id']}/stop", {}, expected=409)
    if watcher:
        watcher.after_deadline(outbox, credentials)
    assert inventory(short)["used"] == 1 and inventory(short)["available"] == 0
    request("POST", start, {"memberId": player}, expected=409)
    request("POST", start, {"memberId": members["hunter"]["id"], "durationSeconds": 60, "overAllocate": True},
            expected=400)
    if watcher:
        watcher.close()
    stop_game(session_id)
    request("POST", start, {"memberId": player, "durationSeconds": 60, "overAllocate": True}, expected=409)
    delete_session(session_id)


def tool_api_client(tool_source):
    """The Tool's game-session gateway, carrying the audit's controller epoch."""
    sys.path.insert(0, tool_source)
    from traccar_game_manager.infrastructure.traccar.game_sessions import GameSessionApi
    return GameSessionApi(BASE, EMAIL, PASSWORD, transport=FencedRequests(),
                          epoch_provider=lambda: CONTROLLER["epoch"])


class ToolWatch:
    """The Tool's watching of hunter proximity jokers, run without its window against the real server.

    Real: the position uploads and reads, the Tool's ``MonitoringService`` with its ``HunterProximityWatcher``, the
    joker overview read through the Tool's ``hunter_proximity_jokers``, the alert and its text
    (``create_game_alert``, ``hunter_proximity_message``) and the Tool's ``GameAlertDelivery`` through
    ``TraccarClient`` and ``SessionEffects`` into the fenced effects endpoint. Only the window's thin handler is
    repeated here (``LiveSessionWindow._handle_hunter_proximity_event`` and ``_queue_personal_alert``): it logs the
    event and publishes the alert and its push (entry only) under the event's alert ID."""

    def __init__(self, tool_source, session_id, members):
        sys.path.insert(0, tool_source)
        from traccar_game_manager.application.live_session import notifications
        from traccar_game_manager.application.live_session.alert_delivery import GameAlertDelivery
        from traccar_game_manager.application.monitoring.models import HunterProximityWatch
        from traccar_game_manager.application.monitoring.service import MonitoringService
        from traccar_game_manager.domain.alert_text import AlertText
        from traccar_game_manager.domain.game.jokers import active_hunter_proximity_jokers, hunter_proximity_jokers
        from traccar_game_manager.domain.game.log_wording import WordingContext
        from traccar_game_manager.domain.monitoring.hunter_proximity import WatchedJoker
        from traccar_game_manager.domain.monitoring.rules import distance_meters
        from traccar_game_manager.infrastructure.platform.runtime import SystemClock
        from traccar_game_manager.infrastructure.traccar.client import TraccarClient
        from traccar_game_manager.infrastructure.traccar.effects import SessionEffects
        from traccar_game_manager.infrastructure.traccar.game_state import ServerGameStateRepository
        from traccar_game_manager.application.live_session.proximity import ProximityPublicationService
        from traccar_game_manager.ui.live_session.monitoring_log import MonitoringLog

        self.notifications, self.subject = notifications, AlertText.same("Hunter proximity")
        self.watch_type, self.watched_type = HunterProximityWatch, WatchedJoker
        self.active_jokers, self.read_jokers = active_hunter_proximity_jokers, hunter_proximity_jokers
        self.distance_meters = distance_meters
        self.session_id, self.base = session_id, f"/game-sessions/{session_id}"
        self.player_member = members["player"]["id"]
        self.holder, self.hunter = members["player"], members["hunter"]
        self.tracker_of = {item["id"]: item["trackerId"] for item in (self.holder, self.hunter)}
        self.received, self.published, self.warnings, self.log = [], [], [], []
        # What the Tool's window writes into the session log about each alert.
        self.monitoring_log = MonitoringLog(
            SimpleNamespace(record_log=lambda kind, title, detail="", **_fields: self.log.append((kind, title, detail)),
                            game_running=lambda: True, game_started_at=lambda: None,
                            coordinator=SimpleNamespace(
                                log_context=lambda: WordingContext(groups=HUNTER_GROUP_NAMES))),
            SimpleNamespace(_monitoring_device_for_id=lambda tracker: ({"id": tracker, "name": "Mia"}, "player"),
                            _participant_caught=lambda _tracker: False))
        transport = FencedRequests()
        self.client = TraccarClient(BASE, UPLOAD, EMAIL, PASSWORD, transport=transport)
        self.client.effects = SessionEffects(tool_api_client(tool_source), session_id,
                                             epoch_provider=lambda: CONTROLLER["epoch"])
        self.delivery = GameAlertDelivery()
        # The Tool's own publication of the members' monitoring rows (the window hands it each publication).
        api_client = tool_api_client(tool_source)
        self.client.game_state = ServerGameStateRepository(api_client, session_id)
        self.game_state = self.client.game_state.load()
        self.publisher = ProximityPublicationService(self.client, lambda: self.game_state)

        class Scheduler:
            def call_later(self, delay_ms, callback):
                return object()

            def cancel(self, handle):
                pass

        self.service = MonitoringService(
            self.client, SystemClock(), Scheduler(), stream_enabled=False, thread_factory=threading.Thread,
            event_sink=lambda kind, payload: self.received.append((kind, payload)), persist=lambda snapshot: None)
        self.service.configure(
            participant_ids=(self.holder["trackerId"],), hunter_ids=(self.hunter["trackerId"],),
            roles={self.holder["trackerId"]: "player", self.hunter["trackerId"]: "hunter"}, location_stale_minutes=5,
            hunter_proximity_provider=self.watch)
        self.service.running = self.service.connected = True

    def close(self):
        self.service.stop()

    def ended(self, joker_id):
        """The server's ``ended`` execution event of a joker: the Tool's window tells its monitoring to drop the state
        (``LiveSessionWindow.apply_execution_event``)."""
        self.service.end_hunter_proximity(joker_id)

    def watch(self):
        """What the Tool's window hands its monitoring: the active jokers by holder tracker, the radius from the
        session settings and whether this controller runs the game."""
        jokers = self.read_jokers(request("GET", self.base + "/jokers"), self.tracker_of.get)
        active = self.active_jokers(jokers, datetime.now(timezone.utc))
        radius = request("GET", self.base)["settings"]["settings"].get("game_settings", {}).get(
            "hunter_proximity_radius_m")
        running = request("GET", self.base + "/state")["state"] == "running" and CONTROLLER["epoch"] is not None
        return self.watch_type(jokers={tracker: self.watched_type(joker.id, joker.started_at, joker.deadline)
                                       for tracker, joker in active.items()},
                               radius_m=radius if isinstance(radius, int) and not isinstance(radius, bool) else None,
                               running=running)

    def latest(self, tracked):
        return request("GET", f"/positions?deviceId={tracked['trackerId']}")[-1]

    def distance(self):
        return self.distance_meters(self.latest(self.holder), self.latest(self.hunter))

    def drive(self):
        """Feed the trackers' real latest positions to the monitoring service; publish the alerts it produces."""
        positions = [self.latest(self.holder), self.latest(self.hunter)]
        mark = len(self.received)
        self.service.apply_positions(positions)
        events = [payload for kind, payload in self.received[mark:] if kind == "hunter_proximity"]
        for event in events:
            self.publish(event)
        publications = [payload for kind, payload in self.received[mark:] if kind == "monitoring_publication"]
        if publications:
            self.publisher.publish({}, publications[-1])
        return events

    def publish(self, event):
        notifications = self.notifications
        transition, enter = event["transition"], event["transition"] == "enter"
        assert event["holder"] == self.holder["trackerId"], event
        self.monitoring_log.hunter_proximity_alert(event)
        alert = notifications.create_game_alert(
            notifications.ALERT_TYPE_HUNTER_PROXIMITY_ENTER if enter else notifications.ALERT_TYPE_HUNTER_PROXIMITY_CLEAR,
            notifications.ALERT_AUDIENCE_USER,
            notifications.hunter_proximity_message(
                transition, HUNTER_GROUP_NAMES, radius_m=event["radius_m"], count=event["count"],
                already=event["already"]),
            alert_id=event["alert_id"], occurred_at=event["occurred_at"], time_zone="UTC",
            recipient_member_id=self.player_member, source_member_id=self.player_member)
        delivered = self.delivery.publish(
            self.client, {}, [alert], (), self.subject, warn=self.warnings.append, members=None,
            binding=self.delivery.binding(self.delivery.key(self.client, {})), push=enter)
        assert delivered and not self.warnings, self.warnings
        self.published.append((transition, event["alert_id"], alert["message"]))

    @staticmethod
    def alert_number(joker_id, alert_id):
        """The sequence of an alert ID ``hp-{joker}-{number}`` (time-anchored, never reused)."""
        prefix = f"hp-{joker_id}-"
        assert alert_id.startswith(prefix) and alert_id[len(prefix):].isdigit(), alert_id
        return int(alert_id[len(prefix):])

    def inside(self, credentials, count):
        """The holder's and the spectator's status as the Tool's publication left it: ``count`` hunters inside (with
        a recent since) or, for ``None``, no count at all."""
        listed = [item for item in request("GET", "/game-status", credentials=credentials["spectator"])[
            "status"]["hunterProximity"] if item["memberId"] == self.player_member]
        assert len(listed) == (1 if count is not None else len(listed)), listed
        views = [request("GET", "/game-status", credentials=credentials["player"])["status"]["hunterProximity"],
                 *listed]
        for view in views:
            if count is None:
                assert "huntersInside" not in view and "huntersInsideSince" not in view, view
                continue
            assert view["watching"] is True and view["huntersInside"] == count, view
            if count:
                age = (datetime.now(timezone.utc) - moment(view["huntersInsideSince"])).total_seconds()
                assert -2 < age < 120, view
            else:
                assert "huntersInsideSince" not in view, view
        assert "huntersInside" not in json.dumps(
            request("GET", "/game-status", credentials=credentials["hunter"])), "hunters never see the count"

    def joker_state(self, joker_id):
        return self.service.hunter_proximity.snapshot()["jokers"].get(str(joker_id))

    def alerts(self, joker_id, credentials, outbox, sockets):
        """A hunter moves inside and outside the radius: exactly one entry alert with a push, no repeated alert, the
        hysteresis, one clear alert without a push, and no second entry alert inside the 30 s cooldown."""
        baseline = outbox()
        for socket in sockets.values():
            drain(socket)
        place(self.holder, north(0))
        place(self.hunter, north(300))
        assert self.drive() == [] and self.published == [], "a hunter 300 m away must not alert"
        assert self.joker_state(joker_id)["started"] is True and self.joker_state(joker_id)["inside"] == []
        self.inside(credentials, 0)

        # Inside the radius: one entry alert, archived for the holder and pushed once.
        place(self.hunter, north(100))
        assert 90 < self.distance() < 110, self.distance()
        events = self.drive()
        assert [item["transition"] for item in events] == ["enter"], events
        entry = events[0]
        assert (entry["count"], entry["already"], entry["radius_m"]) == (1, False, HUNTER_PROXIMITY_RADIUS), entry
        enter_number = self.alert_number(joker_id, entry["alert_id"])
        entered_at = time.monotonic()
        self.inside(credentials, 1)
        assert outbox() == baseline + 1, "an entry alert sends one push"
        push = sql(f"SELECT recipientmemberid, message FROM tc_game_push_outbox WHERE gamesessionid={self.session_id}"
                   " AND subject='Hunter proximity' ORDER BY id DESC LIMIT 1").split("\t")
        assert int(push[0]) == self.player_member and push[1] == self.published[-1][2], push
        assert push[1].endswith("] 1 Tschugger within 150 m of you."), push
        assert self.log[-1] == ("hunter.close", "1 Tschugger within 150 m", "Alert of the Tschugger proximity joker"), \
            self.log
        wait_for_invalidation(sockets["player"], "game-notifications")
        assert "game-notifications" not in invalidations(sockets["hunter"], 0.5), "an alert for the holder leaked"
        archived = {item["id"]: item for item in page(self.session_id, credentials["player"], limit=100)["items"]}
        record = archived[entry["alert_id"]]
        assert (record["type"], record["audience"], record["recipientMemberId"]) \
            == ("hunterProximityEnter", "user", self.player_member), record
        assert record["message"] == push[1]
        for key in ("hunter", "spectator"):
            assert not any(item["id"].startswith("hp-")
                           for item in page(self.session_id, credentials[key], limit=100)["items"]), key
        # The same positions again, and a hunter at the edge (160 m, inside the 165 m hysteresis), change nothing.
        assert self.drive() == []
        place(self.hunter, north(160))
        assert 150 < self.distance() < 165, self.distance()
        assert self.drive() == [] and self.joker_state(joker_id)["inside"] == [self.hunter["trackerId"]]
        self.inside(credentials, 1)
        assert outbox() == baseline + 1

        # Beyond the hysteresis the last hunter leaves: one clear alert, archived without a push.
        place(self.hunter, north(300))
        events = self.drive()
        assert [item["transition"] for item in events] == ["clear"], events
        assert events[0]["count"] == 0, events
        self.inside(credentials, 0)
        assert self.alert_number(joker_id, events[0]["alert_id"]) > enter_number, "alert numbers only grow"
        assert outbox() == baseline + 1, "the clear alert sends no push"
        archived = {item["id"]: item for item in page(self.session_id, credentials["player"], limit=100)["items"]}
        clear = archived[events[0]["alert_id"]]
        assert clear["type"] == "hunterProximityClear" and clear["message"].endswith(
            "] No Tschugger within 150 m any more."), clear
        assert [item[0] for item in self.published] == ["enter", "clear"], self.published
        assert len({item[1] for item in self.published}) == 2, "an alert ID is never reused"
        assert self.log[-1] == ("hunter.close", "No Tschugger within 150 m any more",
                                "Alert of the Tschugger proximity joker"), self.log
        assert not self.warnings, self.warnings

        # Back inside within 30 s of the entry alert: it waits (no second push); leaving again sends nothing.
        place(self.hunter, north(100))
        events = self.drive()
        if time.monotonic() - entered_at < 28:
            assert events == [] and self.joker_state(joker_id)["waiting"] is True, events
            self.inside(credentials, 1)  # the published count follows every evaluation, unthrottled
            place(self.hunter, north(300))
            events = self.drive()
            if time.monotonic() - entered_at < 28:
                assert events == [] and self.joker_state(joker_id)["waiting"] is False, events
                self.inside(credentials, 0)
        if len(self.published) == 2:
            assert outbox() == baseline + 1
        place(self.hunter, north(300))
        self.drive()

    def during(self, joker_id):
        """A short joker started by an operator is watched like any other."""
        place(self.holder, north(0))
        place(self.hunter, north(300))
        assert self.drive() == [], "a hunter 300 m away must not alert"
        assert str(joker_id) in self.service.hunter_proximity.snapshot()["jokers"]

    def after_deadline(self, outbox, credentials):
        """Once the joker ended at its deadline the Tool forgets it: a hunter coming close alerts nobody."""
        before, published = outbox(), len(self.published)
        place(self.hunter, north(100))
        assert self.drive() == [] and len(self.published) == published
        assert self.service.hunter_proximity.snapshot() == {"jokers": {}}
        assert outbox() == before, "no push after the joker ended"
        assert request("GET", f"/game-proximity/session/{self.session_id}")["members"] == [], \
            "the count of an ended joker is not published any more"
        self.inside(credentials, None)
        place(self.hunter, north(300))


def main(tool_source=None):
    wait_for_server()
    admin_id = create_admin()
    fixtures = Fixtures()
    try:
        acquire_controller()
        request("GET", "/health", credentials=None)
        request("GET", "/game-notifications?gameSessionId=1", credentials=None, expected=401)
        session_id = create_game_session("session")
        other_id = create_game_session("other-session")
        execute(session_id)
        roles = {"player": "player", "supporter": "supporter", "hunter1": "hunter", "hunter2": "hunter",
                 "spectator": "spectator"}
        users, credentials, sockets = {}, {}, {}
        for key in roles:
            users[key], credentials[key] = fixtures.person(PREFIX + "-" + key)
        members = dict(zip(roles, add_members(session_id, *(
            (role, "Älice " + key if key == "player" else key, users[key]["id"]) for key, role in roles.items()))))
        trackers = {key: item for key, item in members.items() if item["trackerId"]}
        # A member of the other session, and an account without membership.
        other_user, other_credentials = fixtures.person(PREFIX + "-other")
        add_member(other_id, "player", "Other", other_user["id"])
        unrelated_user, unrelated = fixtures.account(PREFIX + "-unrelated")

        endpoint = f"/game-notifications/session/{session_id}"
        initial = request("POST", endpoint, {})
        assert request("POST", endpoint, {}) == initial
        assert initial["gameSessionId"] == session_id and initial["generation"]
        generation = initial["generation"]
        other_generation = request("POST", f"/game-notifications/session/{other_id}", {})["generation"]
        for key in roles:
            page(session_id, credentials[key])
            page(other_id, credentials[key], expected=403)
            # Writes are fenced; a member's failed lease check answers 403, so members learn nothing of the lease.
            request("POST", endpoint, {}, credentials=credentials[key], expected=403)
            sockets[key] = fixtures.socket(credentials[key])
        page(session_id, unrelated, expected=403)
        page(other_id, other_credentials)
        page(session_id, other_credentials, expected=403)
        for hunter_key in ("hunter1", "hunter2"):
            visible = {device["id"] for device in request("GET", "/devices", credentials=credentials[hunter_key])}
            assert {trackers["hunter1"]["trackerId"], trackers["hunter2"]["trackerId"]} <= visible
        audit_geofence_monitoring(session_id, trackers, roles, sockets, fixtures, tool_source)
        for socket in sockets.values():
            drain(socket)

        alert = {"id": "live", "type": "notificationTest", "audience": "session", "occurredAt": iso(),
                 "timeZone": "UTC", "message": "[12:00:00] Test notification: check that your phone plays a sound."}
        payload = {"gameSessionId": session_id, "generation": generation, "alert": alert}
        result = request("POST", "/game-notifications", payload)
        assert result["created"] and datetime.fromisoformat(
            result["item"]["occurredAt"].replace("Z", "+00:00")) == datetime.fromisoformat(
            alert["occurredAt"].replace("Z", "+00:00"))
        for socket in sockets.values():
            wait_for_invalidation(socket, "game-notifications")
        assert not request("POST", "/game-notifications", payload)["created"]
        request("POST", "/game-notifications", {**payload, "alert": {**alert, "message": "conflict"}}, expected=409)
        request("POST", "/game-notifications", {**payload, "gameSessionId": other_id}, expected=409)
        assert request("POST", "/game-notifications", {
            "gameSessionId": other_id, "generation": other_generation, "alert": alert})["created"]
        assert "game-notifications" not in invalidations(sockets["player"], 0.3), "Another session's alert leaked"

        # Alerts are archived inside effects deliveries as well, under the same rules.
        delivered = effects(session_id, notifications={"generation": generation, "alerts": [
            {**alert, "id": "delivered", "message": "[12:00:01] Delivered with effects."}]})
        assert delivered["alerts"] == [{"alertId": "delivered", "created": True}], delivered
        for socket in sockets.values():
            wait_for_invalidation(socket, "game-notifications")

        targeted_ids = {}
        for key, alert_type in (("player", "liveTrackingStarted"), ("supporter", "liveTrackingStopped"),
                                ("hunter1", "liveTrackingTargetsChanged"), ("hunter2", "geofenceExit")):
            target_id = "exit-" + key
            targeted_ids[key] = target_id
            targeted = {"id": target_id, "type": alert_type, "audience": "user", "occurredAt": iso(),
                        "timeZone": "UTC", "message": "[12:00:00] " + key + " left geofence Audit.",
                        "recipientMemberId": members[key]["id"], "sourceMemberId": members[key]["id"]}
            created = request("POST", "/game-notifications", {**payload, "alert": targeted})
            assert created["created"] and created["item"]["recipientMemberId"] == members[key]["id"]
            wait_for_invalidation(sockets[key], "game-notifications")
            for other_key, socket in sockets.items():
                if other_key != key:
                    assert "game-notifications" not in invalidations(socket, 0.3), \
                        f"A targeted alert for {key} invalidated {other_key}"
        for key in roles:
            private_ids = {record["id"] for record in page(session_id, credentials[key], generation=generation,
                                                           limit=100)["items"]}
            expected_private = {targeted_ids[key]} if key in targeted_ids else set()
            assert private_ids.intersection(targeted_ids.values()) == expected_private, key
            assert {"live", "delivered"} <= private_ids
        request("POST", "/game-notifications", {**payload, "alert": {
            **alert, "id": "spectator-targeted", "type": "geofenceExit", "audience": "user",
            "recipientMemberId": members["spectator"]["id"], "sourceMemberId": members["spectator"]["id"]}},
            expected=400)
        request("POST", "/game-notifications", {**payload, "alert": {
            **alert, "id": "mismatched", "type": "geofenceExit", "audience": "user",
            "recipientMemberId": members["player"]["id"], "sourceMemberId": members["supporter"]["id"]}},
            expected=400)

        for audience in ("nonHunters", "hunters"):
            role_alert = {**alert, "id": "speedhunt-" + audience, "type": "speedhunt", "audience": audience,
                          "message": "[12:00:00] Speedhunt: Ping 2 out of 4 sent."
                          + (" Participant: Älice speedhunt identity." if audience == "hunters" else "")}
            assert request("POST", "/game-notifications", {**payload, "alert": role_alert})["created"]
            assert not request("POST", "/game-notifications", {**payload, "alert": role_alert})["created"]
        for key in roles:
            current = page(session_id, credentials[key])
            role_records = [record for record in current["items"] if record["id"].startswith("speedhunt-")]
            assert len(role_records) == 1, key
            named = key.startswith("hunter") or key == "spectator"
            assert role_records[0]["audience"] == ("hunters" if named else "nonHunters")
            assert ("Älice speedhunt identity" in json.dumps(current, ensure_ascii=False)) == named

        received_ids = {}
        for key, audience, source_key in (
                ("player", "livePlayer", "supporter"), ("supporter", "liveSupporter", "player"),
                ("hunter1", "liveHunter", "player"), ("hunter2", "liveHunter", "supporter"),
                ("spectator", "liveSpectator", "player")):
            received_ids[key] = set()
            types = ("livePingReceived", "livePingEnded", "livePingTargetsChanged") if key == "spectator" else (
                "livePingReceived", "livePingEnded")
            for alert_type in types:
                received = {**alert, "id": "received-" + key + "-" + alert_type, "type": alert_type,
                            "audience": audience, "recipientMemberId": members[key]["id"],
                            "sourceMemberId": members[source_key]["id"],
                            "message": "[12:00:00] Live ping from Älice. Reason: Public transport."}
                received_ids[key].add(received["id"])
                assert request("POST", "/game-notifications", {**payload, "alert": received})["created"]
                assert not request("POST", "/game-notifications", {**payload, "alert": received})["created"]
            request("POST", "/game-notifications", {**payload, "alert": {
                **received, "id": "received-invalid-role", "type": "livePingReceived",
                "audience": "livePlayer" if key != "player" else "liveHunter"}}, expected=400)
            request("POST", "/game-notifications", {**payload, "alert": {
                **received, "id": "received-invalid-source", "type": "livePingReceived",
                "sourceMemberId": members["hunter1"]["id"]}}, expected=400)
        all_received_ids = set().union(*received_ids.values())
        for key in received_ids:
            own = {record["id"] for record in page(session_id, credentials[key])["items"]}
            assert own.intersection(all_received_ids) == received_ids[key], key

        # Identity: a tracker replacement keeps the member's personal history; a member without its person ends their
        # access; another role is a new member, which does not carry the old member's personal history.
        replace_tracker(session_id, members["player"]["id"])
        own = {record["id"] for record in page(session_id, credentials["player"])["items"]}
        assert received_ids["player"] | {targeted_ids["player"]} <= own
        set_person(session_id, members["player"]["id"], None)
        page(session_id, credentials["player"], expected=403)
        set_person(session_id, members["player"]["id"], users["player"]["id"])
        assert targeted_ids["player"] in {record["id"] for record in page(session_id, credentials["player"])["items"]}
        retire(session_id, members["supporter"]["id"])
        changed = add_member(session_id, "hunter", "supporter as hunter", users["supporter"]["id"])
        assert changed["id"] != members["supporter"]["id"] and changed["userId"] == users["supporter"]["id"]
        own = {record["id"] for record in page(session_id, credentials["supporter"])["items"]}
        assert not own.intersection(received_ids["supporter"] | {targeted_ids["supporter"]})
        assert "speedhunt-hunters" in own and "speedhunt-nonHunters" not in own
        # Alerts to a retired member are refused.
        assert "retired" in refusal("POST", "/game-notifications", {**payload, "alert": {
            **alert, "id": "to-retired", "type": "geofenceExit", "audience": "user", "recipientMemberId": members["supporter"]["id"],
            "sourceMemberId": members["supporter"]["id"]}}, expected=409)

        for invalid_type in ("geofenceEnter", "deviceOverspeed"):
            request("POST", "/game-notifications", {**payload, "alert": {
                **alert, "id": "invalid-" + invalid_type, "type": invalid_type, "audience": "user",
                "recipientMemberId": members["player"]["id"], "sourceMemberId": members["player"]["id"]}},
                expected=400)
        # MySQL's default text collation must not merge opaque, case-only IDs.
        for alert_id in ("CaseId", "caseid"):
            case_payload = {**payload, "alert": {**alert, "id": alert_id}}
            assert request("POST", "/game-notifications", case_payload)["created"]
            assert not request("POST", "/game-notifications", case_payload)["created"]
        for zone in ("GMT+02:00", "+02:00", "SystemV/EST5EDT"):
            request("POST", "/game-notifications", {**payload, "alert": {**alert, "timeZone": zone}}, expected=400)
        request("POST", "/game-notifications", {**payload, "alert": {**alert, "occurredAt": "1900-01-01T00:00:00Z"}},
                expected=400)
        # Full history beyond one page; listing never generates pushes.
        for index in range(205):
            record = {**alert, "id": "old-" + str(index), "occurredAt": "2026-01-01T12:00:00.123Z"}
            request("POST", "/game-notifications", {**payload, "alert": record})
        total = int(sql(f"SELECT COUNT(*) FROM tc_game_notifications WHERE gamesessionid={session_id}"))
        cursor, ids = "0", []
        while True:
            current = page(session_id, generation=generation, after=cursor)
            assert len(current["items"]) <= 100
            ids.extend(record["id"] for record in current["items"])
            cursor = current["nextCursor"]
            if not current["hasMore"]:
                break
        assert len(ids) == len(set(ids)) == total > 225
        assert sql("SELECT COUNT(*) FROM tc_game_push_outbox WHERE gamesessionid=" + str(session_id)) == "0"
        player_count = len(page(session_id, credentials["player"], limit=500)["items"])

        for socket in sockets.values():
            socket.close()
        fixtures.sockets.clear()
        restart_server()
        # A server restart ends the lease, not the game; the old epoch is refused until control is resumed,
        # which needs no takeover since nobody acquired control meanwhile.
        stale = CONTROLLER["epoch"]
        assert request("GET", f"/game-sessions/{session_id}/state")["state"] == "running"
        rename(session_id, members["player"]["id"], "stale", epoch=stale, expected=423)
        assert acquire_controller(resume=stale)["lease"]["epoch"] == stale + 1
        execute(session_id)
        recovered = page(session_id, credentials["player"], generation=generation, limit=500)
        assert recovered["generation"] == generation and len(recovered["items"]) == player_count

        # Nobody in an open session can be deleted; a member whose person left and was deleted keeps its history.
        hunter2 = users["hunter2"]["id"]
        request("DELETE", f"/users/{hunter2}", expected=409)
        request("DELETE", f"/game-people/{hunter2}", expected=409)
        set_person(session_id, members["hunter2"]["id"], None)
        request("DELETE", f"/game-people/{hunter2}", expected=204)
        fixtures.people.remove(hunter2)
        assert member(session_id, members["hunter2"]["id"])["userId"] is None
        assert int(sql(f"SELECT COUNT(*) FROM tc_game_notifications WHERE gamesessionid={session_id}")) == total
        by_id = {record["id"]: record for record in page(session_id, limit=500)["items"]}
        assert by_id["exit-hunter2"]["recipientMemberId"] == members["hunter2"]["id"]
        assert by_id["exit-hunter2"]["recipientLabel"]
        assert "live" in by_id
        page(session_id, limit=501, expected=400)

        reset = {"expectedGeneration": generation, "replacementGeneration": str(uuid4())}
        race = {**payload, "alert": {**alert, "id": "racing"}}

        def insert_racing():
            try:
                return request("POST", "/game-notifications", race)
            except AssertionError as error:
                assert "returned 409" in str(error)

        with ThreadPoolExecutor(max_workers=2) as pool:
            insertion = pool.submit(insert_racing)
            replacement = pool.submit(request, "POST", endpoint + "/reset", reset)
            insertion.result()
            replacement.result()
        assert request("POST", endpoint + "/reset", reset)["generation"] == reset["replacementGeneration"]
        request("POST", "/game-notifications", payload, expected=409)
        assert not page(session_id)["items"]
        request("POST", "/game-notifications", {**payload, "generation": reset["replacementGeneration"]})
        assert page(other_id)["items"], "A reset must leave other sessions' history alone"
        # The reset deleted the earlier generation: only the alert archived since is left.
        assert [item["id"] for item in page(session_id)["items"]] == ["live"]
        assert sql(f"SELECT COUNT(*) FROM tc_game_notifications WHERE gamesessionid={session_id}") == "1"
        request("DELETE", f"/game-sessions/{session_id}", expected=409)
        stop_game(session_id)
        delete_session(session_id)
        assert sql(f"SELECT COUNT(*) FROM tc_game_notifications WHERE gamesessionid={session_id}") == "0"
        page(session_id, credentials["player"], expected=403)
        audit_hunter_proximity(fixtures, tool_source)
        print("MySQL/HTTP notification audit passed: member and session authorization, fencing, private targeted "
              "invalidations, hunter-group visibility, real geofence events without native links, alerts in "
              "effects deliveries, timestamps, case-sensitive IDs, hunter/spectator speedhunt names, live "
              "recipients, tracker replacement, a member without its person and a new member under another role, "
              "retired recipients, "
              "pagination, server restart, idempotency, history after account deletion, reset races and session "
              "deletion, and the hunter proximity joker (alert radius and durations, grant, request and approval, "
              "status countdown and hunters inside (published monitoring row, its 400 cases) for the holder and spectators but never hunters, alert contract, operator stop and "
              "start beyond the allocation, a catch, a lost controller and the end at the deadline).")
        if tool_source:
            print("Tool monitoring audit passed: healthy position websocket, enter/exit polling for player, "
                  "supporter and two hunters, admin-only web subscriptions keyed by game session, no member "
                  "native events, original event IDs, and report/websocket deduplication.")
            print("Tool hunter proximity audit passed: real positions of moved trackers through the Tool's "
                  "monitoring and watcher, one entry alert with a push, no repeat, hysteresis at the edge, one "
                  "clear alert without a push, no second entry alert within the cooldown, the holder's and spectators' hunters-inside count published by the Tool's monitoring row (1 after the entry, 0 after the clear, gone after the deadline), alerts published "
                  "through the Tool's alert delivery, and nothing after the deadline.")
    finally:
        delete_game_sessions()
        fixtures.remove()
        release_controller()
        delete_admin(admin_id)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tool-source", help="Traccar Tool src directory for the real monitoring audit")
    main(parser.parse_args().tool_source)
