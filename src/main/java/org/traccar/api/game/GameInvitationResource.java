package org.traccar.api.game;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.security.PermitAll;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.traccar.game.GameInvitationService;
import org.traccar.helper.LogAction;
import org.traccar.helper.SessionHelper;
import org.traccar.model.User;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

/**
 * Invitations and password codes ({@link GameInvitationService}). Operators create, list and revoke them. Whoever
 * holds a code checks and accepts it without being signed in; the code comes in the body, so no access log has it.
 */
@Path("game-invitations")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class GameInvitationResource extends GameApiResource {

    public record InviteRequest(Integer maxUses) {
    }

    public record CheckRequest(String code) {
    }

    /** {@code name} is only for a new account. */
    public record AcceptRequest(String code, String name, String password) {
    }

    @Inject
    private GameInvitationService invitations;

    @Inject
    private LogAction actionLogger;

    @Context
    private HttpServletRequest request;

    @GET
    public JsonNode list() throws Exception {
        checkOperator();
        return json(invitations.list());
    }

    @POST
    public Response create(InviteRequest input) throws Exception {
        checkOperator();
        return noStore(invitations.invite(required(input, "maxUses required").maxUses(), account()));
    }

    @DELETE
    @Path("{id}")
    public Response revoke(@PathParam("id") long id) throws Exception {
        checkOperator();
        invitations.revoke(id);
        return Response.noContent().build();
    }

    @PermitAll
    @POST
    @Path("check")
    public Response check(CheckRequest input) throws Exception {
        return noStore(invitations.check(required(input, "Code required").code()));
    }

    /** Uses a code and signs the person in with an HTTP session, exactly as {@code POST /api/session} does. */
    @PermitAll
    @POST
    @Path("accept")
    public User accept(AcceptRequest input) throws Exception {
        required(input, "Code required");
        var accepted = invitations.accept(input.code(), input.name(), input.password());
        User user = storage.getObject(User.class, new Request(
                new Columns.All(), new Condition.Equals("id", accepted.userId())));
        if (accepted.created()) {
            actionLogger.create(request, user.getId(), user);
        } else {
            actionLogger.edit(request, user.getId(), user);
        }
        SessionHelper.userLogin(actionLogger, request, user, null, accepted.signInsFrom());
        return user;
    }

}
