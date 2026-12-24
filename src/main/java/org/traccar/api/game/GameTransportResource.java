/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.api.game;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.traccar.game.GameTransportService;

/**
 * Rides and building visits of the caller: players and supporters see and record their own, spectators read
 * everyone's, hunters get 403. A write answers the new state with the {@code entryId} it was about, or 422 with the
 * reasons.
 */
@Path("game-transport")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class GameTransportResource extends GameApiResource {

    @Inject
    private GameTransportService transport;

    @GET
    public JsonNode own() throws Exception {
        return json(transport.own(caller()));
    }

    /** Enters a ride or building, and with {@code leave} leaves the open one at the same moment. */
    @POST
    @Path("entries")
    public Response enter(GameTransportService.Enter input) throws Exception {
        return refusable(() -> transport.enter(caller(), input));
    }

    @POST
    @Path("entries/{id}/leave")
    public Response leave(@PathParam("id") long id, GameTransportService.Leave input) throws Exception {
        return refusable(() -> transport.leave(caller(), id, input));
    }

    @PUT
    @Path("entries/{id}/stations")
    public Response stations(@PathParam("id") long id, GameTransportService.Stations input) throws Exception {
        return refusable(() -> transport.changeStations(caller(), id, input));
    }

}
