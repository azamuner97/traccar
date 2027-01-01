package org.traccar.notificators;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.core.ApiFutures;
import com.google.firebase.messaging.BatchResponse;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.MulticastMessage;
import com.google.firebase.messaging.SendResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.game.GamePushPhones;
import org.traccar.model.Event;
import org.traccar.model.User;
import org.traccar.notification.NotificationMessage;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** What Firebase gets and what its answers mean, with a faked messaging client. */
public class NotificatorFirebaseTest {

    private static final NotificationMessage MESSAGE = new NotificationMessage("Subject", "Text", "Text", true);

    private final GamePushPhones phones = mock(GamePushPhones.class);
    private final FirebaseMessaging messaging = mock(FirebaseMessaging.class);
    private final Config config = new Config();
    /** The messages of each call, one for each phone, as they go to Firebase. */
    private final List<List<JsonNode>> calls = new ArrayList<>();
    private final Map<String, FirebaseMessagingException> errors = new HashMap<>();
    /** Happens while the message is on its way. */
    private Callable<Void> meanwhile = () -> null;

    @BeforeEach
    void setup() {
        when(messaging.sendEachForMulticastAsync(any())).thenAnswer(call -> {
            List<JsonNode> messages = messages(call.getArgument(0));
            calls.add(messages);
            meanwhile.call();
            List<SendResponse> responses = new ArrayList<>();
            for (JsonNode message : messages) {
                responses.add(response(errors.get(message.get("token").asText())));
            }
            BatchResponse batch = mock(BatchResponse.class);
            when(batch.getResponses()).thenReturn(responses);
            return ApiFutures.immediateFuture(batch);
        });
    }

    private NotificatorFirebase notificator() {
        return notificator(phones);
    }

    private NotificatorFirebase notificator(GamePushPhones phones) {
        return new NotificatorFirebase(config, null, phones, new ObjectMapper(), messaging);
    }

    private static List<JsonNode> messages(MulticastMessage multicast) throws Exception {
        var method = MulticastMessage.class.getDeclaredMethod("getMessageList");
        method.setAccessible(true);
        List<JsonNode> messages = new ArrayList<>();
        for (Object message : (List<?>) method.invoke(multicast)) {
            messages.add(new ObjectMapper().readTree(GsonFactory.getDefaultInstance().toString(message)));
        }
        return messages;
    }

    private static SendResponse response(FirebaseMessagingException error) {
        SendResponse response = mock(SendResponse.class);
        when(response.isSuccessful()).thenReturn(error == null);
        when(response.getException()).thenReturn(error);
        return response;
    }

    private FirebaseMessagingException error(String token, MessagingErrorCode code) {
        var error = mock(FirebaseMessagingException.class);
        when(error.getMessagingErrorCode()).thenReturn(code);
        when(error.getStackTrace()).thenReturn(new StackTraceElement[0]);
        errors.put(token, error);
        return error;
    }

    private List<List<String>> tokens() {
        return calls.stream()
                .map(call -> call.stream().map(message -> message.get("token").asText()).toList()).toList();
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
    void leavesOutOnlyTheExcludedPhones() throws Exception {
        User user = user("one, two,three");
        assertEquals(1, notificator().sendExcept(user, MESSAGE, Set.of("two", "unknown")).get());
        assertEquals(List.of(List.of("one", "three")), tokens());
        verifyNoInteractions(phones);
        JsonNode message = calls.getFirst().getFirst();
        assertEquals("Subject", message.at("/notification/title").asText());
        assertEquals("Text", message.at("/notification/body").asText());
        assertEquals("high", message.at("/android/priority").asText());
        assertEquals("default", message.at("/android/notification/sound").asText());
        assertEquals("10", message.at("/apns/headers/apns-priority").asText());
        assertEquals("default", message.at("/apns/payload/aps/sound").asText());
    }

    @Test
    void anIPhoneCanTellARepeatedDeliveryFromAnotherMessage() throws Exception {
        notificator().sendExcept(user("one"), MESSAGE, Set.of()).get();
        notificator().sendExcept(user("one"), MESSAGE, Set.of()).get();
        var ids = calls.stream()
                .map(call -> call.getFirst().at("/apns/headers/apns-collapse-id").asText()).distinct().toList();
        assertEquals(2, ids.size());
        // The most that Apple takes.
        assertTrue(ids.stream().allMatch(id -> !id.isEmpty() && id.length() <= 64));
    }

    @Test
    void sendsNothingWhenEveryPhoneIsExcludedOrNoneIsRegistered() throws Exception {
        assertEquals(1, notificator().sendExcept(user("one"), MESSAGE, Set.of("one")).get());
        assertEquals(0, notificator().sendExcept(user(null), MESSAGE, Set.of("one")).get());
        assertTrue(calls.isEmpty());
    }

    @Test
    void removesDeadTokensButKeepsTheOneLeftOut() throws Exception {
        error("three", MessagingErrorCode.UNREGISTERED);
        error("four", MessagingErrorCode.INVALID_ARGUMENT);
        User user = user("one,two,three,four");
        assertEquals(1, notificator().sendExcept(user, MESSAGE, Set.of("one")).get());
        verify(phones).remove(7, List.of("three", "four"));
    }

    @Test
    void whatChangesWhileAPushIsOnItsWayStays() throws Exception {
        error("old", MessagingErrorCode.UNREGISTERED);
        var account = new PushAccount(Map.of("notificationTokens", "old,other", "speedUnit", "kmh"));
        meanwhile = () -> {
            account.change(Map.of("notificationTokens", "old,other", "speedUnit", "mph"));
            account.register("new");
            return null;
        };
        assertEquals(0, notificator(account.phones).sendExcept(account.load(), MESSAGE, Set.of()).get());
        assertEquals(Map.of("notificationTokens", "other,new", "speedUnit", "mph"), account.stored());
    }

    @Test
    void failsWhenAnErrorKeptTheMessageFromEveryPhone() throws Exception {
        var unavailable = error("one", MessagingErrorCode.UNAVAILABLE);
        error("two", MessagingErrorCode.UNREGISTERED);
        User user = user("one,two");
        var failure = assertThrows(ExecutionException.class,
                () -> notificator().sendExcept(user, MESSAGE, Set.of()).get());
        assertSame(unavailable, failure.getCause());
        // The phone Firebase could not reach stays registered, the dead one does not.
        verify(phones).remove(7, List.of("two"));

        // Another phone got the message; and an ordinary notification only logs the error, as before.
        assertEquals(0, notificator().sendExcept(user("one,three"), MESSAGE, Set.of()).get());
        notificator().sendAsync(user("one"), MESSAGE, null, null).get();
    }

    @Test
    void failsWhenTheWholeCallFails() {
        var error = new IllegalStateException("No connection");
        doReturn(ApiFutures.immediateFailedFuture(error)).when(messaging).sendEachForMulticastAsync(any());
        User user = user("one");
        var failure = assertThrows(ExecutionException.class,
                () -> notificator().sendExcept(user, MESSAGE, Set.of()).get());
        assertSame(error, failure.getCause());
        verifyNoInteractions(phones);
    }

    @Test
    void sendsToMoreThan500PhonesInSeveralCalls() throws Exception {
        List<String> all = IntStream.range(0, 1002).mapToObj(i -> "token" + i).toList();
        error("token1", MessagingErrorCode.UNREGISTERED);
        error("token1001", MessagingErrorCode.UNREGISTERED);
        User user = user(String.join(",", all));
        assertEquals(1, notificator().sendExcept(user, MESSAGE, Set.of("token0")).get());
        assertEquals(List.of(500, 500, 1), calls.stream().map(List::size).toList());
        assertEquals(all.subList(1, 1002), tokens().stream().flatMap(List::stream).toList());
        verify(phones).remove(7, List.of("token1", "token1001"));
    }

    @Test
    void dataModeSendsTheTextOfAMessageWithoutAnEvent() throws Exception {
        config.setString(Keys.NOTIFICATOR_FIREBASE_MODE, "data");
        notificator().sendExcept(user("one"), MESSAGE, Set.of()).get();
        notificator().sendAsync(user("one"), MESSAGE, new Event("test", 0), null).get();
        assertEquals("Text", calls.get(0).getFirst().at("/notification/body").asText());
        assertTrue(calls.get(1).getFirst().path("notification").isMissingNode());
        assertTrue(calls.get(1).getFirst().at("/data").has("event"));
    }

}
