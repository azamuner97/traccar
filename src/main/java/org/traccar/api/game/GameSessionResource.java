/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.api.game;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.traccar.game.GameAppService;
import org.traccar.game.GameControllerService;
import org.traccar.game.GameDeviceListService;
import org.traccar.game.GameDocumentService;
import org.traccar.game.GameEffectsService;
import org.traccar.game.GameExecutionService;
import org.traccar.game.GameJokerService;
import org.traccar.game.GameLogService;
import org.traccar.game.GamePhaseService;
import org.traccar.game.GamePlayingFieldService;
import org.traccar.game.GameRequestService;
import org.traccar.game.GameResetService;
import org.traccar.game.GameResource;
import org.traccar.game.GameResourceService;
import org.traccar.game.GameSessionService;
import org.traccar.game.GameSetup;
import org.traccar.game.GameSetupService;
import org.traccar.game.GameSnapshotService;
import org.traccar.game.GameText;
import org.traccar.game.GameTimetableService;
import org.traccar.game.GameTransportService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Game sessions of data model 2 for operators (administrators): sessions and their settings, members and their
 * bindings, resource rows, playing fields, documents (credentials, the device list) and checkpoints, the timetable,
 * logs, requests, jokers, rides and building visits, effects deliveries and the operator snapshot.
 *
 * <p>{@code GameControllerFilter} fences writes by path: effects, the game reset, {@code open}, {@code close},
 * {@code simulation-keys}, {@code members/*}, {@code resources/*}, {@code checkpoints/*}, {@code requests/*} and
 * {@code jokers/*} always, and
 * every write of the running session, such as {@code transport/*}. The setup needs the lease in every open session,
 * except a dry run. The game state ({@code state}) is fenced too,
 * except a stop without an epoch while no lease is active; a test event ({@code events/test}) is never fenced.
 */
@Path("game-sessions")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class GameSessionResource extends GameApiResource {

    public record Capabilities(int apiVersion) {
    }

    /** {@code schemaVersion} versions both the session and its settings. */
    public record CreateRequest(String name, Integer schemaVersion, JsonNode config) {
    }

    public record DocumentUpdate(Long expectedRevision, Integer schemaVersion, JsonNode document) {
    }

    public record Revision(long revision) {
    }

    public record MemberInput(String role, Integer number, String displayName) {
    }

    public record NameInput(String displayName) {
    }

    public record AccountInput(Long userId) {
    }

    public record TrackerInput(Long deviceId) {
    }

    public record MirrorInput(Long deviceId, Long sourceMemberId, String destinationRole, Long destinationMemberId) {
    }

    public record GroupInput(Long groupId, String purpose, Long memberId) {
    }

    public record RebindInput(Long resourceId) {
    }

    /** The timetable execution toggle. */
    public record TimetableExecution(Boolean enabled) {
    }

    /** A rejected device list (422): every failing row. */
    public record DeviceListRejection(String message, List<GameDeviceListService.RowError> errors) {
    }

    /** What an unfinished deletion or reset has left. */
    public record Remaining(int remainingDevices) {
    }

    /** A rejected setup (422): every broken rule. */
    public record SetupRejection(String message, List<GameSetup.RuleError> errors) {
    }

    /** A rejected timetable changeset (422): every failing change. */
    public record TimetableRejection(String message, List<GameTimetableService.ChangeError> errors) {
    }

    public record LogAppend(List<GameLogService.LogInput> entries) {
    }

    /** The requested game state: {@code running} or {@code stopped}. */
    public record StateChange(String state) {
    }

    /** A game reset; {@code resetId} (a UUID) becomes the new notification generation. */
    public record GameReset(String resetId) {
    }

    public record SimulationRequest(List<Long> memberIds) {
    }

    public record TestEvent(String message) {
    }

    public record RequestDecision(String decision, String message, String messageDe, String detail) {
    }

    /**
     * An operator's plan of a member's break, from {@code startsAt} (now when missing or past), with a break joker of
     * {@code durationSeconds} (optional when the member holds one duration, or beyond the allocation).
     */
    public record BreakPlan(Long memberId, String startsAt, Integer durationSeconds, Boolean overAllocate) {
    }

    /**
     * An operator's start of a member's hunter proximity joker, with a joker of {@code durationSeconds} (optional
     * when the member holds one duration, or beyond the allocation).
     */
    public record HunterProximityStart(Long memberId, Integer durationSeconds, Boolean overAllocate) {
    }

    /** An operator's new length of a break or hunter proximity joker: whole seconds in all, from its start. */
    public record DurationChange(Integer durationSeconds) {
    }

    @Inject
    private GameSessionService sessions;

    @Inject
    private GamePhaseService phases;

    @Inject
    private GameAppService app;

    @Inject
    private GameResourceService resources;

    @Inject
    private GamePlayingFieldService playingFields;

    @Inject
    private GameDocumentService documents;

    @Inject
    private GameTimetableService timetables;

    @Inject
    private GameDeviceListService deviceLists;

    @Inject
    private GameSetupService setups;

    @Inject
    private GameLogService logs;

    @Inject
    private GameRequestService requests;

    @Inject
    private GameJokerService jokers;

    @Inject
    private GameEffectsService effects;

    @Inject
    private GameSnapshotService snapshots;

    @Inject
    private GameExecutionService execution;

    @Inject
    private GameResetService resets;

    @Inject
    private GameTransportService transport;

    private static long expected(Long value) {
        if (value == null || value < 0) {
            throw new BadRequestException("expectedRevision is required");
        }
        return value;
    }

    private static GameResource.Kind kind(String value) {
        return switch (value) {
            case "mirrors" -> GameResource.Kind.MIRROR;
            case "groups" -> GameResource.Kind.GROUP;
            default -> throw new NotFoundException("Unknown game resource kind");
        };
    }

    // Sessions and settings ---------------------------------------------------------------------------------

    @GET
    @Path("capabilities")
    public Capabilities capabilities() throws Exception {
        checkOperator();
        return new Capabilities(GameSessionService.API_VERSION);
    }

    @GET
    public JsonNode list() throws Exception {
        checkOperator();
        return json(sessions.list());
    }

    @POST
    public JsonNode create(CreateRequest request) throws Exception {
        checkOperator();
        if (request == null || request.schemaVersion() == null) {
            throw new BadRequestException("name, schemaVersion and config are required");
        }
        return json(sessions.create(request.name(), request.schemaVersion(), request.schemaVersion(),
                request.config()));
    }

    @GET
    @Path("{id}")
    public JsonNode get(@PathParam("id") long id) throws Exception {
        checkOperator();
        return json(sessions.get(id));
    }

    /**
     * Deletes the session with its trackers, copies, groups and tracks for a few seconds: 202 while devices are left,
     * so that the caller repeats the request, and 204 when everything is deleted.
     */
    @DELETE
    @Path("{id}")
    public Response delete(@PathParam("id") long id) throws Exception {
        checkOperator();
        int remaining = sessions.delete(id);
        return remaining == 0 ? Response.noContent().build() : unfinished(remaining);
    }

    private static Response unfinished(int remainingDevices) {
        return Response.accepted(new Remaining(remainingDevices)).type(MediaType.APPLICATION_JSON).build();
    }

    /** Replaces the settings document based on the settings revision. */
    @PUT
    @Path("{id}/config")
    public Response updateSettings(@PathParam("id") long id, DocumentUpdate request) throws Exception {
        checkOperator();
        required(request, "Settings required");
        return refusable(() -> sessions.updateSettings(id, expected(request.expectedRevision()),
                required(request.schemaVersion(), "schemaVersion is required"), request.document()));
    }

    /** The session's game state: running or stopped. */
    @GET
    @Path("{id}/state")
    public JsonNode state(@PathParam("id") long id) throws Exception {
        checkOperator();
        return json(execution.get(id));
    }

    /**
     * Starts or stops the session's game. Fenced; without an epoch only a stop is accepted, while no lease is
     * active. Starting is refused while another session's game runs.
     */
    @PUT
    @Path("{id}/state")
    public JsonNode changeState(@PathParam("id") long id,
                                @HeaderParam(GameControllerService.EPOCH_HEADER) String header,
                                StateChange request) throws Exception {
        checkOperator();
        required(request, "State required");
        return json(execution.change(id, required(request.state(), "state is required"), getUserId(),
                GameControllerService.parseEpoch(header)));
    }

    /** Opens the session for its members: they get their links and see the game. */
    @POST
    @Path("{id}/open")
    public JsonNode open(@PathParam("id") long id) throws Exception {
        checkOperator();
        return json(phases.open(id, getUserId()));
    }

    /** Closes an open session whose game is stopped: its members lose their access and keep everything else. */
    @POST
    @Path("{id}/close")
    public JsonNode close(@PathParam("id") long id) throws Exception {
        checkOperator();
        return json(phases.close(id, getUserId()));
    }

    /** Whether the phones of the session's members are ready. */
    @GET
    @Path("{id}/ready")
    public Response ready(@PathParam("id") long id) throws Exception {
        checkOperator();
        return noStore(app.list(id));
    }

    /** Keys to upload simulated positions of members with, whose phones are not sending. */
    @POST
    @Path("{id}/simulation-keys")
    public Response simulationKeys(@PathParam("id") long id, SimulationRequest request) throws Exception {
        checkOperator();
        return noStore(app.simulate(id, required(request, "memberIds is required").memberIds()));
    }

    /**
     * Deletes what the stopped game of the session produced, keeping granted jokers and the timetable, and then the
     * tracks of its trackers and copies: 202 while devices are left, so that the caller repeats the request with the
     * same {@code resetId}.
     */
    @POST
    @Path("{id}/reset")
    public Response reset(@PathParam("id") long id, GameReset request) throws Exception {
        checkOperator();
        required(request, "Reset required");
        var result = resets.reset(id, required(request.resetId(), "resetId is required"), getUserId());
        return result.remainingDevices() == 0 ? Response.ok(json(result.notifications())).build()
                : unfinished(result.remainingDevices());
    }

    /** Writes a {@code game} test event and pushes it to administrators (for outage drills). */
    @POST
    @Path("{id}/events/test")
    public JsonNode testEvent(@PathParam("id") long id, TestEvent request) throws Exception {
        checkOperator();
        return json(execution.testEvent(id, request == null ? null : request.message(), getUserId()));
    }

    /** Everything the Tool loads and recovers a session from, at one database snapshot. */
    @GET
    @Path("{id}/snapshot")
    public Response snapshot(@PathParam("id") long id) throws Exception {
        checkOperator();
        return noStore(snapshots.snapshot(id));
    }

    // Members -----------------------------------------------------------------------------------------------

    @GET
    @Path("{id}/members")
    public JsonNode members(@PathParam("id") long id) throws Exception {
        checkOperator();
        return json(members().list(id));
    }

    /** Plans a member without account or tracker; without a number it gets the next one never used. */
    @POST
    @Path("{id}/members")
    public JsonNode plan(@PathParam("id") long id, MemberInput input) throws Exception {
        checkOperator();
        required(input, "Member required");
        return json(members().plan(id, input.role(), input.number(), input.displayName()));
    }

    @PUT
    @Path("{id}/members/{memberId}/name")
    public JsonNode renameMember(@PathParam("id") long id, @PathParam("memberId") long memberId, NameInput input)
            throws Exception {
        checkOperator();
        required(input, "Display name required");
        return json(members().rename(id, memberId, input.displayName()));
    }

    @PUT
    @Path("{id}/members/{memberId}/account")
    public JsonNode bindAccount(@PathParam("id") long id, @PathParam("memberId") long memberId,
                                AccountInput input) throws Exception {
        checkOperator();
        required(input, "Account required");
        return json(members().bindAccount(id, memberId, required(input.userId(), "userId is required")));
    }

    @DELETE
    @Path("{id}/members/{memberId}/account")
    public JsonNode unbindAccount(@PathParam("id") long id, @PathParam("memberId") long memberId)
            throws Exception {
        checkOperator();
        return json(members().unbindAccount(id, memberId));
    }

    @PUT
    @Path("{id}/members/{memberId}/tracker")
    public JsonNode bindTracker(@PathParam("id") long id, @PathParam("memberId") long memberId,
                                TrackerInput input) throws Exception {
        checkOperator();
        required(input, "Tracker required");
        return json(members().bindTracker(id, memberId, required(input.deviceId(), "deviceId is required")));
    }

    @DELETE
    @Path("{id}/members/{memberId}/tracker")
    public JsonNode unbindTracker(@PathParam("id") long id, @PathParam("memberId") long memberId)
            throws Exception {
        checkOperator();
        return json(members().unbindTracker(id, memberId));
    }

    @POST
    @Path("{id}/members/{memberId}/retire")
    public JsonNode retire(@PathParam("id") long id, @PathParam("memberId") long memberId) throws Exception {
        checkOperator();
        return json(members().retire(id, memberId));
    }

    // Resource rows -----------------------------------------------------------------------------------------

    @GET
    @Path("{id}/resources")
    public JsonNode resources(@PathParam("id") long id) throws Exception {
        checkOperator();
        sessions.get(id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mirrors", resources.mirrors(id));
        result.put("groups", resources.groups(id));
        return json(result);
    }

    @POST
    @Path("{id}/resources/mirrors")
    public JsonNode addMirror(@PathParam("id") long id, MirrorInput input) throws Exception {
        checkOperator();
        required(input, "Mirror required");
        return json(resources.addMirror(id, required(input.deviceId(), "deviceId is required"),
                required(input.sourceMemberId(), "sourceMemberId is required"), input.destinationRole(),
                input.destinationMemberId()));
    }

    @POST
    @Path("{id}/resources/groups")
    public JsonNode addGroup(@PathParam("id") long id, GroupInput input) throws Exception {
        checkOperator();
        required(input, "Group required");
        return json(resources.addGroup(id, required(input.groupId(), "groupId is required"), input.purpose(),
                input.memberId()));
    }

    /** Moves an active row to retiring: it stays owned until cleanup removes it. */
    @POST
    @Path("{id}/resources/{kind}/{rowId}/retire")
    public JsonNode retireResource(@PathParam("id") long id, @PathParam("kind") String kind,
                                   @PathParam("rowId") long rowId) throws Exception {
        checkOperator();
        return json(resources.retire(kind(kind), id, rowId));
    }

    @POST
    @Path("{id}/resources/{kind}/{rowId}/reactivate")
    public JsonNode reactivateResource(@PathParam("id") long id, @PathParam("kind") String kind,
                                       @PathParam("rowId") long rowId) throws Exception {
        checkOperator();
        return json(resources.reactivate(kind(kind), id, rowId));
    }

    /** Replaces the Traccar device or group of an active row. */
    @PUT
    @Path("{id}/resources/{kind}/{rowId}")
    public JsonNode rebindResource(@PathParam("id") long id, @PathParam("kind") String kind,
                                   @PathParam("rowId") long rowId, RebindInput input) throws Exception {
        checkOperator();
        required(input, "Resource required");
        return json(resources.rebind(kind(kind), id, rowId, required(input.resourceId(), "resourceId is required")));
    }

    /** Removes a retiring row once cleanup is done. */
    @DELETE
    @Path("{id}/resources/{kind}/{rowId}")
    public Response removeResource(@PathParam("id") long id, @PathParam("kind") String kind,
                                   @PathParam("rowId") long rowId) throws Exception {
        checkOperator();
        resources.remove(kind(kind), id, rowId);
        return Response.noContent().build();
    }

    // Playing fields ----------------------------------------------------------------------------------------

    /** The geofences the session uses, with their groups, states and times, and those it could take. */
    @GET
    @Path("{id}/playing-fields")
    public JsonNode playingFields(@PathParam("id") long id) throws Exception {
        checkOperator();
        return json(playingFields.get(id));
    }

    /** Takes an available geofence into the session, or replaces the groups and times of a field. */
    @PUT
    @Path("{id}/playing-fields/{geofenceId}")
    public JsonNode updatePlayingField(@PathParam("id") long id, @PathParam("geofenceId") long geofenceId,
                                       GamePlayingFieldService.Input input) throws Exception {
        checkOperator();
        expected(required(input, "Playing field required").expectedRevision());
        return json(playingFields.update(id, geofenceId, input, actor()));
    }

    /** Shows, activates or hides a field now. */
    @POST
    @Path("{id}/playing-fields/{geofenceId}/state")
    public JsonNode changePlayingFieldState(@PathParam("id") long id, @PathParam("geofenceId") long geofenceId,
                                            GamePlayingFieldService.StateInput input) throws Exception {
        checkOperator();
        expected(required(input, "State required").expectedRevision());
        return json(playingFields.changeState(id, geofenceId, input, actor()));
    }

    /** Deletes a field with its geofence, or a geofence that no session uses. */
    @DELETE
    @Path("{id}/playing-fields/{geofenceId}")
    public Response deletePlayingField(@PathParam("id") long id, @PathParam("geofenceId") long geofenceId,
                                       @QueryParam("expectedRevision") long expectedRevision) throws Exception {
        checkOperator();
        playingFields.delete(id, geofenceId, expectedRevision, actor());
        return Response.noContent().build();
    }

    // Documents and checkpoints -----------------------------------------------------------------------------

    /** The decrypted generated credentials; 503 when the server's key is missing or wrong. */
    @GET
    @Path("{id}/credentials")
    public Response credentials(@PathParam("id") long id) throws Exception {
        checkOperator();
        return noStore(documents.credentials(id));
    }

    @PUT
    @Path("{id}/credentials")
    public Revision updateCredentials(@PathParam("id") long id, DocumentUpdate request) throws Exception {
        checkOperator();
        required(request, "Credentials required");
        return new Revision(documents.updateCredentials(id, expected(request.expectedRevision()),
                request.document()));
    }

    /** Who plays what, the group names, and who sees whose real trackers. */
    @GET
    @Path("{id}/setup")
    public JsonNode setup(@PathParam("id") long id) throws Exception {
        checkOperator();
        return json(setups.get(id));
    }

    /**
     * Makes the session the one of the given setup, with trackers, copies, groups and access: 409 for a stale
     * revision, a closed session or a person in another open session, 422 listing every broken rule. A dry run
     * answers the same and changes nothing. An open session needs the controller lease.
     */
    @PUT
    @Path("{id}/setup")
    public Response updateSetup(@PathParam("id") long id, @QueryParam("dryRun") boolean dryRun,
                                GameSetup.Update request) throws Exception {
        checkOperator();
        required(request, "Setup required");
        try {
            return Response.ok(json(setups.update(id, request, dryRun))).type(MediaType.APPLICATION_JSON).build();
        } catch (GameSetup.Rejected rejected) {
            return Response.status(422).entity(json(new SetupRejection(rejected.getMessage(), rejected.errors())))
                    .type(MediaType.APPLICATION_JSON).build();
        }
    }

    /** The device list (the desired list of trackers); revision 0 with no devices when none was saved. */
    @GET
    @Path("{id}/device-list")
    public JsonNode deviceList(@PathParam("id") long id) throws Exception {
        checkOperator();
        return json(deviceLists.get(id));
    }

    /**
     * Stores the device list based on {@code expectedRevision}: 409 for a stale revision, 422 listing every failing
     * row. Saving applies nothing; device setup applies the stored list.
     */
    @PUT
    @Path("{id}/device-list")
    public Response updateDeviceList(@PathParam("id") long id, DocumentUpdate request) throws Exception {
        checkOperator();
        required(request, "Device list required");
        long expected = expected(request.expectedRevision());
        try {
            return Response.ok(json(deviceLists.update(id, expected, request.document())))
                    .type(MediaType.APPLICATION_JSON).build();
        } catch (GameDeviceListService.Rejected rejected) {
            return Response.status(422).entity(json(new DeviceListRejection(rejected.getMessage(),
                    rejected.errors()))).type(MediaType.APPLICATION_JSON).build();
        }
    }

    @GET
    @Path("{id}/checkpoints")
    public JsonNode checkpoints(@PathParam("id") long id) throws Exception {
        checkOperator();
        return json(documents.checkpoints(id));
    }

    @GET
    @Path("{id}/checkpoints/{component}")
    public JsonNode checkpoint(@PathParam("id") long id, @PathParam("component") String component)
            throws Exception {
        checkOperator();
        return json(documents.checkpoint(id, component));
    }

    @PUT
    @Path("{id}/checkpoints/{component}")
    public JsonNode putCheckpoint(@PathParam("id") long id, @PathParam("component") String component,
                                  DocumentUpdate request) throws Exception {
        checkOperator();
        required(request, "Checkpoint required");
        return json(documents.putCheckpoint(id, component, expected(request.expectedRevision()),
                required(request.schemaVersion(), "schemaVersion is required"), request.document()));
    }

    @DELETE
    @Path("{id}/checkpoints/{component}")
    public Response deleteCheckpoint(@PathParam("id") long id, @PathParam("component") String component)
            throws Exception {
        checkOperator();
        documents.deleteCheckpoint(id, component);
        return Response.noContent().build();
    }

    // Timetable and logs ------------------------------------------------------------------------------------

    @GET
    @Path("{id}/timetable")
    public JsonNode timetable(@PathParam("id") long id) throws Exception {
        checkOperator();
        return json(timetables.get(id));
    }

    /**
     * Applies a timetable changeset all-or-nothing (plan 1.4): 409 for a stale {@code baseRevision} or a reused
     * {@code changeId} with other changes, 422 listing every failing change.
     */
    @POST
    @Path("{id}/timetable/changes")
    public Response timetableChanges(@PathParam("id") long id, GameTimetableService.ChangeSet changeSet)
            throws Exception {
        checkOperator();
        try {
            return Response.ok(json(timetables.changes(id, changeSet))).type(MediaType.APPLICATION_JSON).build();
        } catch (GameTimetableService.Rejected rejected) {
            return Response.status(422).entity(json(new TimetableRejection(rejected.getMessage(), rejected.errors())))
                    .type(MediaType.APPLICATION_JSON).build();
        }
    }

    /** Switches timetable execution on or off; it runs only while it is on and the game is running. */
    @PUT
    @Path("{id}/timetable/execution")
    public JsonNode timetableExecution(@PathParam("id") long id, TimetableExecution request) throws Exception {
        checkOperator();
        if (request == null || request.enabled() == null) {
            throw new BadRequestException("enabled is required");
        }
        return json(timetables.setExecution(id, request.enabled(), getUserId()));
    }

    @GET
    @Path("{id}/logs")
    public JsonNode logs(@PathParam("id") long id, @QueryParam("after") String after, @QueryParam("limit") int limit,
                         @QueryParam("category") String category, @QueryParam("events") boolean events)
            throws Exception {
        checkOperator();
        return json(logs.list(id, after, limit, category, events));
    }

    @POST
    @Path("{id}/logs")
    public Response appendLogs(@PathParam("id") long id, LogAppend request) throws Exception {
        checkOperator();
        logs.append(id, request == null ? null : request.entries());
        return Response.noContent().build();
    }

    // Requests ----------------------------------------------------------------------------------------------

    /** Open requests ({@code state} other than {@code all}) or every request, newest first. */
    @GET
    @Path("{id}/requests")
    public JsonNode listRequests(@PathParam("id") long id, @QueryParam("state") String state,
                                 @QueryParam("limit") int limit) throws Exception {
        checkOperator();
        return json(requests.operatorList(id, !"all".equals(state), limit));
    }

    /** The controller's decision: {@code await} (operator approval needed), {@code approve} or {@code reject}. */
    @POST
    @Path("{id}/requests/{requestId}/decision")
    public JsonNode decideRequest(@PathParam("id") long id, @PathParam("requestId") long requestId,
                                  RequestDecision decision) throws Exception {
        checkOperator();
        required(decision, "Decision required");
        return json(requests.decide(id, requestId, decision.decision(),
                GameText.of(decision.message(), decision.messageDe()), decision.detail()));
    }

    @POST
    @Path("{id}/requests/{requestId}/claim")
    public JsonNode claimRequest(@PathParam("id") long id, @PathParam("requestId") long requestId,
                                 @HeaderParam(GameControllerService.EPOCH_HEADER) String header) throws Exception {
        checkOperator();
        return json(requests.claim(id, requestId, epoch(header, "Claiming")));
    }

    // Jokers ------------------------------------------------------------------------------------------------

    @GET
    @Path("{id}/jokers")
    public JsonNode jokerOverview(@PathParam("id") long id) throws Exception {
        checkOperator();
        return json(jokers.overview(id));
    }

    @GET
    @Path("{id}/jokers/ledger")
    public JsonNode jokerLedger(@PathParam("id") long id, @QueryParam("limit") int limit) throws Exception {
        checkOperator();
        return json(jokers.ledger(id, limit));
    }

    /**
     * Grants (positive quantity) or revokes (negative) unused jokers of a member, or of the hunters' pool. The answer
     * is the inventory, or the joker row of a limit joker of transport and buildings.
     */
    @POST
    @Path("{id}/jokers/change")
    public Response changeJokers(@PathParam("id") long id, GameJokerService.Change change) throws Exception {
        checkOperator();
        String actor = actor();
        return refusable(() -> change != null && GameJokerService.limitType(change.type())
                ? jokers.changeLimit(id, change, actor) : jokers.change(id, change, actor));
    }

    @POST
    @Path("{id}/jokers/breaks")
    public JsonNode planBreak(@PathParam("id") long id, BreakPlan plan) throws Exception {
        checkOperator();
        required(plan, "Break plan required");
        return json(jokers.planBreak(id, required(plan.memberId(), "memberId is required"), plan.startsAt(),
                plan.durationSeconds(), Boolean.TRUE.equals(plan.overAllocate()), actor()));
    }

    /** Starts a member's hunter proximity joker now; the answer is the joker. */
    @POST
    @Path("{id}/jokers/hunter-proximity")
    public JsonNode startHunterProximity(@PathParam("id") long id, HunterProximityStart start) throws Exception {
        checkOperator();
        required(start, "Hunter proximity start required");
        return json(jokers.startHunterProximity(id, required(start.memberId(), "memberId is required"),
                start.durationSeconds(), Boolean.TRUE.equals(start.overAllocate()), actor()));
    }

    /** Stops an active hunter proximity joker ({@code stopped}); its joker is not returned. */
    @POST
    @Path("{id}/jokers/hunter-proximity/{hunterProximityId}/stop")
    public JsonNode stopHunterProximity(@PathParam("id") long id,
                                        @PathParam("hunterProximityId") long hunterProximityId) throws Exception {
        checkOperator();
        return json(jokers.stopHunterProximity(id, hunterProximityId, actor()));
    }

    /**
     * Changes an active hunter proximity joker's length to {@code durationSeconds} in all, counted from its start
     * (API 16); the joker accounting stays. The answer is the joker.
     */
    @POST
    @Path("{id}/jokers/hunter-proximity/{hunterProximityId}/duration")
    public JsonNode changeHunterProximityDuration(@PathParam("id") long id,
                                                  @PathParam("hunterProximityId") long hunterProximityId,
                                                  DurationChange change) throws Exception {
        checkOperator();
        required(change, "Duration change required");
        return json(jokers.changeHunterProximityDuration(id, hunterProximityId, change.durationSeconds(), actor()));
    }

    /** Ends a running break now ({@code endReason} {@code stopped}; API 16); its joker stays used. */
    @POST
    @Path("{id}/jokers/breaks/{breakId}/stop")
    public JsonNode stopBreak(@PathParam("id") long id, @PathParam("breakId") long breakId) throws Exception {
        checkOperator();
        return json(jokers.stopBreak(id, breakId, actor()));
    }

    /**
     * Changes a planned, waiting or running break's length to {@code durationSeconds} in all, counted from its
     * (planned) start (API 16); the joker accounting stays. The answer is the break.
     */
    @POST
    @Path("{id}/jokers/breaks/{breakId}/duration")
    public JsonNode changeBreakDuration(@PathParam("id") long id, @PathParam("breakId") long breakId,
                                        DurationChange change) throws Exception {
        checkOperator();
        required(change, "Duration change required");
        return json(jokers.changeBreakDuration(id, breakId, change.durationSeconds(), actor()));
    }

    // Transport and buildings -------------------------------------------------------------------------------

    /** The rides and building visits of every player and supporter, with their totals and exceeded limits. */
    @GET
    @Path("{id}/transport")
    public JsonNode transport(@PathParam("id") long id) throws Exception {
        checkOperator();
        return json(transport.overview(id));
    }

    @POST
    @Path("{id}/transport/entries")
    public Response addTransport(@PathParam("id") long id, GameTransportService.Add input) throws Exception {
        checkOperator();
        String actor = actor();
        return refusable(() -> transport.add(id, input, actor));
    }

    /** Corrects an entry; without {@code leftAt} it is open. */
    @PUT
    @Path("{id}/transport/entries/{entryId}")
    public Response editTransport(@PathParam("id") long id, @PathParam("entryId") long entryId,
                                  GameTransportService.Edit input) throws Exception {
        checkOperator();
        String actor = actor();
        return refusable(() -> transport.edit(id, entryId, input, actor));
    }

    @DELETE
    @Path("{id}/transport/entries/{entryId}")
    public Response deleteTransport(@PathParam("id") long id, @PathParam("entryId") long entryId,
                                    @QueryParam("expectedRevision") Long expectedRevision) throws Exception {
        checkOperator();
        String actor = actor();
        return refusable(() -> transport.delete(id, entryId, expectedRevision, actor));
    }

    /** The totals that adding, correcting or deleting an entry would give; nothing changes. */
    @POST
    @Path("{id}/transport/preview")
    public Response previewTransport(@PathParam("id") long id, GameTransportService.PreviewInput input)
            throws Exception {
        checkOperator();
        String actor = actor();
        return refusable(() -> transport.preview(id, input, actor));
    }

    /** Starts the penalty of an exceeded limit that waits for a decision: a live ping to the hunters. */
    @POST
    @Path("{id}/transport/violations/{violationId}/penalty")
    public Response penalizeTransport(@PathParam("id") long id, @PathParam("violationId") long violationId,
                                      GameTransportService.Penalty input) throws Exception {
        checkOperator();
        String actor = actor();
        return refusable(() -> transport.penalize(id, violationId, input, actor));
    }

    @POST
    @Path("{id}/transport/violations/{violationId}/ignore")
    public Response ignoreTransport(@PathParam("id") long id, @PathParam("violationId") long violationId)
            throws Exception {
        checkOperator();
        String actor = actor();
        return refusable(() -> transport.ignore(id, violationId, actor));
    }

    // Effects -----------------------------------------------------------------------------------------------

    /**
     * Applies one fenced, idempotent effects delivery under the epoch that the controller fence admitted. After
     * commit, the services publish positions, invalidations, proximity access changes and queued pushes.
     */
    @POST
    @Path("{id}/effects")
    public JsonNode applyEffects(@PathParam("id") long id,
                                 @HeaderParam(GameControllerService.EPOCH_HEADER) String header,
                                 GameEffectsService.Delivery delivery) throws Exception {
        checkOperator();
        return json(effects.apply(id, epoch(header, "Effects"), delivery));
    }

    /**
     * The recorded outcome of a delivery (as a replay), under any epoch, or 404 when it was never recorded. After
     * re-acquiring control the Tool reconciles each uncertain delivery from it instead of sending it again.
     */
    @GET
    @Path("{id}/effects/{deliveryId}")
    public JsonNode effectsOutcome(@PathParam("id") long id, @PathParam("deliveryId") String deliveryId)
            throws Exception {
        checkOperator();
        return json(effects.lookup(id, deliveryId));
    }

}
