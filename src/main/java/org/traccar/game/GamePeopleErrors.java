package org.traccar.game;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.List;

/** What the server refuses about people and invitations: a code for the client and a text for the reader. */
final class GamePeopleErrors {

    /** {@code sessions} are the names of the sessions in the way, only with the code {@code inSessions}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Refusal(String code, String message, String messageDe, List<String> sessions) {
    }

    private GamePeopleErrors() {
    }

    private static WebApplicationException refusal(int status, String code, GameText text, List<String> sessions) {
        return new WebApplicationException(text.english(), Response.status(status).type(MediaType.APPLICATION_JSON)
                .entity(new Refusal(code, text.english(), text.german(), sessions)).build());
    }

    // Codes -------------------------------------------------------------------------------------------------

    /** Unknown, revoked, or for somebody who may not sign in: which of them is nobody's business. */
    static WebApplicationException invalid() {
        return refusal(404, "invalid", new GameText("This code is not valid. Ask the operator for a new one.",
                "Dieser Code gilt nicht. Frag die Spielleitung nach einem neuen."), null);
    }

    static WebApplicationException expired() {
        return refusal(409, "expired", new GameText("This code has expired. Ask the operator for a new one.",
                "Dieser Code ist abgelaufen. Frag die Spielleitung nach einem neuen."), null);
    }

    static WebApplicationException used() {
        return refusal(409, "used", new GameText("This code has been used up. Ask the operator for a new one.",
                "Dieser Code ist aufgebraucht. Frag die Spielleitung nach einem neuen."), null);
    }

    // Names and passwords -----------------------------------------------------------------------------------

    static WebApplicationException nameTaken() {
        return refusal(409, "nameTaken", new GameText("This name is already taken.", "Diesen Namen gibt es schon."),
                null);
    }

    static WebApplicationException nameInvalid() {
        return refusal(400, "nameInvalid", new GameText("A name has 1 to " + GamePeopleService.NAME_LENGTH
                + " characters, no invisible ones and no two spaces in a row.",
                "Ein Name hat 1 bis " + GamePeopleService.NAME_LENGTH
                + " Zeichen, keine unsichtbaren und keine zwei Leerzeichen hintereinander."), null);
    }

    static WebApplicationException passwordInvalid() {
        return refusal(400, "passwordInvalid", new GameText("The password needs at least "
                + GameInvitationService.PASSWORD_LENGTH + " characters.", "Das Passwort braucht mindestens "
                + GameInvitationService.PASSWORD_LENGTH + " Zeichen."), null);
    }

    // Operators ---------------------------------------------------------------------------------------------

    static WebApplicationException inSessions(List<String> sessions) {
        String names = String.join(", ", sessions);
        return refusal(409, "inSessions", new GameText("This person takes part in " + names
                + ". Take the person out first, or block them instead.", "Diese Person macht mit bei " + names
                + ". Nimm sie zuerst heraus oder sperre sie stattdessen."), sessions);
    }

    static WebApplicationException blocked() {
        return refusal(409, "blocked", new GameText("This person is blocked. Unblock them first.",
                "Diese Person ist gesperrt. Entsperre sie zuerst."), null);
    }

    static WebApplicationException registrationOpen() {
        return refusal(409, "registrationOpen", new GameText("Anybody can create an account on this server. Turn off"
                + " Registration in Traccar's server settings before you invite people.",
                "Auf diesem Server kann sich jeder selbst ein Konto anlegen. Schalte in den Servereinstellungen von"
                + " Traccar die Registrierung aus, bevor du Leute einlädst."), null);
    }

}
