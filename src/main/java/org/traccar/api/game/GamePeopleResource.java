package org.traccar.api.game;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.traccar.game.GameInvitationService;
import org.traccar.game.GamePeopleService;
import org.traccar.helper.LogAction;
import org.traccar.model.User;

/**
 * The permanent accounts of those who play, for operators ({@link GamePeopleService}). Traccar's action log records
 * the changes like those of any user. No call needs the controller lease.
 */
@Path("game-people")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class GamePeopleResource extends GameApiResource {

    public record NameRequest(String name) {
    }

    @Inject
    private GamePeopleService people;

    @Inject
    private GameInvitationService invitations;

    @Inject
    private LogAction actionLogger;

    @Context
    private HttpServletRequest request;

    /** Logs the edit of a person. */
    private JsonNode edited(GamePeopleService.Person person) {
        User user = new User();
        user.setId(person.id());
        actionLogger.edit(request, getUserId(), user);
        return json(person);
    }

    @GET
    public JsonNode list() throws Exception {
        checkOperator();
        return json(people.list());
    }

    @PUT
    @Path("{id}")
    public JsonNode rename(@PathParam("id") long id, NameRequest input) throws Exception {
        checkOperator();
        return edited(people.rename(id, required(input, "Name required").name()));
    }

    @DELETE
    @Path("{id}")
    public Response delete(@PathParam("id") long id) throws Exception {
        checkOperator();
        people.delete(id);
        actionLogger.remove(request, getUserId(), User.class, id);
        return Response.noContent().build();
    }

    @POST
    @Path("{id}/block")
    public JsonNode block(@PathParam("id") long id) throws Exception {
        checkOperator();
        return edited(people.block(id));
    }

    @POST
    @Path("{id}/unblock")
    public JsonNode unblock(@PathParam("id") long id) throws Exception {
        checkOperator();
        return edited(people.unblock(id));
    }

    @POST
    @Path("{id}/password-code")
    public Response passwordCode(@PathParam("id") long id) throws Exception {
        checkOperator();
        return noStore(invitations.passwordCode(id, account()));
    }

}
