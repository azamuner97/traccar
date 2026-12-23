package org.traccar.game;

import javax.sql.DataSource;

public class GameChangeEventsH2Test extends GameChangeEventsTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
