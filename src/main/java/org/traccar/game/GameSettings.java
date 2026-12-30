/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.sql.SQLException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The game rules the server reads from a session's settings document ({@code tc_game_session_settings}): the
 * Tool's {@code game_settings} object, with the Tool's defaults.
 */
public final class GameSettings {

    /** Pings per speedhunt when the settings do not say (the Tool's default). */
    public static final int DEFAULT_PINGS_PER_SPEEDHUNT = 4;
    /** The highest ping number a fake may name when speedhunts have no ping limit. */
    public static final int MAX_PING_NUMBER = 1000;
    /** A timetable fix counts as fresh if it is no older than this before its row. */
    public static final String TIMETABLE_FRESHNESS = "timetable_freshness_window_seconds";
    public static final int DEFAULT_TIMETABLE_FRESHNESS = 20;
    public static final int MAX_TIMETABLE_FRESHNESS = 300;
    /** How long a timetable ping waits for a fresh fix before it uses the last known position. */
    public static final String TIMETABLE_WAIT = "timetable_fresh_fix_wait_seconds";
    public static final int DEFAULT_TIMETABLE_WAIT = 30;
    public static final int MAX_TIMETABLE_WAIT = 60;
    /** The default break duration in minutes: it fills a break joker grant that names no duration. */
    public static final String BREAK_DURATION = "break_duration_minutes";
    /** The default hunter proximity joker duration in minutes: it fills a grant that names no duration. */
    public static final String HUNTER_PROXIMITY_DURATION = "hunter_proximity_duration_minutes";
    /** The hunter proximity joker's alert radius in metres. */
    public static final String HUNTER_PROXIMITY_RADIUS = "hunter_proximity_radius_m";
    /** Who receives a group hunter ping: {@link #OWN_GROUP} (the default) or {@link #BOTH_GROUPS}. */
    public static final String GROUP_HUNTER_PING_RECIPIENTS = "group_hunter_ping_recipients";
    /** The active members in the holder's role. */
    public static final String OWN_GROUP = "ownGroup";
    /** Every active player and supporter. */
    public static final String BOTH_GROUPS = "bothGroups";
    /** Default joker durations: blank, or more than 0 and at most this many minutes (24 h). */
    public static final int MAX_JOKER_MINUTES = 1440;
    /** The alert radius: blank, or a whole number of metres in this range. */
    public static final int MIN_HUNTER_PROXIMITY_RADIUS = 5;
    public static final int MAX_HUNTER_PROXIMITY_RADIUS = 5000;

    /** The settings of transport and buildings: one object per entry type, and {@link #OPEN_REMINDER}. */
    public static final String TRANSPORT = "transport";
    /** An open entry is reminded of after this many minutes; blank switches the reminder off. */
    public static final String OPEN_REMINDER = "open_reminder_minutes";
    public static final int DEFAULT_OPEN_REMINDER = 30;
    public static final int MAX_TRANSPORT_AMOUNT = 10000;
    /** The longest limit per visit, penalty and reminder in minutes (24 h). */
    public static final int MAX_TRANSPORT_MINUTES = 1440;
    public static final int DEFAULT_PENALTY_INTERVAL = 10;
    public static final int MAX_PENALTY_INTERVAL = 3600;
    public static final double DEFAULT_PENALTY_MINUTES = 10;

    private static final ObjectMapper READER = new ObjectMapper();

    /** Speed limits, in {@code monitoring_settings}, per role in km/h; without one the players' or this counts. */
    private static final double DEFAULT_SPEED_LIMIT = 40;
    private static final int DEFAULT_LOCATION_STALE_MINUTES = 1;
    /** As Traccar and the Tool convert, so that both write the same number. */
    private static final double KNOTS_PER_KMH = 0.5399568034557235;

    private final JsonNode game;
    private final JsonNode monitoring;
    private final String timeZone;

    private GameSettings(JsonNode game, JsonNode monitoring, String timeZone) {
        this.game = game;
        this.monitoring = monitoring;
        this.timeZone = timeZone;
    }

    /**
     * Checks the settings the server reads with a range; absent, null and blank ({@code ""}) are always accepted.
     * Other keys are the Tool's.
     * <ul>
     * <li>{@link #TIMETABLE_FRESHNESS}, {@link #TIMETABLE_WAIT}: a whole number of seconds in range;</li>
     * <li>{@link #BREAK_DURATION}, {@link #HUNTER_PROXIMITY_DURATION}: a number of minutes above 0 and at most
     * {@value #MAX_JOKER_MINUTES}, fractions allowed;</li>
     * <li>{@link #HUNTER_PROXIMITY_RADIUS}: a whole number of metres from {@value #MIN_HUNTER_PROXIMITY_RADIUS} to
     * {@value #MAX_HUNTER_PROXIMITY_RADIUS};</li>
     * <li>{@link #GROUP_HUNTER_PING_RECIPIENTS}: {@value #OWN_GROUP} or {@value #BOTH_GROUPS};</li>
     * <li>{@link #TRANSPORT}: see {@link #transport()}.</li>
     * </ul>
     */
    public static void validate(JsonNode settings) {
        JsonNode game = settings == null ? null : settings.path("game_settings");
        if (game == null || !game.isObject()) {
            return;
        }
        seconds(game.path(TIMETABLE_FRESHNESS), 0, MAX_TIMETABLE_FRESHNESS, "timetable freshness window");
        seconds(game.path(TIMETABLE_WAIT), 0, MAX_TIMETABLE_WAIT, "timetable fresh-fix wait");
        minutes(game.path(BREAK_DURATION), "default break duration");
        minutes(game.path(HUNTER_PROXIMITY_DURATION), "default hunter proximity joker duration");
        JsonNode radius = game.path(HUNTER_PROXIMITY_RADIUS);
        if (!blank(radius) && radius(radius) == null) {
            throw GameErrors.invalid("The alert radius must be a whole number of metres from "
                    + MIN_HUNTER_PROXIMITY_RADIUS + " to " + MAX_HUNTER_PROXIMITY_RADIUS);
        }
        JsonNode recipients = game.path(GROUP_HUNTER_PING_RECIPIENTS);
        if (!blank(recipients) && !(recipients.isTextual()
                && (OWN_GROUP.equals(recipients.asText()) || BOTH_GROUPS.equals(recipients.asText())))) {
            throw GameErrors.invalid("A group hunter ping goes to " + OWN_GROUP + " or " + BOTH_GROUPS);
        }
        validateTransport(game.path(TRANSPORT));
    }

    // Transport and buildings -------------------------------------------------------------------------------

    private static void validateTransport(JsonNode transport) {
        if (transport.isMissingNode() || transport.isNull()) {
            return;
        }
        if (!transport.isObject()) {
            throw GameErrors.invalid("The transport and building settings must be an object");
        }
        checkWhole(transport.path(OPEN_REMINDER), 1, MAX_TRANSPORT_MINUTES, "reminder for a long ride or visit");
        for (String type : GameTransport.TYPES) {
            JsonNode rules = transport.path(type);
            if (rules.isMissingNode() || rules.isNull()) {
                continue;
            }
            String label = GameTransport.label(type) + " ";
            if (!rules.isObject()) {
                throw GameErrors.invalid("The " + label + "settings must be an object");
            }
            for (String key : List.of("active", "break_protects")) {
                if (!missing(rules.path(key)) && !rules.path(key).isBoolean()) {
                    throw GameErrors.invalid("The " + label + "setting " + key + " must be true or false");
                }
            }
            checkChoice(rules.path("limit"), GameTransport.units(type), label + "limit");
            checkChoice(rules.path("on_exceeded"), List.of(GameTransport.AUTOMATIC, GameTransport.OPERATOR),
                    label + "setting on_exceeded");
            for (String role : List.of(GameMember.PLAYER, GameMember.SUPPORTER)) {
                checkWhole(rules.path(role + "_amount"), 0, MAX_TRANSPORT_AMOUNT, label + role + " limit");
                JsonNode visit = rules.path(role + "_visit_amount");
                if (!blank(visit) && !GameTransport.BUILDING.equals(type)) {
                    throw GameErrors.invalid("Only buildings have a limit per visit");
                }
                checkWhole(visit, 0, MAX_TRANSPORT_MINUTES, label + role + " limit per visit");
            }
            JsonNode interval = rules.path("penalty_interval_seconds");
            if (!missing(interval) && whole(interval, 1, MAX_PENALTY_INTERVAL) == null) {
                throw GameErrors.invalid("The " + label + "penalty interval must be a whole number of seconds from 1"
                        + " to " + MAX_PENALTY_INTERVAL);
            }
            JsonNode duration = rules.path("penalty_duration_minutes");
            if (!missing(duration) && minutes(duration) == null) {
                throw GameErrors.invalid("The " + label + "penalty duration must be a number of minutes above 0 and"
                        + " at most " + MAX_TRANSPORT_MINUTES);
            }
        }
    }

    private static boolean missing(JsonNode value) {
        return value.isMissingNode() || value.isNull();
    }

    private static void checkChoice(JsonNode value, List<String> choices, String label) {
        if (!missing(value) && !(value.isTextual() && choices.contains(value.asText()))) {
            throw GameErrors.invalid("The " + label + " must be one of " + String.join(", ", choices));
        }
    }

    private static void checkWhole(JsonNode value, int min, int max, String label) {
        if (!blank(value) && whole(value, min, max) == null) {
            throw GameErrors.invalid("The " + label + " must be a whole number from " + min + " to " + max);
        }
    }

    /** A whole number when the value is one in range. */
    private static Integer whole(JsonNode value, int min, int max) {
        if (!value.isNumber()) {
            return null;
        }
        double number = value.asDouble();
        return number != Math.rint(number) || number < min || number > max ? null : (Integer) (int) number;
    }

    private static String choice(JsonNode value, List<String> choices, String fallback) {
        return value.isTextual() && choices.contains(value.asText()) ? value.asText() : fallback;
    }

    private static GameTransport.Rules transportRules(JsonNode rules, String type) {
        boolean visits = GameTransport.BUILDING.equals(type);
        Integer interval = whole(rules.path("penalty_interval_seconds"), 1, MAX_PENALTY_INTERVAL);
        Double duration = minutes(rules.path("penalty_duration_minutes"));
        return new GameTransport.Rules(type, rules.path("active").asBoolean(false),
                choice(rules.path("limit"), GameTransport.units(type), GameTransport.UNLIMITED),
                whole(rules.path("player_amount"), 0, MAX_TRANSPORT_AMOUNT),
                whole(rules.path("supporter_amount"), 0, MAX_TRANSPORT_AMOUNT),
                visits ? whole(rules.path("player_visit_amount"), 0, MAX_TRANSPORT_MINUTES) : null,
                visits ? whole(rules.path("supporter_visit_amount"), 0, MAX_TRANSPORT_MINUTES) : null,
                choice(rules.path("on_exceeded"), List.of(GameTransport.AUTOMATIC, GameTransport.OPERATOR),
                        GameTransport.OPERATOR),
                interval == null ? DEFAULT_PENALTY_INTERVAL : interval,
                duration == null ? DEFAULT_PENALTY_MINUTES : duration,
                rules.path("break_protects").asBoolean(false));
    }

    /**
     * The settings of transport and buildings ({@code transport}), one object per type of {@link GameTransport#TYPES}
     * with {@code active} (default false), {@code limit} (a unit of the type, default {@code unlimited}),
     * {@code player_amount} and {@code supporter_amount} (0 to {@value #MAX_TRANSPORT_AMOUNT}, blank without a limit),
     * for buildings {@code player_visit_amount} and {@code supporter_visit_amount} (0 to
     * {@value #MAX_TRANSPORT_MINUTES} minutes or blank), {@code on_exceeded} ({@code automatic} or {@code operator},
     * the default), {@code penalty_interval_seconds} (1 to {@value #MAX_PENALTY_INTERVAL}, default
     * {@value #DEFAULT_PENALTY_INTERVAL}), {@code penalty_duration_minutes} (above 0 to
     * {@value #MAX_TRANSPORT_MINUTES}, default 10) and {@code break_protects} (default false); beside them
     * {@code open_reminder_minutes} (1 to {@value #MAX_TRANSPORT_MINUTES}, default {@value #DEFAULT_OPEN_REMINDER},
     * blank for off).
     */
    public GameTransport.Settings transport() {
        JsonNode transport = game.path(TRANSPORT);
        Map<String, GameTransport.Rules> rules = new LinkedHashMap<>();
        for (String type : GameTransport.TYPES) {
            rules.put(type, transportRules(transport.path(type), type));
        }
        JsonNode reminder = transport.path(OPEN_REMINDER);
        return new GameTransport.Settings(Collections.unmodifiableMap(rules), reminder.isMissingNode()
                ? (Integer) DEFAULT_OPEN_REMINDER : whole(reminder, 1, MAX_TRANSPORT_MINUTES));
    }

    private static boolean blank(JsonNode value) {
        return value.isMissingNode() || value.isNull() || value.isTextual() && value.asText().isBlank();
    }

    private static void minutes(JsonNode value, String label) {
        if (!blank(value) && minutes(value) == null) {
            throw GameErrors.invalid("The " + label + " must be a number of minutes above 0 and at most "
                    + MAX_JOKER_MINUTES);
        }
    }

    /** A joker duration in minutes when the value is one: a number above 0, at most {@value #MAX_JOKER_MINUTES}. */
    private static Double minutes(JsonNode value) {
        if (!value.isNumber() || !Double.isFinite(value.asDouble()) || value.asDouble() <= 0
                || value.asDouble() > MAX_JOKER_MINUTES) {
            return null;
        }
        return value.asDouble();
    }

    /** An alert radius in metres when the value is one: a whole number in range. */
    private static Integer radius(JsonNode value) {
        if (!value.isNumber()) {
            return null;
        }
        double metres = value.asDouble();
        if (metres != Math.rint(metres) || metres < MIN_HUNTER_PROXIMITY_RADIUS
                || metres > MAX_HUNTER_PROXIMITY_RADIUS) {
            return null;
        }
        return (int) metres;
    }

    private static void seconds(JsonNode value, int min, int max, String label) {
        if (value.isMissingNode() || value.isNull()) {
            return;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < min || value.asInt() > max) {
            throw GameErrors.invalid("The " + label + " must be a whole number of seconds from " + min + " to "
                    + max);
        }
    }

    private int seconds(String key, int fallback, int max) {
        JsonNode value = game.path(key);
        return value.isIntegralNumber() && value.canConvertToInt() && value.asInt() >= 0 && value.asInt() <= max
                ? value.asInt() : fallback;
    }

    /** The timetable freshness window in seconds ({@code timetable_freshness_window_seconds}, default 20). */
    public int timetableFreshnessSeconds() {
        return seconds(TIMETABLE_FRESHNESS, DEFAULT_TIMETABLE_FRESHNESS, MAX_TIMETABLE_FRESHNESS);
    }

    /** The timetable fresh-fix wait in seconds ({@code timetable_fresh_fix_wait_seconds}, default 30, 0–60). */
    public int timetableWaitSeconds() {
        return seconds(TIMETABLE_WAIT, DEFAULT_TIMETABLE_WAIT, MAX_TIMETABLE_WAIT);
    }

    /** The settings of a session; missing or unreadable settings behave like an empty document. */
    public static GameSettings read(GameTransaction transaction, long sessionId) throws SQLException {
        String settings = transaction.first("SELECT settings FROM tc_game_session_settings WHERE gamesessionid = ?",
                rows -> rows.getString(1), sessionId).orElse(null);
        JsonNode document;
        try {
            document = settings == null ? null : READER.readTree(settings);
        } catch (Exception error) {
            document = null;
        }
        return of(document);
    }

    /** The settings of a settings document; a missing or malformed one behaves like an empty document. */
    public static GameSettings of(JsonNode settings) {
        JsonNode game = settings == null ? null : settings.path("game_settings");
        String zone = settings == null ? "" : settings.path("local_tz").asText("").strip();
        return new GameSettings(game == null || !game.isObject() ? JsonNodeFactory.instance.objectNode() : game,
                settings == null ? JsonNodeFactory.instance.objectNode() : settings.path("monitoring_settings"),
                ZoneId.getAvailableZoneIds().contains(zone) && !zone.startsWith("SystemV/") ? zone : "UTC");
    }

    private double speedLimit(String role, double fallback) {
        double value = monitoring.path(role + "_speed_limit_kmh").asDouble();
        return Double.isFinite(value) && value > 0 ? value : fallback;
    }

    /** The Tool's "Turns red after": the age from which a location is a warning ({@code location_stale_minutes}). */
    public Duration locationWarning() {
        JsonNode minutes = monitoring.path("location_stale_minutes");
        return Duration.ofMinutes(minutes.canConvertToInt() && minutes.asInt() > 0 ? minutes.asInt()
                : DEFAULT_LOCATION_STALE_MINUTES);
    }

    /** The speed limit of a role's trackers in knots, Traccar's unit. */
    public double speedLimitKnots(String role) {
        return speedLimit(role, speedLimit(GameMember.PLAYER, DEFAULT_SPEED_LIMIT)) * KNOTS_PER_KMH;
    }

    private boolean drawing(String key, String role) {
        return game.path(key).path(role).asBoolean(GameMember.HUNTER.equals(role));
    }

    /**
     * What members of a role may do with drawings ({@code drawing_tools_enabled} and {@code drawing_group_sharing} by
     * role): only hunters draw and share by default, sharing needs drawing, and spectators only watch.
     */
    public GameStatus.Drawings drawings(String role) {
        boolean edit = GameMember.TRACKED.contains(role) && drawing("drawing_tools_enabled", role);
        return new GameStatus.Drawings(edit, edit && drawing("drawing_group_sharing", role));
    }

    /** The session's time zone ({@code local_tz}), in which people read times; UTC when it is unset or unknown. */
    public String timeZone() {
        return timeZone;
    }

    /**
     * The default break duration in minutes ({@code break_duration_minutes}), or null when unset. It fills a break
     * joker grant that names no duration; a break lasts its joker's own duration.
     */
    public Double breakMinutes() {
        return minutes(game.path(BREAK_DURATION));
    }

    /** The default hunter proximity joker duration in minutes ({@code hunter_proximity_duration_minutes}). */
    public Double hunterProximityMinutes() {
        return minutes(game.path(HUNTER_PROXIMITY_DURATION));
    }

    /** The hunter proximity joker's alert radius in metres ({@code hunter_proximity_radius_m}), or null. */
    public Integer hunterProximityRadiusMeters() {
        return radius(game.path(HUNTER_PROXIMITY_RADIUS));
    }

    /** Who receives a group hunter ping ({@code group_hunter_ping_recipients}): the holder's own group by default. */
    public String groupHunterPingRecipients() {
        return BOTH_GROUPS.equals(game.path(GROUP_HUNTER_PING_RECIPIENTS).asText()) ? BOTH_GROUPS : OWN_GROUP;
    }

    /** The roles that receive the group hunter ping of a holder in {@code role}. */
    public Set<String> groupHunterPingRoles(String role) {
        return BOTH_GROUPS.equals(groupHunterPingRecipients()) ? Set.of(GameMember.PLAYER, GameMember.SUPPORTER)
                : Set.of(role);
    }

    /**
     * The default duration in seconds of a timed joker type ({@link GameJokerRepository#TIMED_TYPES}), or null
     * when its setting is unset (and for other types).
     */
    public Integer defaultJokerSeconds(String type) {
        Double minutes = GameJokerRepository.BREAK.equals(type) ? breakMinutes()
                : GameJokerRepository.HUNTER_PROXIMITY.equals(type) ? hunterProximityMinutes() : null;
        return minutes == null ? null : (int) jokerSeconds(minutes);
    }

    /** A joker duration in whole seconds, at least one, rounded up (the Tool's {@code break_length}). */
    public static long jokerSeconds(double minutes) {
        return Math.max(1, (long) Math.ceil(Math.round(minutes * 60 * 1e6) / 1e6));
    }

    /** The ping limit of a speedhunt ({@code pings_per_speedhunt}), or null when speedhunts are unlimited. */
    public Integer pingsPerSpeedhunt() {
        JsonNode pings = game.path("pings_per_speedhunt");
        if (pings.isMissingNode() || pings.isNull()) {
            return DEFAULT_PINGS_PER_SPEEDHUNT;
        }
        if (pings.isTextual() && pings.asText().isBlank()) {
            return null;
        }
        return pings.canConvertToInt() && pings.asInt() > 0 ? pings.asInt() : DEFAULT_PINGS_PER_SPEEDHUNT;
    }

    /** The highest ping number of a speedhunt that a fake may name. */
    public int lastFakePing() {
        Integer limit = pingsPerSpeedhunt();
        return limit == null ? MAX_PING_NUMBER : Math.min(limit, MAX_PING_NUMBER);
    }

    /** The live ping duration in seconds ({@code fixed_speedhunt_live_duration_minutes}), or null when unset. */
    public Double liveDurationSeconds() {
        JsonNode minutes = game.path("fixed_speedhunt_live_duration_minutes");
        double seconds = minutes.asDouble() * 60;
        return minutes.isNumber() && Double.isFinite(seconds) && seconds >= 0.000001 ? seconds : null;
    }

    /** The live ping duration in minutes as configured, for display; null when unset. */
    public Double fixedLiveMinutes() {
        return liveDurationSeconds() == null ? null : game.path("fixed_speedhunt_live_duration_minutes").asDouble();
    }

    /** How exceeded limits are enforced: {@code block} or {@code warn} (the default). */
    public String limitEnforcement() {
        return limitsBlock() ? "block" : "warn";
    }

    public boolean allowConsecutiveSpeedhunts() {
        return game.path("allow_consecutive_speedhunts").asBoolean(false);
    }

    /** Whether exceeded limits block ({@code block}) instead of asking for approval ({@code warn}). */
    public boolean limitsBlock() {
        return "block".equals(game.path("limit_enforcement").asText());
    }

    /** Whether a request type needs the operator's approval ({@code request_approvals}); required by default. */
    public boolean approvalRequired(String key) {
        return key == null || game.path("request_approvals").path(key).asBoolean(true);
    }

}
