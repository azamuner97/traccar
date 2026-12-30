/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * The rules of a setup, checked against the locked session. Every broken rule is collected, so that the operator sees
 * all of them at once.
 */
final class GameSetupRules {

    static final int MAX_MEMBERS = 200;
    static final int MAX_NAME = 128;
    /** So that the names of the copy groups, which hold two of these and a number, fit into Traccar's columns. */
    static final int MAX_GROUP_NAME = 50;

    /** A checked place: {@code current} is the member that goes on holding it, or null for a new one. */
    record Target(int index, GameMember current, String role, int number, String displayName, Long personId) {
    }

    /** What the setup shall be: the group names by role, the switches and the places. */
    record Plan(Map<String, String> groups, Set<GameSessionAccess.Switch> switches, List<Target> targets) {
    }

    private final GameTransaction transaction;
    private final GameSetup.Update update;
    /** Every member the session ever had, by ID. */
    private final Map<Long, GameMember> members = new HashMap<>();
    private final List<GameSetup.RuleError> errors = new ArrayList<>();

    private GameSetupRules(GameTransaction transaction, GameSetup.Update update, Collection<GameMember> members) {
        this.transaction = transaction;
        this.update = update;
        members.forEach(member -> this.members.put(member.id(), member));
    }

    /**
     * Checks an update and locks the accounts whose binding it changes, in ascending order, so that nobody blocks or
     * deletes a person meanwhile.
     */
    static Plan check(GameTransaction transaction, GameSetup.Update update, Collection<GameMember> members)
            throws SQLException {
        GameSetupRules rules = new GameSetupRules(transaction, update, members);
        Plan plan = new Plan(rules.groups(), rules.switches(), rules.targets());
        rules.formerPeople(plan.targets());
        rules.people(plan.targets());
        if (!rules.errors.isEmpty()) {
            rules.errors.sort(Comparator.comparing(GameSetup.RuleError::index,
                    Comparator.nullsFirst(Comparator.naturalOrder())));
            throw new GameSetup.Rejected(rules.errors);
        }
        return plan;
    }

    private void error(Integer index, String field, String code, String message) {
        errors.add(new GameSetup.RuleError(index, field, code, message, null));
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    /** The name without spaces around it, or null after an error. */
    private String name(Integer index, String field, String value, int limit, String label) {
        String name = value == null ? "" : value.strip();
        if (name.isEmpty()) {
            error(index, field, "missingName", label + " is missing.");
            return null;
        }
        if (name.length() > limit || name.chars().anyMatch(character -> character < 32 || character == 127)) {
            error(index, field, "invalidName", label + " must have at most " + limit
                    + " characters, without line breaks.");
            return null;
        }
        return name;
    }

    // Groups and switches -----------------------------------------------------------------------------------

    private Map<String, String> groups() {
        Map<String, String> result = new TreeMap<>();
        Map<String, String> names = new HashMap<>();
        boolean supporters = update.members().stream()
                .anyMatch(place -> place != null && GameMember.SUPPORTER.equals(place.role()));
        for (String role : GameMember.TRACKED) {
            String value = update.groups().get(role);
            if (GameMember.SUPPORTER.equals(role) && !supporters && (value == null || value.isBlank())) {
                continue;
            }
            String name = name(null, "groups." + role, value, MAX_GROUP_NAME, "The name of the " + role + " group");
            if (name == null) {
                continue;
            }
            String other = names.putIfAbsent(key(name), role);
            if (other != null) {
                error(null, "groups." + role, "duplicateName",
                        "The groups " + other + " and " + role + " have the same name.");
            }
            result.put(role, name);
        }
        return result;
    }

    private Set<GameSessionAccess.Switch> switches() {
        Set<GameSessionAccess.Switch> result = new LinkedHashSet<>();
        for (GameSetup.Access access : update.realDeviceAccess()) {
            if (access == null || !GameMember.TRACKED.contains(access.viewer())
                    || !GameMember.TRACKED.contains(access.target())
                    || GameMember.HUNTER.equals(access.viewer()) && GameMember.HUNTER.equals(access.target())) {
                error(null, "realDeviceAccess", "invalidAccess", "Access to real trackers needs a viewer and a target"
                        + " among player, supporter and hunter; hunters always see each other.");
            } else {
                result.add(new GameSessionAccess.Switch(access.viewer(), access.target()));
            }
        }
        return result;
    }

    // Members -----------------------------------------------------------------------------------------------

    /** The member of a place, when it can go on; null for a new one, and after an error. */
    private GameMember current(int index, GameSetup.Place place, Set<Long> seen) {
        if (place.id() == null) {
            return null;
        }
        GameMember member = members.get(place.id());
        if (member == null || !member.active()) {
            error(index, "id", "unknownMember", "This member does not exist or was retired.");
            return null;
        }
        if (!seen.add(member.id())) {
            error(index, "id", "duplicateMember", "This member is listed twice.");
            return null;
        }
        return member;
    }

    private List<Target> targets() {
        List<GameSetup.Place> places = update.members();
        if (places.size() > MAX_MEMBERS) {
            error(null, "members", "tooManyMembers", "A session has at most " + MAX_MEMBERS + " members.");
            return List.of();
        }
        Set<String> used = new HashSet<>();
        members.values().forEach(member -> used.add(member.label()));
        Map<String, Integer> names = new HashMap<>();
        Map<String, Integer> numbers = new HashMap<>();
        Map<Long, Integer> people = new HashMap<>();
        Set<Long> seen = new HashSet<>();
        List<Target> result = new ArrayList<>();
        boolean player = false;
        for (int index = 0; index < places.size(); index++) {
            GameSetup.Place place = places.get(index);
            if (place == null) {
                throw GameErrors.invalid("A member must be an object");
            }
            GameMember current = current(index, place, seen);
            String role = GameMemberService.ROLES.contains(place.role()) ? place.role() : null;
            if (role == null) {
                error(index, "role", "invalidRole", "The role must be player, supporter, hunter or spectator.");
            }
            player |= GameMember.PLAYER.equals(role);
            String name = name(index, "displayName", place.displayName(), MAX_NAME, "The name");
            if (name != null && role != null) {
                Integer other = names.putIfAbsent(role + "\n" + key(name), index);
                if (other != null) {
                    error(index, "displayName", "duplicateName",
                            "Another " + role + " is named '" + name + "' (row " + (other + 1) + ").");
                }
            }
            Integer number = place.number();
            if (number == null || number < 1) {
                error(index, "number", "invalidNumber", "The number must be a positive whole number.");
            } else if (role != null) {
                String label = role + " " + number;
                boolean kept = current != null && current.label().equals(label);
                Integer other = numbers.putIfAbsent(label, index);
                if (other != null) {
                    error(index, "number", "duplicateNumber",
                            "The " + label + " is listed twice (row " + (other + 1) + ").");
                } else if (!kept && used.contains(label)) {
                    error(index, "number", "numberUsed", "There was a " + label
                            + " in this session already; numbers are never used again.");
                }
                current = kept ? current : null;
            }
            if (place.personId() != null) {
                Integer other = people.putIfAbsent(place.personId(), index);
                if (other != null) {
                    error(index, "personId", "duplicatePerson",
                            "This person is listed twice (row " + (other + 1) + ").");
                }
            }
            if (role != null && name != null && number != null) {
                result.add(new Target(index, current, role, number, name, place.personId()));
            }
        }
        if (!player) {
            error(null, "members", "noPlayer", "At least one member must be a player.");
        }
        return result;
    }

    // People ------------------------------------------------------------------------------------------------

    /**
     * Whoever has played a place cannot get another one while it goes on: they would see its copies with the pings of
     * their own time, and so learn that these exist. A new number retires the place, which takes its devices away.
     */
    private void formerPeople(List<Target> targets) throws SQLException {
        Map<Long, Target> places = new HashMap<>();
        targets.stream().filter(target -> target.personId() != null)
                .forEach(target -> places.putIfAbsent(target.personId(), target));
        Map<Long, List<Long>> played = GameMemberAccounts.everPlayed(transaction, transaction.session());
        for (Target target : targets) {
            if (target.current() == null) {
                continue;
            }
            List<String> names = new ArrayList<>();
            List<String> rows = new ArrayList<>();
            for (Long person : played.getOrDefault(target.current().id(), List.of())) {
                if (places.containsKey(person) && !person.equals(target.personId())) {
                    String name = GameMemberRepository.userLabel(transaction, person).orElse("");
                    names.add(name);
                    rows.add(name + " (row " + (places.get(person).index() + 1) + ")");
                }
            }
            if (!names.isEmpty()) {
                errors.add(new GameSetup.RuleError(target.index(), "number", "personPlayed", "The "
                        + target.current().label() + " was played before by " + String.join(", ", rows)
                        + "; give this place a new number.", names));
            }
        }
    }

    private void people(List<Target> targets) throws SQLException {
        Set<Long> known = new HashSet<>();
        members.values().stream().map(GameMember::userId).filter(Objects::nonNull).forEach(known::add);
        Map<Long, Integer> changed = new TreeMap<>();
        for (Target target : targets) {
            if (target.personId() != null && (target.current() == null
                    || !target.personId().equals(target.current().userId()))) {
                changed.putIfAbsent(target.personId(), target.index());
            }
        }
        for (var entry : changed.entrySet()) {
            long person = entry.getKey();
            if (known.contains(person)) {
                // Who is in the session already stays allowed; the account is locked before its member row changes.
                GameMemberRepository.lockUser(transaction, person);
            } else if (!GamePeopleService.mayBeMember(transaction, person)) {
                refuse(entry.getValue(), person);
            }
        }
    }

    private void refuse(int index, long person) throws SQLException {
        var found = GamePeopleRepository.lock(transaction, person);
        if (found.isEmpty()) {
            error(index, "personId", "unknownPerson", "This person does not exist.");
        } else if (found.get().administrator()) {
            error(index, "personId", "personAdministrator", found.get().name()
                    + " is an administrator and cannot take part; they need a second account to play.");
        } else {
            error(index, "personId", "personBlocked", found.get().name() + " is blocked.");
        }
    }

}
