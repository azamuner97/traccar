/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.servlet.ServletRequest;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.core.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.api.security.UserPrincipal;
import org.traccar.game.GameControllerService;
import org.traccar.game.GameExecutionService;
import org.traccar.game.GameOwnershipService;
import org.traccar.game.GameTransactions;
import org.traccar.game.GameUnfencedWrites;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Fences mutations with the game controller lease.
 * <ul>
 * <li>Game endpoints that change execution state require the current {@code controllerEpoch}: effects, the game reset,
 * opening and closing, simulation keys, members, resource rows, checkpoints, requests and jokers of any session, every
 * write of the running session (its game state, {@code running}, its timetable changes and execution toggle), and every
 * write of game notifications and proximity except what an app reports: a shown alert and its language.
 * Configuration edits of a stored session that is not running (settings, credentials, playing fields, the device
 * list, timetable changes and toggle, logs) and session creation need only their revision check; the game state is
 * checked again under the session lock ({@link GameUnfencedWrites}), so an edit that meets a game started meanwhile
 * answers 423. Without a controller nobody changes a running session, while the server's own execution goes on.</li>
 * <li>The game state ({@code PUT game-sessions/{id}/state}) is fenced, with one exception: without an epoch, any
 * administrator may stop a game while no lease is active ({@link GameExecutionService#change} accepts only a stop
 * then, and records who stopped it). Other accounts get the resource's 403 whatever the lease, so they cannot tell
 * whether a Tool controls the game. A test event ({@code POST game-sessions/{id}/events/test}) is never fenced: it
 * only writes a log row.</li>
 * <li>Standard mutations of the Traccar resources that any session owns ({@link GameOwnershipService}: the
 * accounts of open sessions, members' trackers, mirrors, groups, and the geofences of playing fields that are shown,
 * active or planned for a time), and pushes that reach members of the running session, require the epoch while a lease
 * is held. While no lease is held, administrators may make them; the change is recorded for Tool to report on its next
 * acquisition. Pushes that reach members of the running session count as such changes.</li>
 * <li>A game write (also a configuration edit of a stored session) or a Traccar mutation fenced above that carries
 * an epoch must carry the current one; the controller endpoints, the test event and Traccar endpoints outside this
 * list ignore the header. A failed check answers 423 to administrators only; other accounts get 403 and learn
 * nothing about the lease.</li>
 * </ul>
 * Users updating their own account are never fenced: participants register push tokens and save preferences
 * that way while a game runs.
 * A fenced request holds the controller fence shared until its response, so acquisition, release and takeover
 * wait for it to complete.
 */
@Priority(Priorities.USER + 100)
public class GameControllerFilter implements ContainerRequestFilter, ContainerResponseFilter {

    private static final Logger LOGGER = LoggerFactory.getLogger(GameControllerFilter.class);

    public static final String FENCE_PROPERTY = "org.traccar.gameControllerFence";
    private static final String UNFENCED_PROPERTY = "org.traccar.gameControllerUnfenced";

    private static final Set<String> STANDARD = Set.of("devices", "groups", "users", "geofences");
    /** Parts of a session path fenced whatever session they name: exact parts, and first segments. */
    private static final Set<String> ALWAYS_FENCED_PARTS = Set.of("effects", "reset", "open", "close",
            "simulation-keys");
    private static final Set<String> ALWAYS_FENCED_SEGMENTS = Set.of(
            "members", "resources", "checkpoints", "requests", "jokers");
    private static final Set<List<String>> APP_REPORTS = Set.of(
            List.of("game-notifications", "shown"), List.of("game-notifications", "language"));
    private static final String STATE_PART = "state";
    /** Fenced while the session is open, because its members see the change at once; a dry run never is. */
    private static final String SETUP_PART = "setup";
    private static final String TEST_EVENT_PART = "events/test";

    private enum Decision { NONE, REQUIRED, OWNED, STANDARD, GAME_STATE, CONFIGURATION }

    /** One shared hold of the fence, released exactly once by the response filter or the servlet fallback. */
    public static final class Hold {
        private final GameControllerService service;
        private final long stamp;
        private final AtomicBoolean released = new AtomicBoolean();

        Hold(GameControllerService service, long stamp) {
            this.service = service;
            this.stamp = stamp;
        }

        public void release() {
            if (released.compareAndSet(false, true)) {
                service.unlockShared(stamp);
            }
        }
    }

    @Inject
    private GameControllerService controller;

    @Inject
    private GameExecutionService execution;

    @Inject
    private GameOwnershipService ownership;

    @Inject
    private GameTransactions transactions;

    @Inject
    private DataSource dataSource;

    @Inject
    private ObjectMapper objectMapper;

    /** Servlet-level fallback that releases a hold left behind by an aborted response. */
    public static void releaseFrom(ServletRequest request) {
        GameUnfencedWrites.end();
        if (request.getAttribute(FENCE_PROPERTY) instanceof Hold hold) {
            hold.release();
            request.removeAttribute(FENCE_PROPERTY);
        }
    }

    private static Response locked(String message) {
        return Response.status(GameControllerService.LOCKED).entity(message).type(MediaType.TEXT_PLAIN).build();
    }

    private static Long number(String value) {
        return GamePermissionBodies.number(value);
    }

    @Override
    public void filter(ContainerRequestContext request) {
        String method = request.getMethod();
        if ("GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method)
                || request.getSecurityContext() == null
                || !(request.getSecurityContext().getUserPrincipal() instanceof UserPrincipal principal)) {
            return;
        }
        long userId = principal.getUserId();
        Long epoch;
        try {
            epoch = GameControllerService.parseEpoch(request.getHeaderString(GameControllerService.EPOCH_HEADER));
        } catch (BadRequestException error) {
            request.abortWith(Response.status(Response.Status.BAD_REQUEST)
                    .entity(error.getMessage()).type(MediaType.TEXT_PLAIN).build());
            return;
        }
        List<String> path = new ArrayList<>();
        for (PathSegment segment : request.getUriInfo().getPathSegments()) {
            if (!segment.getPath().isEmpty()) {
                path.add(segment.getPath());
            }
        }
        try {
            Decision decision = classify(method, path, request, userId);
            switch (decision) {
                case NONE -> { }
                case REQUIRED -> fence(request, userId, epoch);
                case STANDARD -> {
                    if (epoch != null) {
                        fence(request, userId, epoch);
                    }
                }
                case GAME_STATE -> {
                    if (epoch != null) {
                        fence(request, userId, epoch);
                    } else if (controller.status().active() && controller.administrator(userId)) {
                        // Other accounts get the resource's 403: they never learn whether a Tool controls the game.
                        request.abortWith(locked("Tool controls the game; stop it in Tool, or release control first"));
                    }
                }
                case CONFIGURATION -> {
                    if (epoch != null) {
                        // A carried epoch must be current, also where none is needed.
                        fence(request, userId, epoch);
                    } else if (path.size() > 1 && number(path.get(1)) != null) {
                        // Checked again under the session lock: the game may start before the write locks it.
                        GameUnfencedWrites.begin(number(path.get(1)));
                    }
                }
                case OWNED -> {
                    if (epoch != null) {
                        fence(request, userId, epoch);
                    } else if (controller.status().active()) {
                        request.abortWith(locked("Tool controls this game resource; change it in Tool,"
                                + " or release control first"));
                    } else {
                        request.setProperty(UNFENCED_PROPERTY, method + " /api/" + String.join("/", path));
                    }
                }
                default -> throw new IllegalStateException();
            }
        } catch (WebApplicationException error) {
            Response response = error.getResponse();
            request.abortWith(Response.status(response.getStatus())
                    .entity(error.getMessage()).type(MediaType.TEXT_PLAIN).build());
        } catch (Exception error) {
            LOGGER.warn("Game controller fencing failed", error);
            request.abortWith(Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity("Game controller fencing failed").type(MediaType.TEXT_PLAIN).build());
        }
    }

    private void fence(ContainerRequestContext request, long userId, Long epoch) throws Exception {
        long stamp = controller.lockShared();
        Hold hold = new Hold(controller, stamp);
        try {
            controller.check(userId, epoch);
        } catch (Exception error) {
            hold.release();
            if (error instanceof WebApplicationException && !controller.administrator(userId)) {
                // Fenced writes are the operator's: other accounts get 403 and learn nothing about the lease.
                throw new ForbiddenException();
            }
            throw error;
        }
        request.setProperty(FENCE_PROPERTY, hold);
    }

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        GameUnfencedWrites.end();
        if (request.getProperty(FENCE_PROPERTY) instanceof Hold hold) {
            hold.release();
            request.removeProperty(FENCE_PROPERTY);
        }
        if (request.getProperty(UNFENCED_PROPERTY) instanceof String detail
                && response.getStatus() >= 200 && response.getStatus() < 300
                && request.getSecurityContext().getUserPrincipal() instanceof UserPrincipal principal) {
            try {
                controller.recordUnfencedEdit(principal.getUserId(), detail);
            } catch (Exception error) {
                LOGGER.warn("Unfenced game resource edit could not be recorded", error);
            }
        }
    }

    private Decision classify(String method, List<String> path, ContainerRequestContext request, long userId)
            throws Exception {
        if (path.isEmpty()) {
            return Decision.NONE;
        }
        String root = path.getFirst();
        switch (root) {
            case "game-controller" -> {
                return Decision.NONE;
            }
            case "game-notifications", "game-proximity" -> {
                // An app reports the alerts it shows and its language, whoever controls the game.
                return APP_REPORTS.contains(path) && "POST".equals(method) ? Decision.NONE : Decision.REQUIRED;
            }
            case "game-sessions" -> {
                if (path.size() < 2) {
                    return Decision.CONFIGURATION;
                }
                Long id = number(path.get(1));
                String part = String.join("/", path.subList(2, path.size()));
                if (STATE_PART.equals(part)) {
                    return Decision.GAME_STATE;
                }
                if (TEST_EVENT_PART.equals(part)) {
                    return Decision.NONE;
                }
                if (ALWAYS_FENCED_PARTS.contains(part)
                        || path.size() > 2 && ALWAYS_FENCED_SEGMENTS.contains(path.get(2))) {
                    return Decision.REQUIRED;
                }
                if (SETUP_PART.equals(part)
                        && "true".equals(request.getUriInfo().getQueryParameters().getFirst("dryRun"))) {
                    return Decision.NONE;
                }
                Long running = execution.runningSessionId();
                return id != null && (id.equals(running) || SETUP_PART.equals(part) && execution.sessionOpen(id))
                        ? Decision.REQUIRED : Decision.CONFIGURATION;
            }
            case "permissions" -> {
                return owned(permissionTargets(request)) ? Decision.OWNED : Decision.STANDARD;
            }
            case "positions" -> {
                if (!"DELETE".equals(method)) {
                    return Decision.NONE;
                }
                Long deviceId = path.size() > 1 ? positionDevice(number(path.get(1)))
                        : number(request.getUriInfo().getQueryParameters().getFirst("deviceId"));
                return deviceId != null && ownership.owned().devices().contains(deviceId)
                        ? Decision.OWNED : Decision.STANDARD;
            }
            case "notifications" -> {
                if (path.size() < 2 || !"send".equals(path.get(1))) {
                    return Decision.NONE;
                }
                Long running = execution.runningSessionId();
                if (running == null) {
                    return Decision.STANDARD;
                }
                Set<Long> members = memberAccounts(running);
                List<String> recipients = request.getUriInfo().getQueryParameters().get("userId");
                boolean reachesMember = recipients == null || recipients.isEmpty()
                        ? !members.isEmpty()
                        : recipients.stream().map(GameControllerFilter::number).anyMatch(members::contains);
                return reachesMember ? Decision.OWNED : Decision.STANDARD;
            }
            default -> {
                if (!STANDARD.contains(root)) {
                    return Decision.NONE;
                }
                Long id = path.size() > 1 ? number(path.get(1)) : null;
                if (id == null || "users".equals(root) && id == userId) {
                    return Decision.STANDARD;
                }
                return owned(Map.of(root, Set.of(id))) ? Decision.OWNED : Decision.STANDARD;
            }
        }
    }

    /** The accounts that play in a session. */
    private Set<Long> memberAccounts(long sessionId) throws Exception {
        return transactions.read(transaction -> Set.copyOf(transaction.list("SELECT openuserid FROM"
                + " tc_game_session_members WHERE gamesessionid = ? AND openuserid IS NOT NULL",
                rows -> rows.getLong(1), sessionId)));
    }

    private boolean owned(Map<String, Set<Long>> targets) throws Exception {
        if (targets.isEmpty()) {
            return false;
        }
        var owned = ownership.owned();
        for (var entry : targets.entrySet()) {
            Set<Long> ids = switch (entry.getKey()) {
                case "devices" -> owned.devices();
                case "groups" -> owned.groups();
                case "users" -> owned.users();
                case "geofences" -> owned.geofences();
                default -> Set.of();
            };
            if (entry.getValue().stream().anyMatch(ids::contains)) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Set<Long>> permissionTargets(ContainerRequestContext request) throws Exception {
        byte[] body = request.getEntityStream().readAllBytes();
        request.setEntityStream(new ByteArrayInputStream(body));
        if (body.length == 0) {
            return Map.of();
        }
        Map<String, Set<Long>> result = new LinkedHashMap<>();
        for (GamePermissionBodies.Link link : GamePermissionBodies.read(objectMapper, objectMapper.readTree(body))) {
            target(result, link.ownerKind(), link.ownerId());
            target(result, link.propertyKind(), link.propertyId());
        }
        return result;
    }

    private static void target(Map<String, Set<Long>> result, String kind, long id) {
        if (kind != null) {
            result.computeIfAbsent(kind, ignored -> new java.util.HashSet<>()).add(id);
        }
    }

    private Long positionDevice(Long positionId) throws Exception {
        if (positionId == null) {
            return null;
        }
        try (var connection = dataSource.getConnection();
             var query = connection.prepareStatement("SELECT deviceid FROM tc_positions WHERE id = ?")) {
            query.setLong(1, positionId);
            try (var rows = query.executeQuery()) {
                return rows.next() ? rows.getLong(1) : null;
            }
        }
    }
}
