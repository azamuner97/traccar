package org.traccar.game;

import javax.sql.DataSource;

public class GameHunterProximityH2Test extends GameHunterProximityTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
