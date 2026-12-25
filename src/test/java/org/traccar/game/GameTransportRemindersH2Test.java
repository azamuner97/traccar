package org.traccar.game;

import javax.sql.DataSource;

public class GameTransportRemindersH2Test extends GameTransportRemindersTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
