package org.traccar.notificators;

import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.ws.rs.client.AsyncInvoker;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.client.InvocationCallback;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.config.Config;
import org.traccar.game.GamePushPhones;
import org.traccar.model.User;
import org.traccar.notification.NotificationMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Which phones a push reaches: leaving one out never unregisters it, and a dead token is removed alone. */
public class NotificatorTraccarTest {

    private static final NotificationMessage MESSAGE = new NotificationMessage("Subject", "Text", "Text", true);

    private final GamePushPhones phones = mock(GamePushPhones.class);
    private final List<List<String>> posted = new ArrayList<>();
    private final Set<String> dead = new java.util.HashSet<>();
    private final Client client = mock(Client.class);
    private final NotificatorTraccar notificator = new NotificatorTraccar(new Config(), null, client, phones);
    /** Happens while the message is on its way. */
    private Callable<Void> meanwhile = () -> null;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        var async = mock(AsyncInvoker.class);
        when(async.post(any(Entity.class), any(InvocationCallback.class))).thenAnswer(call -> {
            List<String> tokens = tokens(call.<Entity<?>>getArgument(0).getEntity());
            posted.add(tokens);
            meanwhile.call();
            var responses = Json.createArrayBuilder();
            for (String token : tokens) {
                responses.add(dead.contains(token)
                        ? Json.createObjectBuilder().add("success", false).add("error", Json.createObjectBuilder()
                                .add("code", "messaging/registration-token-not-registered").add("message", "gone"))
                        : Json.createObjectBuilder().add("success", true));
            }
            var response = mock(Response.class);
            when(response.readEntity(JsonObject.class)).thenReturn(
                    Json.createObjectBuilder().add("responses", responses).build());
            call.<InvocationCallback<Response>>getArgument(1).completed(response);
            return null;
        });
        var builder = mock(Invocation.Builder.class);
        when(builder.header(anyString(), any())).thenReturn(builder);
        when(builder.async()).thenReturn(async);
        var target = mock(WebTarget.class);
        when(target.request()).thenReturn(builder);
        when(client.target(anyString())).thenReturn(target);
    }

    private static List<String> tokens(Object message) throws Exception {
        var field = NotificatorTraccar.Message.class.getDeclaredField("tokens");
        field.setAccessible(true);
        return List.of((String[]) field.get(message));
    }

    private static User user(String tokens) {
        var user = new User();
        user.setId(7);
        if (tokens != null) {
            user.set("notificationTokens", tokens);
        }
        return user;
    }

    @Test
    void leavesOutOnlyThePhonesThatShowTheAlert() throws Exception {
        User user = user("one,two,three");
        assertEquals(1, notificator.sendExcept(user, MESSAGE, Set.of("two", "unknown")).get());
        assertEquals(List.of(List.of("one", "three")), posted);
        verifyNoInteractions(phones);
    }

    @Test
    void sendsNothingWhenEveryPhoneShowsTheAlertOrNoneIsRegistered() throws Exception {
        assertEquals(1, notificator.sendExcept(user("one"), MESSAGE, Set.of("one")).get());
        assertEquals(0, notificator.sendExcept(user(null), MESSAGE, Set.of("one")).get());
        assertTrue(posted.isEmpty());
    }

    @Test
    void removesADeadTokenButKeepsTheOneLeftOut() throws Exception {
        dead.add("three");
        User user = user("one,two,three");
        assertEquals(1, notificator.sendExcept(user, MESSAGE, Set.of("one")).get());
        verify(phones).remove(7, List.of("three"));
    }

    @Test
    void whatChangesWhileAPushIsOnItsWayStays() throws Exception {
        dead.add("old");
        var account = new PushAccount(Map.of("notificationTokens", "old,other", "speedUnit", "kmh"));
        meanwhile = () -> {
            account.change(Map.of("notificationTokens", "old,other", "speedUnit", "mph"));
            account.register("new");
            return null;
        };
        var changing = new NotificatorTraccar(new Config(), null, client, account.phones);
        assertEquals(0, changing.sendExcept(account.load(), MESSAGE, Set.of()).get());
        assertEquals(Map.of("notificationTokens", "other,new", "speedUnit", "mph"), account.stored());
    }

    @Test
    void anOrdinaryPushReachesEveryPhone() throws Exception {
        notificator.sendAsync(user("one,two"), MESSAGE, null, null).get();
        assertEquals(List.of(List.of("one", "two")), posted);
    }

}
