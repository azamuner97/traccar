"""Local MySQL/HTTP drawing audit of game data model 2; creates and removes only its own fixtures.

Run against the full Compose stack. Who may draw and share follows the settings of the open session: members with the
same role who share see and edit each other's drawings, the spectator sees its session's drawings, and former members
and other sessions see nothing. Uses the notification audit's isolated administrator and HTTP helpers. No pushes,
existing-account mutations, database resets, or volume deletion.
"""

import json
import time

import game_notification_integration as api

# Traccar's generic SecurityException mapper returns 400 for resource denials.
ACCESS_DENIED = 400
ROLES = ("player", "supporter", "hunter")


def expect_drawing_invalidation(socket):
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        message = json.loads(socket.recv())
        if "drawings" in message.get("invalidate", []):
            return
    raise AssertionError("Drawing permissions were not invalidated on the peer websocket")


def main():
    api.wait_for_server()
    admin_id = api.create_admin()
    fixtures = api.Fixtures()
    try:
        api.acquire_controller()
        settings = {"drawing_tools_enabled": dict.fromkeys(ROLES, True),
                    "drawing_group_sharing": dict.fromkeys(ROLES, False)}
        session_id = api.create_game_session("drawing-session", settings)
        other_id = api.create_game_session("drawing-other-session", {
            "drawing_tools_enabled": dict.fromkeys(ROLES, True), "drawing_group_sharing": dict.fromkeys(ROLES, True)})
        accounts, drawings = {}, {}
        keys = [(role, number) for role in ROLES for number in (1, 2)]
        for role, number in keys:
            accounts[(role, number)], _credentials = fixtures.person(f"{api.PREFIX}-{role}{number}")
        accounts["spectator"], _credentials = fixtures.person(api.PREFIX + "-spectator")
        members = dict(zip((*keys, "spectator"), api.add_members(session_id, *(
            (role, f"{role} {number}", accounts[(role, number)]["id"]) for role, number in keys),
            ("spectator", "Spectator", accounts["spectator"]["id"]))))
        # The sharing switch alone grants nothing: only members of the same session share drawings.
        accounts["other"], _credentials = fixtures.person(api.PREFIX + "-other")
        api.add_members(other_id, ("player", "Placeholder", None), ("hunter", "Other", accounts["other"]["id"]))
        accounts["unrelated"], _credentials = fixtures.account(
            api.PREFIX + "-unrelated", attributes={"traccarToolShareGroupDrawings": True})

        def credentials(key):
            return accounts[key]["email"], api.PASSWORD

        line = {"type": "line", "color": "#FF0000",
                "geometry": {"type": "LineString", "coordinates": [[7, 46], [8, 47]]}}
        text = {"type": "text", "color": "#00FF00", "text": "Owner text", "textSize": 16,
                "geometry": {"type": "Point", "coordinates": [7, 46]}}
        for role in ROLES:
            drawings[role] = [api.request("POST", "/drawings", payload, credentials=credentials((role, 1)))
                              for payload in (line, text)]
            assert api.request("GET", "/drawings", credentials=credentials((role, 2))) == []
            api.request("GET", "/drawings/" + str(drawings[role][0]["id"]), credentials=credentials((role, 2)),
                        expected=ACCESS_DENIED)
        # A new drawing records the session its owner takes part in.
        assert api.sql("SELECT DISTINCT gamesessionid FROM tc_drawings WHERE id IN ("
                       + ",".join(str(item["id"]) for items in drawings.values() for item in items) + ")") \
            == str(session_id)
        settings["drawing_tools_enabled"] = {"player": False, "supporter": False, "hunter": True}
        settings["drawing_group_sharing"]["hunter"] = True
        api.config(session_id, settings)
        hunter_visible = api.request("GET", "/drawings", credentials=credentials(("hunter", 2)))
        assert len(hunter_visible) == 2 and all(row["canEdit"] and row["canDelete"] for row in hunter_visible)
        for role in ("player", "supporter"):
            own = api.request("GET", "/drawings", credentials=credentials((role, 1)))
            assert len(own) == 2 and all(not row["canEdit"] and not row["canDelete"] for row in own)
            assert api.request("GET", "/drawings", credentials=credentials((role, 2))) == []
        socket = fixtures.socket(credentials(("hunter", 2)))
        for role in ROLES:
            settings["drawing_tools_enabled"][role] = True
            settings["drawing_group_sharing"][role] = True
        api.config(session_id, settings)
        for role in ROLES:
            peer = credentials((role, 2))
            visible = api.request("GET", "/drawings", credentials=peer)
            assert {row["id"] for row in visible} == {row["id"] for row in drawings[role]}
            assert all(row["canEdit"] and row["canDelete"] for row in visible)
            for drawing in drawings[role]:
                path = "/drawings/" + str(drawing["id"])
                fetched = api.request("GET", path, credentials=peer)
                changes = ({"geometry": {"type": "LineString", "coordinates": [[7.1, 46.1], [8.1, 47.1]]}}
                           if drawing["type"] == "line" else {
                               "geometry": {"type": "Point", "coordinates": [7.2, 46.2]},
                               "text": "Teammate text", "textSize": 24})
                updated = api.request("PUT", path, {**fetched, "ownerId": accounts[(role, 2)]["id"],
                                                    "ownerName": "forged", "color": "#0000FF", **changes},
                                      credentials=peer)
                assert updated["ownerId"] == accounts[(role, 1)]["id"]
                assert updated["ownerName"] == accounts[(role, 1)]["name"]
                assert updated["color"] == "#0000FF" and updated["canEdit"] and updated["canDelete"]
                assert all(updated[key] == value for key, value in changes.items())
                persisted = api.request("GET", path, credentials=credentials((role, 1)))
                assert all(persisted[key] == value for key, value in changes.items())
            for other in ("other", "unrelated", ("supporter", 2) if role == "hunter" else ("hunter", 2)):
                api.request("GET", path, credentials=credentials(other), expected=ACCESS_DENIED)
                api.request("PUT", path, text, credentials=credentials(other), expected=ACCESS_DENIED)
                api.request("DELETE", path, credentials=credentials(other), expected=ACCESS_DENIED)
                assert drawing["id"] not in {row["id"] for row in api.request(
                    "GET", "/drawings", credentials=credentials(other))}
        spectator_rows = api.request("GET", "/drawings", credentials=credentials("spectator"))
        assert len(spectator_rows) == 6 and all(not row["canEdit"] and not row["canDelete"]
                                                for row in spectator_rows)
        api.request("PUT", "/drawings/" + str(drawings["hunter"][0]["id"]), line,
                    credentials=credentials("spectator"), expected=ACCESS_DENIED)
        assert len(api.request("GET", "/drawings")) >= 6
        user = api.request("GET", "/users/" + str(accounts[("hunter", 2)]["id"]))
        api.request("PUT", "/users/" + str(user["id"]), {**user, "attributes": {
            **user["attributes"], "traccarToolShareGroupDrawings": False}},
            credentials=credentials(("hunter", 2)), expected=ACCESS_DENIED)

        # Drain pre-existing invalidations so the next assertion proves revocation.
        api.drain(socket, 0.3)
        settings["drawing_group_sharing"]["hunter"] = False
        api.config(session_id, settings)
        expect_drawing_invalidation(socket)
        assert api.request("GET", "/drawings", credentials=credentials(("hunter", 2))) == []
        api.request("PUT", "/drawings/" + str(drawings["hunter"][0]["id"]), line,
                    credentials=credentials(("hunter", 2)), expected=ACCESS_DENIED)
        api.request("PUT", "/drawings/" + str(drawings["hunter"][0]["id"]), line,
                    credentials=credentials(("hunter", 1)))
        settings["drawing_tools_enabled"]["player"] = False
        api.config(session_id, settings)
        assert api.request("GET", "/drawings", credentials=credentials(("player", 2))) == []
        api.request("POST", "/drawings", line, credentials=credentials(("player", 1)), expected=ACCESS_DENIED)
        own = api.request("GET", "/drawings", credentials=credentials(("player", 1)))
        assert len(own) == 2 and all(not row["canEdit"] and not row["canDelete"] for row in own)
        settings["drawing_tools_enabled"]["player"] = True
        settings["drawing_group_sharing"]["player"] = True
        settings["drawing_group_sharing"]["hunter"] = True
        api.config(session_id, settings)
        # A former member (retired) no longer shares; the drawings stay with their owner.
        api.retire(session_id, members[("supporter", 2)]["id"])
        assert api.request("GET", "/drawings", credentials=credentials(("supporter", 2))) == []
        assert len(api.request("GET", "/drawings", credentials=credentials(("supporter", 1)))) == 2
        for role in ("player", "hunter"):
            api.request("DELETE", "/drawings/" + str(drawings[role][1]["id"]), credentials=credentials((role, 2)),
                        expected=204)
        # Deleting the session deletes its drawings.
        api.delete_session(session_id)
        assert api.sql(f"SELECT COUNT(*) FROM tc_drawings WHERE gamesessionid={session_id}") == "0"
        print("Drawing integration passed: switches from the session's settings; drawings recorded with the "
              "owner's session; private and same-role shared line/text access by membership; ownership "
              "preservation; role/session isolation and markers that grant nothing; disabled tools; revocation "
              "websocket invalidation; protected sharing switch; spectator/admin permissions; former members; "
              "teammate deletion; deletion with the session.")
    finally:
        api.delete_game_sessions()
        fixtures.remove()
        api.release_controller()
        api.delete_admin(admin_id)


if __name__ == "__main__":
    main()
