package org.traccar.notificators;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.traccar.game.GameApp;
import org.traccar.game.GamePushPhones;
import org.traccar.game.GameSchemaFixture;
import org.traccar.game.GameTransactions;
import org.traccar.model.User;
import org.traccar.session.ConnectionManager;
import org.traccar.session.cache.CacheManager;

import javax.sql.DataSource;
import java.util.Map;

import static org.mockito.Mockito.mock;

/** An account in a database, which changes while a push to its phones is on its way. */
final class PushAccount {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long ID = 7;

    private final DataSource source = GameSchemaFixture.model2();
    final GamePushPhones phones = new GamePushPhones(
            new GameTransactions(source), mock(CacheManager.class), mock(ConnectionManager.class));

    PushAccount(Map<String, Object> attributes) throws Exception {
        update("INSERT INTO tc_users (attributes, name, email, id) VALUES (?, 'Anna', 'anna@example.com', ?)",
                attributes);
    }

    private void update(String sql, Map<String, Object> attributes) throws Exception {
        try (var connection = source.getConnection(); var statement = connection.prepareStatement(sql)) {
            statement.setString(1, MAPPER.writeValueAsString(attributes));
            statement.setLong(2, ID);
            statement.executeUpdate();
        }
    }

    /** As the page does, which writes the whole user. */
    void change(Map<String, Object> attributes) throws Exception {
        update("UPDATE tc_users SET attributes = ? WHERE id = ?", attributes);
    }

    /** As the app does without a page. */
    void register(String token) throws Exception {
        phones.register(ID, new GameApp.Push(token, "de"));
    }

    /** The user as somebody loads it now. */
    User load() throws Exception {
        User user = new User();
        user.setId(ID);
        stored().forEach(user.getAttributes()::put);
        return user;
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> stored() throws Exception {
        try (var connection = source.getConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT attributes FROM tc_users WHERE id = " + ID)) {
            rows.next();
            return MAPPER.readValue(rows.getString(1), Map.class);
        }
    }

}
