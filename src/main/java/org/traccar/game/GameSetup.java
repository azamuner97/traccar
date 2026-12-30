/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

/** The shapes of the setup of a session: who plays what, the names of the groups, and who sees whose real trackers. */
public final class GameSetup {

    /** A place as the operator wants it. {@code id} is the member that holds it now, {@code personId} an account. */
    public record Place(Long id, String role, Integer number, String displayName, Long personId) {
    }

    /** Members of the role {@code viewer} see the real trackers of the role {@code target} instead of the copies. */
    public record Access(String viewer, String target) {
    }

    public record Update(Long expectedRevision, Map<String, String> groups, List<Access> realDeviceAccess,
                         List<Place> members) {
    }

    /** An active member. {@code trackerId} is null for spectators, and in a dry run for a tracker still to come. */
    public record Member(Long id, String role, int number, String displayName, Long personId, String personName,
                         Long trackerId) {
    }

    /**
     * One difference to the setup before: {@code create}, {@code retire}, {@code rename} or {@code person}.
     * {@code index} is the place in the list of the update, or null for a member that is missing there.
     * {@code memberId} is null in a dry run for a member that does not exist yet.
     */
    public record Change(String action, Integer index, Long memberId, String role, int number, String displayName) {
    }

    /** Something the operator should know, though the setup is possible. */
    public record Warning(String code, String message) {
    }

    /** {@code changes} and {@code warnings} are those of the update that is answered; a read has none. */
    public record View(long revision, String phase, Map<String, String> groups, List<Access> realDeviceAccess,
                       List<Member> members, List<Change> changes, List<Warning> warnings) {
    }

    /**
     * A broken rule: {@code index} names the place in {@code members}, or is null for a rule of the whole setup.
     * {@code people} are the names of those who played the place before, only with {@code personPlayed}.
     */
    public record RuleError(Integer index, String field, String code, String message,
                            @JsonInclude(JsonInclude.Include.NON_NULL) List<String> people) {
    }

    /** A setup that breaks rules: answered with 422 and every error. */
    public static final class Rejected extends RuntimeException {
        private final transient List<RuleError> errors;

        Rejected(List<RuleError> errors) {
            super("The setup was rejected");
            this.errors = List.copyOf(errors);
        }

        public List<RuleError> errors() {
            return errors;
        }
    }

    private GameSetup() {
    }

}
