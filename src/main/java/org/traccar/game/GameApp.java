/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** What the server and the own phone app tell each other, and what operators see of the phones. */
public final class GameApp {

    /** What has to be right on a phone. */
    public static final List<String> REQUIRED = List.of("locationAlways", "locationPrecise", "notifications", "push",
            "battery", "backgroundRefresh", "powerSavingOff");
    /** What makes the location better, but keeps nobody from being ready. */
    public static final List<String> HINTS = List.of("activity", "wifiOff", "dataSaverOff");
    /** The hint of the server about a battery below the level for the phase of the game. */
    public static final String BATTERY_LOW = "batteryLow";
    static final int BATTERY_BEFORE_GAME = 50;
    static final int BATTERY_IN_GAME = 25;
    /** The checks that concern members without a tracker, whose phones send no location. */
    static final List<String> ALERT_CHECKS = List.of("notifications", "push");

    public static final String NONE = "none";

    public static final String READY = "ready";
    public static final String INCOMPLETE = "incomplete";
    public static final String LOST = "lost";
    public static final String NEVER = "never";
    public static final String PLACEHOLDER = "placeholder";

    private GameApp() {
    }

    /** {@code phase} is {@code none}, {@code open} or {@code closed}; without a member of an open one it is null. */
    public record Config(String revision, String phase, Session session, Member member, Map<String, String> groups,
                         boolean sends, String positionUrl, boolean phoneReady, boolean otherDeviceReady) {
    }

    public record Session(long id, String name) {
    }

    public record Member(long id, String role, int number, String displayName) {
    }

    /**
     * What a phone reports; a check is true, false, or null when this phone does not have it. {@code batteryLevel} is
     * a percentage, or null when it is not known.
     */
    public record Phone(String phoneId, String phoneName, String platform, String appVersion,
                        Map<String, Boolean> checks, Integer batteryLevel) {
    }

    /** The push token of a phone, and the language its app shows. */
    public record Push(String token, String language) {
    }

    /** The key a phone sends positions with; null for a member without a tracker. */
    public record Key(String key, String positionUrl) {
    }

    /**
     * The phone of an active member. {@code missing} names the failed required checks and {@code hints} the failed
     * hints, whatever the state. {@code simulated} says that the simulation holds the member's key.
     */
    public record Ready(long memberId, String role, int number, String displayName, String state,
                        List<String> missing, List<String> hints, boolean simulated, String phoneName,
                        String platform, String appVersion, Map<String, Boolean> checks, Integer batteryLevel,
                        Instant readyAt, Instant lastContactAt, Instant lastFixAt) {
    }

    public record SimulationKey(long memberId, String key) {
    }

}
