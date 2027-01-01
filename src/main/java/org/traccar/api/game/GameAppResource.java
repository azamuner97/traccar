/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.api.game;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.traccar.game.GameApp;
import org.traccar.game.GameAppService;
import org.traccar.game.GamePushPhones;

/** The own phone app of the signed-in member ({@link GameAppService}), and where its pushes go. */
@Path("game-app")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class GameAppResource extends GameApiResource {

    @Inject
    private GameAppService app;

    @Inject
    private GamePushPhones phones;

    @GET
    @Path("config")
    public Response config(@QueryParam("phoneId") String phoneId) throws Exception {
        return noStore(app.config(getUserId(), phoneId));
    }

    /** Makes this phone the one that sends for the member, and returns its key once. */
    @POST
    @Path("ready")
    public Response ready(GameApp.Phone phone) throws Exception {
        return noStore(app.ready(getUserId(), required(phone, "Phone required")));
    }

    @DELETE
    @Path("ready")
    public Response signedOut(@QueryParam("phoneId") String phoneId) throws Exception {
        app.signedOut(getUserId(), phoneId);
        return Response.noContent().build();
    }

    @POST
    @Path("status")
    public Response status(GameApp.Phone phone) throws Exception {
        app.status(getUserId(), required(phone, "Phone required"));
        return Response.noContent().build();
    }

    /** Also for an account that takes part in no game yet, like the page's own way ({@link GamePushPhones}). */
    @POST
    @Path("push")
    public Response push(GameApp.Push phone) throws Exception {
        phones.register(getUserId(), required(phone, "Phone required"));
        return Response.noContent().build();
    }

}
