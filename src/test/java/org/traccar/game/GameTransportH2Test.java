package org.traccar.game;

import javax.sql.DataSource;

public class GameTransportH2Test extends GameTransportTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
