/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

/** Errors of the game services of data model 2, as the HTTP status that the REST layer answers with. */
public final class GameErrors {

    public static final int CONFLICT = 409;

    /** MySQL reports a violated CHECK constraint with this vendor code and SQLState HY000. */
    private static final int MYSQL_CHECK_VIOLATION = 3819;

    private GameErrors() {
    }

    /** What a member reads when the server refuses a call: a JSON answer with the text in both languages. */
    public record Refusal(String message, String messageDe) {
    }

    /** A person who takes part in another open session. */
    public record PersonElsewhere(String name, String sessionName) {
    }

    /** Why people cannot join an open session; {@code people} is empty when another session was faster. */
    public record PeopleElsewhere(String message, String messageDe, String code, List<PersonElsewhere> people) {
    }

    /** A member whose phone sends just now. */
    public record SendingMember(long memberId, String displayName) {
    }

    /** Why members cannot be simulated. */
    public record PhonesSending(String message, String messageDe, String code, List<SendingMember> members) {
    }

    /** Why an account has no game status; {@code sessionName} and {@code closedAt} only with {@code closed}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record NoGame(String message, String messageDe, String code, String sessionName, String closedAt) {
    }

    private static Response response(int status, Object entity) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(entity).build();
    }

    private static Response refusal(int status, GameText text) {
        return response(status, new Refusal(text.english(), text.german()));
    }

    /** What a refusal says, in both languages where it has them. */
    static GameText text(WebApplicationException error) {
        return error.getResponse().getEntity() instanceof Refusal refusal
                ? new GameText(refusal.message(), refusal.messageDe()) : new GameText(error.getMessage(), null);
    }

    /** A request that conflicts with the stored state or a game rule. */
    public static WebApplicationException conflict(String message) {
        return new WebApplicationException(message, CONFLICT);
    }

    /** {@link #conflict(String)} for a member, who reads it in the app's language. */
    public static WebApplicationException conflict(GameText text) {
        return new WebApplicationException(text.english(), refusal(CONFLICT, text));
    }

    /** A call the member may not make. */
    public static ForbiddenException forbidden(GameText text) {
        return new ForbiddenException(text.english(), refusal(403, text));
    }

    /** People of a session take part in another open one (409); without names when that is all the database tells. */
    static WebApplicationException peopleInOtherSession(List<PersonElsewhere> people) {
        String names = people.stream().map(person -> person.name() + " (" + person.sessionName() + ")")
                .collect(Collectors.joining(", "));
        String message = "An account takes part in one open session at a time. Already in another one: "
                + (names.isEmpty() ? "somebody of this session" : names);
        String german = "Ein Konto nimmt nur an einem offenen Spiel gleichzeitig teil. Schon in einem anderen: "
                + (names.isEmpty() ? "jemand aus diesem Spiel" : names);
        return new WebApplicationException(message, response(CONFLICT,
                new PeopleElsewhere(message, german, "peopleInOtherSession", people)));
    }

    /** Phones of these members sent something a moment ago, so the members cannot be simulated (409). */
    static WebApplicationException phonesSending(List<SendingMember> members) {
        String names = members.stream().map(SendingMember::displayName).collect(Collectors.joining(", "));
        String message = "The phones of these members sent something in the last 10 minutes: " + names;
        return new WebApplicationException(message, response(CONFLICT, new PhonesSending(message,
                "Die Handys dieser Personen haben in den letzten 10 Minuten etwas gesendet: " + names, "phoneSending",
                members)));
    }

    /** The account takes part in no open session (403, {@code noGame}). */
    static ForbiddenException noGame(GameText text) {
        return new ForbiddenException(text.english(), response(403,
                new NoGame(text.english(), text.german(), "noGame", null, null)));
    }

    /** The last session the account played in is closed (403, {@code closed}). */
    static ForbiddenException closed(String sessionName, Instant closedAt) {
        GameText text = new GameText(sessionName + " is over", sessionName + " ist vorbei");
        return new ForbiddenException(text.english(), response(403,
                new NoGame(text.english(), text.german(), "closed", sessionName, GameTime.text(closedAt))));
    }

    /** A write based on an outdated revision of a revisioned record. */
    public static WebApplicationException revisionConflict(String label, long current) {
        return conflict(label + " revision conflict: current revision is " + current);
    }

    public static NotFoundException notFound(String message) {
        return new NotFoundException(message);
    }

    /** {@link #notFound(String)} for a member, who reads it in the app's language. */
    public static NotFoundException notFound(GameText text) {
        return new NotFoundException(text.english(), refusal(404, text));
    }

    public static BadRequestException invalid(String message) {
        return new BadRequestException(message);
    }

    /** {@link #invalid(String)} for a member, who reads it in the app's language. */
    public static BadRequestException invalid(GameText text) {
        return new BadRequestException(text.english(), refusal(400, text));
    }

    /** Unique, foreign key and CHECK violations on H2 and MySQL. */
    public static boolean constraintViolation(SQLException error) {
        for (SQLException current = error; current != null; current = current.getNextException()) {
            String state = current.getSQLState();
            if (state != null && state.startsWith("23") || current.getErrorCode() == MYSQL_CHECK_VIOLATION) {
                return true;
            }
        }
        return false;
    }

    /** Validates a display text: not blank, at most {@code limit} characters, no control characters. */
    public static String text(String value, int limit, String label) {
        if (value == null || value.isBlank() || value.length() > limit
                || value.chars().anyMatch(character -> character < 32 || character == 127)) {
            throw invalid("Invalid " + label);
        }
        return value;
    }

}
