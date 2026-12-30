"""Headless Traccar Tool end-to-end audit against a model-2 server; creates and removes only its own fixtures.

Run against the full Docker profile with Traccar Tool's virtual environment:

    cd traccar/scripts && ../../Traccar-Tool/venv_traccar/bin/python tool_end_to_end_integration.py \\
        --tool-source ../../Traccar-Tool/src

It drives the Tool's own composition, not HTTP calls of its own: the server connection with the controller lease,
the session repository, the device-list editor's document (Excel import, a member who gets another group) with the
session's setup (preview, server rejections and conflicts), the phase of the session, the timetable editor's
document (changesets, server rejections, conflicts, Excel round trip, the execution toggle), the Traccar client with
the session's effects and game state, and the game services that need no window. See ``game_notification_integration``
for the environment, the temporary administrator and the invited people. Pushes reach only accounts without push
tokens.
"""

import argparse
from dataclasses import replace
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import sys
import tempfile
import time
from zoneinfo import ZoneInfo

import game_notification_integration as api


class Progress:
    def __init__(self):
        self.lines = []

    def write(self, message):
        self.lines.append(str(message))


GROUPS = {"player": "Players", "supporter": "Supporters", "hunter": "Hunters"}


def write_device_list(path, rows):
    """A device-list workbook, written by the Tool's exporter."""
    from traccar_game_manager.application.ports.session_setup import DeviceListExport
    from traccar_game_manager.infrastructure.files.device_list import ExcelDeviceListWorkbooks
    ExcelDeviceListWorkbooks().write(path, DeviceListExport(tuple(rows), tuple(GROUPS.values())))


def main(tool_source):
    sys.path.insert(0, tool_source)
    from traccar_game_manager.app.connection import (
        ConnectionHolder, connect_to_server, effects_factory, fenced_transport_factory, game_state_factory)
    from traccar_game_manager.domain.server_profiles import ServerProfile
    from traccar_game_manager.domain.session.document import validate_session_document
    from traccar_game_manager.domain.session.factory import default_session_template
    from traccar_game_manager.infrastructure.traccar.factory import TraccarClientFactory
    from traccar_game_manager.infrastructure.traccar.transport import RequestsTransport

    api.wait_for_server()
    admin_id = api.create_admin()
    fixtures = api.Fixtures()
    connection = None
    session_id = None
    tmp = tempfile.TemporaryDirectory()
    try:
        profile = ServerProfile(id="audit", name="Audit", web_url=api.BASE, client_url=api.UPLOAD,
                                username=api.EMAIL)
        connection = connect_to_server(profile, api.PASSWORD, transport_factory=RequestsTransport)
        lease = connection.controller.snapshot()
        assert lease.controlling and lease.epoch, lease
        api.CONTROLLER["epoch"] = lease.epoch
        holder = ConnectionHolder()
        holder.connection = connection
        clients = TraccarClientFactory(fenced_transport_factory(holder, RequestsTransport), effects_factory(holder),
                                       game_state_factory(holder))

        name = api.PREFIX + "-tool"
        session = default_session_template(name)
        session["local_tz"] = "UTC"
        session["game_settings"].update({"pings_per_speedhunt": 4, "break_duration_minutes": 10})
        session = connection.sessions.create(name, validate_session_document(session, name))
        session_id = connection.sessions.session_id(name)
        api.GAME_SESSION_IDS.append(session_id)
        session["traccar-server"] = profile.server_mapping(api.PASSWORD)

        accounts = setup_flow(connection, fixtures, name, session_id, Path(tmp.name) / "devices.xlsx")
        timetable_flow(connection, name, session_id, tmp.name)
        game_flow(connection, clients, session, name, session_id, accounts, profile)
        cleanup_session(connection, clients, session, name, session_id)
    finally:
        try:
            api.delete_game_sessions()
            fixtures.remove()
        finally:
            if connection is not None:
                connection.close(5)
            api.CONTROLLER["epoch"] = None
            api.delete_admin(admin_id)
            tmp.cleanup()


def setup_flow(connection, fixtures, name, session_id, path):
    """The device list in the Tool's grid document, previewed and applied with the session's setup; returns how each
    member's person signs in, by role and number."""
    from traccar_game_manager.app.device_list import create_device_list_document
    from traccar_game_manager.application.ports.session_setup import SetupConflict, SetupRejected
    from traccar_game_manager.application.session_management.setup import APPLIED
    from traccar_game_manager.domain.session.setup import SetupRequest

    prefix = api.PREFIX[-12:]
    roster = [("Anna", "player", 1), ("Ben", "player", 2), ("Sue", "supporter", 1), ("Hugo", "hunter", 1),
              ("Hanna", "hunter", 2)]
    sign_in = {display: fixtures.person(f"{prefix} {display}")[1] for display, _role, _number in roster}
    write_device_list(path, [(display, f"{prefix} {display}", str(number), GROUPS[role])
                             for display, role, number in roster])
    service = connection.setup_for(name)
    document = create_device_list_document(service, session_name=name, server_url=api.BASE, groups=lambda: GROUPS,
                                           closed_reason=str)

    def reload_document():
        document.apply_load(document.load_task()())

    def request():
        assert not document.problems(), document.problems()
        return SetupRequest(document.base.revision, GROUPS, {}, document.places())

    reload_document()
    assert document.base.revision == 0 and not document.dirty()
    imported = document.apply_import(document.import_task(path)())
    assert imported.warnings == () and document.dirty(), imported
    # The preview names what would happen and changes nothing.
    first = request()
    previewed = service.preview(first)
    assert [change.action for change in previewed.changes] == ["create"] * 5, previewed
    assert api.request("GET", f"/game-sessions/{session_id}/members") == []
    # The real server refuses a list that breaks its rules (422, every broken rule) and stores nothing.
    twice = replace(first.places[0], name="anna", number=7)
    try:
        service.apply(replace(first, places=(*first.places, twice)))
        raise AssertionError("A duplicate name and person were stored")
    except SetupRejected as refused:
        assert [(item["index"], item["code"]) for item in refused.errors] == [
            (5, "duplicateName"), (5, "duplicatePerson")], refused.errors
    applied = service.apply(first)
    assert applied.state == APPLIED and applied.setup.revision == 1, applied
    try:
        service.apply(first)
        raise AssertionError("A stale setup was applied")
    except SetupConflict:
        pass
    reload_document()
    assert not document.dirty() and len(document.rows) == 5
    assert service.preview(request()).changes == ()
    connection.phases().open(session_id)

    def active():
        return {(item["role"], item["number"]): item for item in api.request(
            "GET", f"/game-sessions/{session_id}/members") if item["state"] == "active"}

    members = active()
    assert {key: item["displayName"] for key, item in members.items()} == {
        (role, number): display for display, role, number in roster}, members
    devices = {device["id"]: device for device in api.request("GET", "/devices")}
    for (role, number), member in members.items():
        device = devices[member["trackerId"]]
        assert member["userId"] and device["name"] == f"{GROUPS[role]} {number} ({member['displayName']})", device
        assert device["attributes"]["traccarToolRole"] == role, device
        assert device["attributes"]["traccarToolRoleNumber"] == number, device
        # Role and number identify a member only within its session: the marker names the session.
        assert device["attributes"]["traccarToolGameSessionId"] == session_id, device
    resources = api.request("GET", f"/game-sessions/{session_id}/resources")
    copies = {row["deviceId"] for row in resources["mirrors"]}
    assert copies and all(devices[device_id]["attributes"]["traccarToolMirror"] for device_id in copies)
    # Everybody signs in and reads their own member's status; hunters see players and supporters as copies only.
    real = {member["trackerId"] for (role, _number), member in members.items() if role != "hunter"}
    for (role, number), member in members.items():
        credentials = sign_in[member["displayName"]]
        status = api.request("GET", "/game-status", credentials=credentials)
        assert (status["role"], status["number"]) == (role, number), status
        visible = {device["id"] for device in api.request("GET", "/devices", credentials=credentials)}
        assert member["trackerId"] in visible, (role, visible)
        assert visible & copies and (role != "hunter" or not visible & real), (role, visible)

    # Another group: Hanna, hunter 2, becomes player 3. A member's role never changes, so hunter 2 is retired and a new
    # member is created with the same person.
    hanna = members[("hunter", 2)]
    row = next(item for item in document.rows if item.member == hanna["id"])
    document.apply_edits({(row.key, "role"): GROUPS["player"], (row.key, "number"): "3"})
    moved = service.preview(request())
    assert [(change.action, change.role, change.number) for change in moved.changes] == [
        ("retire", "hunter", 2), ("create", "player", 3)], moved
    assert service.apply(request()).state == APPLIED
    after = active()
    assert ("hunter", 2) not in after and after[("player", 3)]["id"] != hanna["id"]
    assert after[("player", 3)]["userId"] == hanna["userId"] and after[("player", 3)]["trackerId"] != hanna["trackerId"]
    assert api.request("GET", "/game-status", credentials=sign_in["Hanna"])["memberId"] == after[("player", 3)]["id"]
    assert {key: item["id"] for key, item in members.items() if key != ("hunter", 2)} \
        == {key: item["id"] for key, item in after.items() if key != ("player", 3)}, "somebody else became a new member"
    print("Tool setup passed: controller lease at connection, session creation, the device list edited in the Tool's "
          "document (Excel import), its preview, a real 422 naming every broken rule, a real 409, applying and opening, "
          "trackers and copies with role and session markers, everybody's sign-in, copies only for hunters, a second "
          "run without changes, and a group change retiring hunter 2 and creating player 3.")
    return {key: sign_in[item["displayName"]] for key, item in after.items()}


def timetable_flow(connection, name, session_id, tmp):
    """The timetable editor's document against the server: the Tool's own load, diff, save, rejection marking,
    reload-and-re-apply, Excel export and import, and the execution toggle with its events."""
    from zoneinfo import ZoneInfo

    from traccar_game_manager.app.live_session import create_timetable_document
    from traccar_game_manager.application.grid_documents import CONFLICT, SAVED
    from traccar_game_manager.domain.game.log_wording import WordingContext, entry_from_row

    zone = ZoneInfo("UTC")

    def document():
        made = create_timetable_document(connection.timetable_for(name), session_name=name,
                                         server_url=connection.api.web_url, time_zone=zone, controlling=lambda: True)
        made.apply_load(made.load_task()())
        return made

    def save(made):
        task = made.save_task()
        if not callable(task):
            return task
        try:
            result = task()
        except Exception as error:  # noqa: BLE001 - the document maps the port's errors to an outcome
            return made.save_failed(error)
        outcome = made.apply_save(result)
        made.apply_load(made.load_task()())
        return outcome

    editor = document()
    _participants, candidates = editor.roster()
    names = {label.split(" (")[0]: member_id for member_id, label in candidates}
    # Hanna is player 3 since the setup above.
    assert set(names) == {"Anna", "Ben", "Hanna", "Sue"}, candidates
    editor.set_participants([names["Anna"], names["Ben"], names["Sue"]])
    soon = editor.server_now().replace(microsecond=0) + timedelta(seconds=40)
    editor.insert_row(soon)
    start = (editor.server_now() + timedelta(minutes=10)).replace(second=0, microsecond=0)
    added, _skipped = editor.generate_rows(start.strftime("%Y-%m-%d %H:%M"),
                                           (start + timedelta(minutes=10)).strftime("%Y-%m-%d %H:%M"), 5)
    assert added == 3, added
    later = [row.key for row in editor.draft.rows if row.slot_id is None and row.scheduled_at >= start]
    editor.apply_edits({(later[0], names["Anna"]): " 2h ", (later[0], names["Ben"]): "", (later[1], names["Sue"]): "b"})
    outcome = save(editor)
    assert outcome.kind == SAVED, outcome
    # Saved rows are keyed by their slot from now on.
    by_time = {row.scheduled_at: row.key for row in editor.draft.rows}
    later = [by_time[start + timedelta(minutes=minutes)] for minutes in (0, 5, 10)]
    assert all(key.startswith("s") for key in later), later
    stored = connection.api.get_timetable(session_id)
    cells = {(slot["scheduledAt"][11:16], entry["memberId"]): entry["content"] for slot in stored["slots"]
             for entry in slot["entries"]}
    assert cells[(start.strftime("%H:%M"), names["Anna"])] == "2H", cells
    assert (start.strftime("%H:%M"), names["Ben"]) not in cells, "a blank cell is no cell"
    assert cells[(start.strftime("%H:%M"), names["Sue"])] == "p", "generated rows are filled with p"
    assert len(stored["participants"]) == 3 and len(stored["slots"]) == 4, stored

    # A row that locked on the server while this Tool's clock lagged: the server refuses it as frozen, and the
    # Tool leaves that row's edit out, saves the rest under a new change ID and names the row.
    near = editor.draft.row_for_slot(min(slot["id"] for slot in stored["slots"]))
    time.sleep(max(0.0, (near.scheduled_at - editor.server_now()).total_seconds() - 12))
    editor._offset -= timedelta(minutes=2)
    editor.apply_edits({(near.key, names["Anna"]): "b", (later[2], names["Sue"]): "2S"})
    outcome = save(editor)
    assert outcome.kind == SAVED and "came too late" in outcome.message, outcome
    saved = connection.api.get_timetable(session_id)
    assert saved["revision"] == stored["revision"] + 1, saved
    cells = {(slot["id"], entry["memberId"]): entry["content"] for slot in saved["slots"] for entry in slot["entries"]}
    assert cells.get((near.slot_id, names["Anna"])) != "b", cells
    assert cells[(int(later[2][1:]), names["Sue"])] == "2S", cells
    editor.apply_load(editor.load_task()())

    # Another editor saves first: this one reloads and re-applies its changes; a removed row's change is listed.
    other = document()
    other.delete_rows([later[1]])
    outcome = save(other)
    assert outcome.kind == SAVED, outcome
    editor.apply_edits({(later[1], names["Ben"]): "2P", (later[2], names["Anna"]): "47.1, 8.5 | 2p"})
    assert save(editor).kind == CONFLICT
    reapplied = editor.apply_reapply(editor.reapply_task()())
    assert len(reapplied.skipped) == 1 and "removed meanwhile" in reapplied.skipped[0], reapplied
    assert save(editor).kind == SAVED
    contents = {entry["content"] for slot in connection.api.get_timetable(session_id)["slots"]
                for entry in slot["entries"]}
    assert "47.1,8.5|2P" in contents, contents

    # Excel: the exported draft imports again onto the same slots, with nothing to save.
    path = Path(tmp) / "timetable.xlsx"
    editor.export_task(path)()
    imported = editor.import_task(path)()
    result = editor.apply_import(imported)
    assert not result.unmatched, result
    assert not editor.dirty(), (result, editor.status())

    # The toggle writes timetable events the session log shows in the Tool's wording; leave it off and empty.
    timetable = connection.timetable_for(name)
    after = max((item["id"] for item in connection.api.events_after(session_id)), default=None)
    timetable.set_execution(True)
    timetable.set_execution(False)
    events = [item for item in connection.api.events_after(session_id, after) if item["category"] == "timetable"]
    shown = [entry_from_row(item, WordingContext(time_zone=zone)).title for item in events]
    assert shown == ["Timetable switched on", "Timetable switched off"], shown
    editor.apply_load(editor.load_task()())
    editor.delete_rows([row.key for row in editor.draft.rows])
    assert save(editor).kind == SAVED
    print("Tool timetable editor passed: participants and generated rows saved as one changeset with canonical "
          "cells, a row frozen on the server while the Tool's clock lagged left out with the rest saved, a "
          "conflict reloaded and re-applied with the change that no longer applies listed, an Excel export that "
          "imports onto the same slots, and the execution toggle's events in the session log's wording.")


def game_flow(connection, clients, session, name, session_id, accounts, profile):
    """Catches, a Live Ping, live tracking, a hunter relay, a server restart and a controller handover through the
    Tool's client, effects, game state and controller lease."""
    from traccar_game_manager.app.connection import connect_to_server
    from traccar_game_manager.application.game_actions.catches import CatchService
    from traccar_game_manager.infrastructure.traccar.game_sessions import GameControllerLockedError
    from traccar_game_manager.infrastructure.traccar.transport import RequestsTransport

    started = connection.api.set_game_state(session_id, "running")
    assert started["state"] == "running", started
    client = clients.from_session(session)
    requests = connection.requests_for(name)
    state = client.load_game_state()
    members = {item["displayName"]: item for item in api.request("GET", f"/game-sessions/{session_id}/members")
               if item["state"] == "active"}
    trackers = {display: item["trackerId"] for display, item in members.items()}
    api.new_keys(session_id, *(item["id"] for item in members.values()))
    anna_tracker = trackers["Anna"]
    anna = state.member_for_tracker(anna_tracker)
    assert anna is not None and anna.role == "player" and anna.number == 1, anna
    ben_view = accounts[("player", 2)]
    hunter_view = accounts[("hunter", 1)]

    def member_of(tracker_id):
        member = client.load_game_state().member_for_tracker(tracker_id)
        return member.id if member is not None else None

    # Catch and release through the catch service's typed operations.
    transition = CatchService().transition([], [anna_tracker], trackers.values())
    client.deliver_effects(operations=transition.operations(member_of, actor="Audit operator"))
    overview = api.request("GET", "/game-status", credentials=ben_view)["status"]["participantOverview"]
    assert next(item for item in overview if item["memberId"] == anna.id)["caught"] is True, overview
    release = CatchService().transition([anna_tracker], [], trackers.values())
    client.deliver_effects(operations=release.operations(member_of))
    overview = api.request("GET", "/game-status", credentials=ben_view)["status"]["participantOverview"]
    assert next(item for item in overview if item["memberId"] == anna.id)["caught"] is False, overview

    # A Live Ping: a live upload the server runs; its first delivered sample is ping 1 of a new run (a pool
    # joker). The Tool only starts and stops it, with the intents its live window builds.
    from traccar_game_manager.application.tracking.live_uploads import live_upload_ended, live_upload_started
    from traccar_game_manager.domain.game.log_wording import WordingContext, entry_from_row
    requests.change_jokers(None, "speedhunt", 2, "audit")
    after = connection.api.events_after(session_id, None)
    last_event = after[-1]["id"] if after else None
    started = client.deliver_effects(operations=[live_upload_started(
        "speedhuntPing", member_id=anna.id, audiences=("hunters",), interval_seconds=2,
        deadline=datetime.now(timezone.utc) + timedelta(minutes=2))])
    upload = next(item for item in started["operations"] if item["operation"] == "liveUploadStarted")["id"]
    api.upload(anna.id, 47.37, 8.54)
    deadline = time.time() + 30
    target = {}
    while time.time() < deadline:
        target = next(item for item in api.request("GET", "/game-status", credentials=hunter_view)["status"][
            "participants"] if item["memberId"] == anna.id)
        if target["speedhunt"]["pings"] == 1:
            break
        time.sleep(1)
    assert target["speedhunt"]["running"] and target["speedhunt"]["live"] and target["speedhunt"]["pings"] == 1, target
    shared = api.request("GET", f"/devices/{api.copy_of(session_id, anna.id, role='hunter')}")
    assert api.request("GET", f"/positions?id={shared['positionId']}")[0]["latitude"] == 47.37, shared
    zone = ZoneInfo(session.get("local_tz") or "UTC")
    shown = [entry_from_row(item, WordingContext(time_zone=zone))
             for item in connection.api.events_after(session_id, last_event) if item["category"] == "live"]
    assert (shown[0].title, shown[0].members) == ("Live ping started", (anna.id,)), shown
    assert any(entry.count == 1 and "live ping to hunters" in entry.detail.lower() for entry in shown), shown
    for credentials in (ben_view, accounts[("player", 1)]):
        speedhunt = api.request("GET", "/game-status", credentials=credentials)["status"]["speedhunt"]
        assert speedhunt["active"] and speedhunt["pingCount"] == 1, speedhunt
    client.deliver_effects(operations=[live_upload_ended(upload, "stopped"),
                                       {"type": "runEnded", "targetMemberId": anna.id, "outcome": "terminated",
                                        "reason": "audit"}])
    history = api.request("GET", "/game-status/speedhunt-history", credentials=hunter_view)
    assert history["runs"][0]["pings"][0]["mode"] == "live", history

    # Manual live tracking: hunters see the share with the operator's reason; players never do.
    manual = client.deliver_effects(operations=[live_upload_started(
        "manual", member_id=anna.id, audiences=("hunters",), interval_seconds=15,
        deadline=datetime.now(timezone.utc) + timedelta(minutes=5), reason="Public transport")])
    manual_id = next(item for item in manual["operations"] if item["operation"] == "liveUploadStarted")["id"]
    shares = api.request("GET", "/game-status", credentials=hunter_view)["status"]["liveShares"]
    assert [(item["memberId"], item["reason"]) for item in shares] == [(anna.id, "Public transport")], shares
    assert "Public transport" not in json.dumps(api.request("GET", "/game-status", credentials=ben_view))
    client.deliver_effects(operations=[live_upload_ended(manual_id, "stopped")])

    # A one-off hunter relay is the Tool's relay intent: the server reads Hugo's tracker and writes his position to
    # Anna's per-hunter mirror, using her joker in the same transaction (the Tool sends no position).
    from traccar_game_manager.application.game_actions.relay import relay_intent
    from traccar_game_manager.application.tracking.pings import ping_outcomes
    requests.change_jokers(anna.id, "hunterPositions", 1, "audit")
    hugo = trackers["Hugo"]
    api.upload(members["Hugo"]["id"], 47.2, 8.4)
    deadline = time.monotonic() + 15
    while (api.request("GET", f"/positions?deviceId={hugo}") or [{}])[-1].get("latitude") != 47.2:
        assert time.monotonic() < deadline, "Hugo's position was not stored"
        time.sleep(0.2)
    relayed = ping_outcomes(client.deliver_effects(pings=[relay_intent(anna.id)]))[0]
    assert relayed.delivered == ("hunters",) and relayed.jokers[0]["overAllocated"] is False, relayed
    shown = api.request(
        "GET", f"/devices/{api.copy_of(session_id, members['Hugo']['id'], member_id=anna.id)}")
    assert api.request("GET", f"/positions?id={shown['positionId']}")[0]["latitude"] == 47.2, shown
    own = api.request("GET", "/game-jokers", credentials=accounts[("player", 1)])
    assert next(item for item in own["inventories"] if item["type"] == "hunterPositions")["used"] == 1

    # A server restart ends the lease, not the game: the Tool loses control, re-acquires it with a new epoch
    # (nobody acquired control meanwhile), and the game state (running; catch history, the run with its live
    # ping, live uploads, jokers) is unchanged.
    before = api.request("GET", f"/game-sessions/{session_id}/snapshot")["state"]
    epoch = connection.controller.snapshot().epoch
    api.restart_server()
    connection.controller.tick()
    try:
        client.deliver_effects(operations=[])
        lost = False
    except Exception:
        lost = True
    assert connection.api.game_state(session_id)["state"] == "running"
    resumed = connection.controller.tick()
    if not resumed.controlling:
        resumed = connection.controller.tick()
    assert resumed.controlling and resumed.epoch == epoch + 1 and resumed.resumed >= 1, resumed
    api.CONTROLLER["epoch"] = resumed.epoch
    after = api.request("GET", f"/game-sessions/{session_id}/snapshot")["state"]
    for key in ("catches", "runs", "liveUploads", "breaks", "statistics"):
        assert before[key] == after[key], (key, before[key], after[key])
    assert len(before["catches"]) == 1 and before["catches"][0].get("releasedAt"), before["catches"]
    reloaded = client.load_game_state()
    assert reloaded.member_for_tracker(anna_tracker).id == anna.id

    # A controller handover: another Tool takes over; this Tool's writes are refused until it takes back control.
    other = connect_to_server(profile, api.PASSWORD, transport_factory=RequestsTransport)
    try:
        assert not other.controller.snapshot().controlling
        taken = other.controller.take_over()
        assert taken.controlling and taken.epoch == resumed.epoch + 1, taken
        refused = False
        try:
            client.deliver_effects(operations=[{"type": "catch", "memberId": anna.id}])
        except GameControllerLockedError:
            refused = True
        except Exception as error:  # noqa: BLE001 - the effects adapter may wrap the refusal
            refused = "423" in str(error) or "control" in str(error).lower()
        assert refused, "the previous holder's delivery must be refused after a takeover"
        assert next(item for item in api.request("GET", "/game-status", credentials=ben_view)["status"][
            "participantOverview"] if item["memberId"] == anna.id)["caught"] is False
        connection.controller.tick()
        back = connection.controller.take_over()
        assert back.controlling and back.epoch == taken.epoch + 1, back
        api.CONTROLLER["epoch"] = back.epoch
        assert connection.api.game_state(session_id)["state"] == "running"
    finally:
        other.close(5)
    print("Tool game flow passed: catch and release by member, a Live Ping the server runs (started with the "
          "Tool's intent, ping 1 delivered by the server's first sample of a real position, starting a run with a "
          "pool joker, its live events in the session log's wording) and its history, manual live tracking with the "
          "reason for hunters only, a "
          "hunter relay using the participant's joker, a server restart (control lost%s, re-acquired "
          "automatically with a new epoch, game still running, game state unchanged), and a controller handover "
          "with the previous holder refused while the game keeps running."
          % (" and writes refused" if lost else ""))



def cleanup_session(connection, clients, session, name, session_id):
    """The Tool's "Delete session": the server deletes it with its trackers, copies and groups. The people stay."""
    from traccar_game_manager.app.maintenance import create_session_deletion_service
    members = api.request("GET", f"/game-sessions/{session_id}/members")
    resources = api.request("GET", f"/game-sessions/{session_id}/resources")
    api.stop_game(session_id)
    progress = Progress()
    try:
        create_session_deletion_service(clients.from_session(session), name, progress.write,
                                        session_repository=connection.sessions).delete_session()
        assert connection.jobs.flush(30)
    except Exception:
        print("CLEANUP PROGRESS", "\n".join(progress.lines)[-3000:])
        raise
    api.GAME_SESSION_IDS.remove(session_id)
    api.request("GET", f"/game-sessions/{session_id}", expected=404)
    left = {device["id"] for device in api.request("GET", "/devices")} & {
        *(item["trackerId"] for item in members), *(row["deviceId"] for row in resources["mirrors"])}
    assert not left, ("The deletion left devices", left)
    left = {group["id"] for group in api.request("GET", "/groups")} & {row["groupId"] for row in resources["groups"]}
    assert not left, ("The deletion left groups", left)
    people = {item["id"] for item in api.request("GET", "/game-people")}
    taking_part = {item["userId"] for item in members if item["state"] == "active"}
    assert len(taking_part) == 5 and taking_part <= people, "The deletion took somebody's account"
    print("Tool session deletion passed: the session with its trackers, copies and groups is gone, the people stay.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tool-source", required=True, help="Traccar Tool src directory")
    main(parser.parse_args().tool_source)
