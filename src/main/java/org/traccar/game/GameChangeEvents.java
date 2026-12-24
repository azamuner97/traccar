/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The execution events of changes that people make to a game (log-redesign-plan.md 4.6 and 4.9), each with
 * {@code data.type}:
 * <ul>
 * <li>{@code request}: {@code submitted}, {@code approved}, {@code rejected}, {@code cancelled}, {@code expired} or
 * {@code failed}. A request that succeeds has no event: its effect has one with the {@code requestId}.</li>
 * <li>{@code speedhunt}: {@code started}, {@code ping} (a live ping has its {@code live} event instead) and
 * {@code ended}.</li>
 * <li>{@code relay} {@code sent}: a one-off hunter relay delivered; {@code groupSent}: a group hunter ping did.</li>
 * <li>{@code catch}: {@code added} and {@code removed}.</li>
 * <li>{@code control}: {@code acquired}, {@code takenOver}, {@code released} and {@code expired}, while a game runs
 * and in its session.</li>
 * <li>{@code timetable} {@code edited}, {@code settings} {@code changed} and {@code member} {@code added},
 * {@code renamed}, {@code tracker}, {@code account} and {@code retired}: only once the game started, not for the
 * setup before it ({@link #started}).</li>
 * <li>{@code push}: {@code failed} and {@code uncertain}.</li>
 * </ul>
 * Jokers have {@link GameJokerEvents}. The events go to administrators only and hold neither credentials nor account
 * data. The English {@code message} is the Tool's fallback.
 */
public final class GameChangeEvents {

    public static final String SUBMITTED = "submitted";

    public static final String STARTED = "started";
    public static final String PING = "ping";
    public static final String ENDED = "ended";

    public static final String SENT = "sent";
    public static final String GROUP_SENT = "groupSent";

    public static final String ADDED = "added";
    public static final String REMOVED = "removed";

    public static final String ACQUIRED = "acquired";
    public static final String TAKEN_OVER = "takenOver";
    public static final String RELEASED = "released";
    public static final String EXPIRED = "expired";

    public static final String EDITED = "edited";
    public static final String CHANGED = "changed";

    public static final String RENAMED = "renamed";
    public static final String TRACKER = "tracker";
    public static final String ACCOUNT = "account";
    public static final String RETIRED = "retired";

    private static final int TEXT = 512;
    private static final int PUSH_TEXT = 200;
    private static final int SETTING_KEY = 200;
    private static final int SETTING_VALUE = 100;
    private static final String HIDDEN = "(hidden)";

    /** Settings that may hold a secret or an account: only that they changed is written. */
    private static final Pattern PRIVATE_SETTING = Pattern.compile(
            "(?i).*(passw|secret|token|credential|api_?key|e-?mail|login|user_?name).*");
    /** A device token or key that a notification service may name in its error. */
    private static final Pattern LONG_TOKEN = Pattern.compile("[A-Za-z0-9_:.=+/-]{32,}");

    private GameChangeEvents() {
    }

    /** Whether the session's game was started since its creation or last reset, so that a change is no setup. */
    static boolean started(GameTransaction transaction, long sessionId) throws SQLException {
        return GameExecutionService.running(transaction, sessionId) || transaction.first("SELECT data"
                + " FROM tc_game_session_logs WHERE gamesessionid = ? AND source = ? AND category = ?"
                + " AND (data LIKE ? OR data LIKE ?) ORDER BY id DESC",
                rows -> rows.getString(1).contains("\"type\":\"gameStarted\""), sessionId, GameLogService.SERVER,
                GameEvent.GAME, "%\"type\":\"gameStarted\"%", "%\"type\":\"gameReset\"%").orElse(false);
    }

    private static String reason(String reason) {
        return GameEventData.because(reason);
    }

    // Requests ----------------------------------------------------------------------------------------------

    /** What a request asks for, inside a sentence; {@code target} is the participant of a speedhunt request. */
    private static String wish(GameTransaction transaction, GameRequest request, String target) throws SQLException {
        return switch (request.type()) {
            case GameRequest.STATIC_PING -> "a speedhunt ping of " + target;
            case GameRequest.LIVE_PING -> "a live speedhunt ping of " + target;
            case GameRequest.STOP_LIVE_PING -> "the end of the live speedhunt ping of " + target;
            case GameRequest.TERMINATE -> "the end of the speedhunt on " + target;
            case GameRequest.HUNTER_POSITIONS -> "the " + GameMemberRepository.hunters(transaction,
                    request.gameSessionId(), "hunter") + " positions";
            case GameRequest.GROUP_HUNTER_PING -> "a group " + GameMemberRepository.hunters(transaction,
                    request.gameSessionId(), "hunter") + " ping";
            case GameRequest.BREAK -> request.plannedBreak() ? "a planned break" : "a break";
            case GameRequest.FAKE_PING -> "a fake ping";
            default -> "the hunter proximity joker";
        };
    }

    /**
     * A request was submitted, or its status became {@code type}; {@code reason} is the message its requester sees.
     */
    static void request(GameTransaction transaction, GamePublisher publisher, GameRequest request, String type,
                        String reason, String detail) throws SQLException {
        long sessionId = request.gameSessionId();
        GameEventData data = new GameEventData(type);
        data.put("requestId", request.id()).code("requestType", request.type());
        String target = request.targetLabel();
        if (request.targetMemberId() != null) {
            target = data.person(transaction, sessionId, request.targetMemberId());
        } else {
            data.code("displayName", GameEventData.displayName(target));
        }
        String requester = request.requesterLabel();
        if (request.requesterMemberId() != null) {
            requester = GameMemberRepository.find(transaction, sessionId, request.requesterMemberId())
                    .map(GameMember::displayName).orElse(requester);
        }
        data.put("requesterMemberId", request.requesterMemberId())
                .code("requesterName", GameEventData.displayName(requester))
                .put("approvalRequired", request.approvalRequired())
                .text("reason", reason, TEXT).text("detail", detail, TEXT);
        JsonNode parameters = request.parameters();
        for (String field : List.of("startsAt", "durationSeconds", "scheduledAt", "entryId", "pingNumber")) {
            JsonNode value = parameters == null ? null : parameters.get(field);
            if (value != null && (value.isTextual() || value.isIntegralNumber())) {
                data.set(field, value);
            }
        }
        String who = GameEventData.displayName(requester);
        String wish = wish(transaction, request, target);
        String message;
        if (SUBMITTED.equals(type)) {
            message = who + " asked for " + wish
                    + (Boolean.TRUE.equals(request.approvalRequired()) ? "; it needs approval." : ".");
        } else {
            String text = GameEventData.text(reason, TEXT);
            String extra = GameEventData.text(detail, TEXT);
            message = "The request of " + who + " for " + wish + (GameRequest.FAILED.equals(type) ? " " : " was ")
                    + (GameRequest.EXPIRED.equals(type) ? "closed" : type)
                    + reason(text == null ? extra : extra == null || extra.equals(text) ? text
                            : text + " (" + extra + ")");
        }
        data.write(transaction, publisher, sessionId, GameEvent.REQUEST, message);
    }

    // Speedhunts --------------------------------------------------------------------------------------------

    private static List<String> audiences(GameState.Run run) {
        List<String> result = new ArrayList<>();
        if (run.toHunters()) {
            result.add(TimetableInstruction.HUNTERS);
        }
        if (run.toPlayers()) {
            result.add(TimetableInstruction.PLAYERS);
        }
        if (run.toSupporters()) {
            result.add(TimetableInstruction.SUPPORTERS);
        }
        return result;
    }

    /** " to Tschugger and Anarchist:in": a run's audiences by their group names. */
    private static String recipients(GameTransaction transaction, long sessionId, GameState.Run run)
            throws SQLException {
        Map<String, String> groups = GameMemberRepository.groupNames(transaction, sessionId);
        List<String> names = new ArrayList<>();
        if (run.toHunters()) {
            names.add(groups.getOrDefault(GameMember.HUNTER, TimetableInstruction.HUNTERS));
        }
        if (run.toPlayers()) {
            names.add(groups.getOrDefault(GameMember.PLAYER, TimetableInstruction.PLAYERS));
        }
        if (run.toSupporters()) {
            names.add(groups.getOrDefault(GameMember.SUPPORTER, TimetableInstruction.SUPPORTERS));
        }
        return names.isEmpty() ? "" : " to " + GameEventData.list(names);
    }

    static void speedhuntStarted(GameTransaction transaction, GamePublisher publisher, long sessionId,
                                 GameState.Run run, boolean overAllocated, Integer limit) throws SQLException {
        GameEventData data = new GameEventData(STARTED);
        data.put("runId", run.id());
        String name = data.person(transaction, sessionId, run.targetMemberId());
        data.strings("audiences", audiences(run)).name("actor", run.startedBy()).put("requestId", run.requestId())
                .put("overAllocated", overAllocated).put("limit", limit);
        String who = GameEventData.name(run.startedBy());
        data.write(transaction, publisher, sessionId, GameEvent.SPEEDHUNT, "The speedhunt on " + name + " started"
                + (who == null ? "" : " (by " + who + ")") + "; its pings go"
                + recipients(transaction, sessionId, run)
                + (overAllocated ? ". It used a joker beyond the allocation." : "."));
    }

    static void speedhuntPing(GameTransaction transaction, GamePublisher publisher, long sessionId,
                              GameState.Run run, int number, Integer limit, String source, Long requestId)
            throws SQLException {
        GameEventData data = new GameEventData(PING);
        data.put("runId", run.id());
        String name = data.person(transaction, sessionId, run.targetMemberId());
        data.put("pingNumber", number).put("limit", limit).strings("audiences", audiences(run))
                .code("source", source).put("requestId", requestId);
        String how = switch (source) {
            case GameState.OPERATOR_FAKE -> " with the operator's coordinate";
            case GameState.JOKER_FAKE -> " with the coordinate of a fake ping joker";
            default -> "";
        };
        data.write(transaction, publisher, sessionId, GameEvent.SPEEDHUNT, "Speedhunt ping " + number
                + (limit == null ? "" : " of " + limit) + " of " + name + " sent"
                + recipients(transaction, sessionId, run) + how + ".");
    }

    static void speedhuntEnded(GameTransaction transaction, GamePublisher publisher, long sessionId,
                               GameState.Run run, String outcome, String reason) throws SQLException {
        int pings = GameStateRepository.lastPingNumber(transaction, sessionId, run.id());
        GameEventData data = new GameEventData(ENDED);
        data.put("runId", run.id());
        String name = data.person(transaction, sessionId, run.targetMemberId());
        data.code("outcome", outcome).text("reason", reason, TEXT).put("pings", pings);
        data.write(transaction, publisher, sessionId, GameEvent.SPEEDHUNT, "The speedhunt on " + name + " was "
                + outcome + " after " + pings + (pings == 1 ? " ping" : " pings") + reason(reason));
    }

    // Relays ------------------------------------------------------------------------------------------------

    /** A one-off hunter relay reached its recipient; {@code joker} is the reservation it used, if any. */
    static void relaySent(GameTransaction transaction, GamePublisher publisher, long sessionId, long recipientId,
                          int hunters, Long requestId, GameJokerRepository.Reservation joker) throws SQLException {
        GameEventData data = new GameEventData(SENT);
        String name = data.person(transaction, sessionId, recipientId);
        data.put("hunters", hunters).put("requestId", requestId)
                .put("reservationId", joker == null ? null : (Long) joker.id())
                .put("jokerUsed", joker != null).put("overAllocated", joker != null && joker.overAllocated());
        data.write(transaction, publisher, sessionId, GameEvent.RELAY, name + " received the positions of " + hunters
                + " " + GameMemberRepository.hunters(transaction, sessionId, hunters == 1 ? "hunter" : "hunters")
                + (joker == null ? "." : ", with a joker" + (joker.overAllocated() ? " beyond the allocation." : ".")));
    }

    /**
     * A group hunter ping reached {@code recipients}, whom {@code audience} ({@link GameSettings#OWN_GROUP} or
     * {@link GameSettings#BOTH_GROUPS}) chose; the holder is one of them unless they could not be reached.
     */
    static void groupRelaySent(GameTransaction transaction, GamePublisher publisher, long sessionId, long holderId,
                               List<Long> recipients, String audience, int hunters, Long requestId,
                               GameJokerRepository.Reservation joker) throws SQLException {
        GameEventData data = new GameEventData(GROUP_SENT);
        String name = data.person(transaction, sessionId, holderId);
        ArrayNode reached = JsonNodeFactory.instance.arrayNode();
        recipients.forEach(reached::add);
        data.set("recipients", reached).code("audience", audience).put("hunters", hunters)
                .put("requestId", requestId).put("reservationId", joker == null ? null : (Long) joker.id())
                .put("jokerUsed", joker != null).put("overAllocated", joker != null && joker.overAllocated());
        String group = GameMemberRepository.hunters(transaction, sessionId, "hunter");
        data.write(transaction, publisher, sessionId, GameEvent.RELAY, "The group " + group + " ping of " + name
                + " sent the positions of " + hunters + " "
                + GameMemberRepository.hunters(transaction, sessionId, hunters == 1 ? "hunter" : "hunters") + " to "
                + recipients.size() + (recipients.size() == 1 ? " person" : " people")
                + (joker == null ? "." : ", with a joker."));
    }

    // Catches -----------------------------------------------------------------------------------------------

    /** A participant was caught ({@code type} {@link #ADDED}) or is back in the game ({@link #REMOVED}). */
    static void caught(GameTransaction transaction, GamePublisher publisher, long sessionId, long memberId,
                       String type, long catchId, String actor) throws SQLException {
        GameEventData data = new GameEventData(type);
        String name = data.person(transaction, sessionId, memberId);
        data.put("catchId", catchId).name("actor", actor);
        data.write(transaction, publisher, sessionId, GameEvent.CATCH, name
                + (ADDED.equals(type) ? " was caught and is out of the game." : " is back in the game."));
    }

    // Control of the game -----------------------------------------------------------------------------------

    /** Who holds or held control: the lease's epoch, account and computer. */
    record Controller(long epoch, String user, String computer) {

        private String label() {
            String who = GameEventData.name(user);
            String where = GameEventData.name(computer);
            return (who == null ? "an operator" : who) + (where == null ? "" : " on " + where);
        }
    }

    /**
     * Control of the game changed. {@code previous} is who lost it with a takeover; {@code restart} says that the
     * server's restart ended it, not a lease that was not renewed.
     */
    record Control(String type, Controller controller, Controller previous, boolean restart) {
    }

    static void control(GameTransaction transaction, GamePublisher publisher, long sessionId, Control change)
            throws SQLException {
        Controller controller = change.controller();
        GameEventData data = new GameEventData(change.type());
        data.put("epoch", controller.epoch()).name("user", controller.user()).name("computer", controller.computer());
        if (change.previous() != null) {
            data.name("previousUser", change.previous().user())
                    .name("previousComputer", change.previous().computer());
        }
        if (change.restart()) {
            data.put("restart", true);
        }
        String who = controller.label();
        data.write(transaction, publisher, sessionId, GameEvent.CONTROL, switch (change.type()) {
            case ACQUIRED -> "Control of the game started: " + who + ".";
            case TAKEN_OVER -> "Control of the game was taken over by " + who
                    + (change.previous() == null ? "" : " from " + change.previous().label()) + ".";
            case RELEASED -> "Control of the game was released by " + who + ".";
            default -> "Control of the game ended for " + who + (change.restart() ? ": the server restarted."
                    : ": the connection to the Tool was lost.");
        });
    }

    // Timetable ---------------------------------------------------------------------------------------------

    /** The rows of a timetable that are not removed: their times, and their cells by row and member. */
    record Rows(Map<Long, Instant> times, Map<Long, Map<Long, String>> cells) {

        static Rows read(GameTransaction transaction, long sessionId) throws SQLException {
            Map<Long, Instant> times = new HashMap<>();
            for (var slot : GameTimetableRepository.slots(transaction, sessionId)) {
                times.put(slot.id(), slot.scheduledAt());
            }
            Map<Long, Map<Long, String>> cells = new HashMap<>();
            for (var entry : GameTimetableRepository.present(transaction, sessionId)) {
                cells.computeIfAbsent(entry.slotId(), key -> new TreeMap<>()).put(entry.memberId(), entry.content());
            }
            return new Rows(times, cells);
        }

        private List<Long> byTime() {
            return times.keySet().stream().sorted(java.util.Comparator.comparing((Long id) -> times.get(id))
                    .thenComparing(id -> id)).toList();
        }
    }

    private static ObjectNode change(ArrayNode changes, String kind) {
        ObjectNode change = JsonNodeFactory.instance.objectNode();
        if (changes.size() < GameEventData.MAX_CHANGES) {
            changes.add(change);
        }
        return change.put("change", kind);
    }

    /**
     * The timetable was edited: how {@code after} differs from {@code before}. The cells of an added or removed row
     * belong to that row. An edit that changed no row and no cell (the order of the columns) has no event.
     */
    static void timetableEdited(GameTransaction transaction, GamePublisher publisher, long sessionId, long revision,
                                Rows before, Rows after) throws SQLException {
        ArrayNode changes = JsonNodeFactory.instance.arrayNode();
        int added = 0;
        int moved = 0;
        int removed = 0;
        int cells = 0;
        for (long slot : after.byTime()) {
            if (!before.times().containsKey(slot)) {
                added++;
                change(changes, "added").put("scheduledAt", after.times().get(slot).toString());
            }
        }
        for (long slot : after.byTime()) {
            Instant from = before.times().get(slot);
            if (from != null && !from.equals(after.times().get(slot))) {
                moved++;
                change(changes, "moved").put("from", from.toString()).put("to", after.times().get(slot).toString());
            }
        }
        for (long slot : before.byTime()) {
            if (!after.times().containsKey(slot)) {
                removed++;
                change(changes, "removed").put("scheduledAt", before.times().get(slot).toString());
            }
        }
        for (long slot : after.byTime()) {
            if (!before.times().containsKey(slot)) {
                continue;
            }
            Map<Long, String> old = before.cells().getOrDefault(slot, Map.of());
            Map<Long, String> now = after.cells().getOrDefault(slot, Map.of());
            TreeSet<Long> members = new TreeSet<>(old.keySet());
            members.addAll(now.keySet());
            for (long member : members) {
                if (Objects.equals(old.get(member), now.get(member))) {
                    continue;
                }
                cells++;
                if (changes.size() < GameEventData.MAX_CHANGES) {
                    ObjectNode change = change(changes, "cell");
                    change.put("scheduledAt", after.times().get(slot).toString());
                    GameEventData.person(change, member,
                            GameMemberRepository.find(transaction, sessionId, member).orElse(null));
                    if (old.get(member) != null) {
                        change.put("before", GameEventData.text(old.get(member), SETTING_VALUE));
                    }
                    if (now.get(member) != null) {
                        change.put("after", GameEventData.text(now.get(member), SETTING_VALUE));
                    }
                }
            }
        }
        List<String> parts = new ArrayList<>();
        count(parts, added, "row", "added");
        count(parts, moved, "row", "moved");
        count(parts, removed, "row", "removed");
        count(parts, cells, "cell", "changed");
        if (parts.isEmpty()) {
            return;
        }
        GameEventData data = new GameEventData(EDITED);
        data.put("revision", revision);
        ObjectNode counts = JsonNodeFactory.instance.objectNode();
        counts.put("added", added).put("moved", moved).put("removed", removed).put("cells", cells);
        data.set("counts", counts).set(GameEventData.CHANGES, changes);
        data.write(transaction, publisher, sessionId, GameEvent.TIMETABLE, "The timetable was edited: "
                + GameEventData.list(parts) + ".");
    }

    private static void count(List<String> parts, int count, String noun, String verb) {
        if (count > 0) {
            parts.add(count + " " + noun + (count == 1 ? " " : "s ") + verb);
        }
    }

    // Settings ----------------------------------------------------------------------------------------------

    /** Every setting by its path; objects are followed, lists are values, missing and null are the same. */
    private static void settings(String path, JsonNode node, Map<String, JsonNode> result) {
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            String key = path.isEmpty() ? field.getKey() : path + "." + field.getKey();
            if (field.getValue().isObject()) {
                settings(key, field.getValue(), result);
            } else if (!field.getValue().isNull()) {
                result.put(key, field.getValue());
            }
        }
    }

    private static boolean same(JsonNode before, JsonNode after) {
        return before != null && after != null && before.isNumber() && after.isNumber()
                ? before.decimalValue().compareTo(after.decimalValue()) == 0 : Objects.equals(before, after);
    }

    private static void setting(ObjectNode change, String field, String key, JsonNode value) {
        if (value == null) {
            return;
        }
        if (PRIVATE_SETTING.matcher(key).matches()) {
            change.put(field, HIDDEN);
        } else if (value.isNumber() || value.isBoolean()) {
            change.set(field, value);
        } else {
            String text = value.isTextual() ? value.textValue()
                    : PRIVATE_SETTING.matcher(value.toString()).find() ? HIDDEN : value.toString();
            String shown = GameEventData.text(text, SETTING_VALUE);
            change.put(field, shown == null ? "" : shown);
        }
    }

    static void settingsChanged(GameTransaction transaction, GamePublisher publisher, long sessionId,
                                JsonNode before, JsonNode after) throws SQLException {
        Map<String, JsonNode> old = new TreeMap<>();
        Map<String, JsonNode> now = new TreeMap<>();
        settings("", before, old);
        settings("", after, now);
        TreeSet<String> keys = new TreeSet<>(old.keySet());
        keys.addAll(now.keySet());
        keys.removeIf(key -> same(old.get(key), now.get(key)));
        if (keys.isEmpty()) {
            return;
        }
        ArrayNode changes = JsonNodeFactory.instance.arrayNode();
        List<String> names = new ArrayList<>();
        for (String key : keys) {
            if (changes.size() == GameEventData.MAX_CHANGES) {
                break;
            }
            ObjectNode change = changes.addObject();
            String name = GameEventData.text(key, SETTING_KEY);
            change.put("key", name == null ? "" : name);
            setting(change, "before", key, old.get(key));
            setting(change, "after", key, now.get(key));
            names.add(change.get("key").textValue());
        }
        GameEventData data = new GameEventData(CHANGED);
        data.put("count", keys.size()).set(GameEventData.CHANGES, changes);
        int more = keys.size() - names.size();
        data.write(transaction, publisher, sessionId, GameEvent.SETTINGS, keys.size()
                + (keys.size() == 1 ? " setting was changed: " : " settings were changed: ")
                + String.join(", ", names) + (more == 0 ? "." : " and " + more + " more."));
    }

    // Members -----------------------------------------------------------------------------------------------

    static void memberAdded(GameTransaction transaction, GamePublisher publisher, GameMember member)
            throws SQLException {
        GameEventData data = new GameEventData(ADDED);
        String name = data.person(transaction, member.gameSessionId(), member.id());
        data.write(transaction, publisher, member.gameSessionId(), GameEvent.MEMBER, name + " was added as "
                + GameMemberRepository.groupLabel(transaction, member) + ".");
    }

    static void memberRenamed(GameTransaction transaction, GamePublisher publisher, GameMember before)
            throws SQLException {
        GameEventData data = new GameEventData(RENAMED);
        String name = data.person(transaction, before.gameSessionId(), before.id());
        String previous = GameEventData.displayName(before.displayName());
        data.code("before", previous);
        data.write(transaction, publisher, before.gameSessionId(), GameEvent.MEMBER,
                previous + " is now called " + name + ".");
    }

    static void memberTracker(GameTransaction transaction, GamePublisher publisher, GameMember before, Long tracker)
            throws SQLException {
        GameEventData data = new GameEventData(TRACKER);
        String name = data.person(transaction, before.gameSessionId(), before.id());
        data.put("before", before.trackerId()).put("after", tracker);
        data.write(transaction, publisher, before.gameSessionId(), GameEvent.MEMBER, name
                + (tracker == null ? " no longer has a tracker."
                        : before.trackerId() == null ? " now has a tracker." : " now has another tracker."));
    }

    static void memberAccount(GameTransaction transaction, GamePublisher publisher, GameMember before, boolean bound)
            throws SQLException {
        GameEventData data = new GameEventData(ACCOUNT);
        String name = data.person(transaction, before.gameSessionId(), before.id());
        data.put("bound", bound);
        data.write(transaction, publisher, before.gameSessionId(), GameEvent.MEMBER, name
                + (!bound ? " no longer has an account."
                        : before.userId() == null ? " now has an account." : " now has another account."));
    }

    static void memberRetired(GameTransaction transaction, GamePublisher publisher, GameMember member)
            throws SQLException {
        GameEventData data = new GameEventData(RETIRED);
        String name = data.person(transaction, member.gameSessionId(), member.id());
        data.write(transaction, publisher, member.gameSessionId(), GameEvent.MEMBER, name + " ("
                + GameMemberRepository.groupLabel(transaction, member) + ") was retired and no longer takes part.");
    }

    // Pushes ------------------------------------------------------------------------------------------------

    /** A push failed, or a restart left its outcome unknown ({@code type}). */
    static void push(GameTransaction transaction, GamePublisher publisher, long sessionId, String type,
                     Long recipientId, String recipientLabel, String subject, String text, String reason)
            throws SQLException {
        GameEventData data = new GameEventData(type);
        String name = GameEventData.displayName(recipientLabel);
        if (recipientId != null) {
            name = data.person(transaction, sessionId, recipientId);
        } else {
            data.code("displayName", name);
        }
        String why = reason == null ? null : LONG_TOKEN.matcher(reason).replaceAll("…");
        data.text("subject", subject, PUSH_TEXT).text("text", text, PUSH_TEXT).text("reason", why, TEXT);
        data.write(transaction, publisher, sessionId, GameEvent.PUSH, (GamePushOutbox.UNCERTAIN.equals(type)
                ? "It is unknown whether the push to " + name + " arrived"
                : "The push to " + name + " could not be sent") + reason(why));
    }

}
