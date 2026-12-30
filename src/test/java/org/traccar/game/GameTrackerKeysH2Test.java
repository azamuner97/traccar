package org.traccar.game;

import javax.sql.DataSource;

public class GameTrackerKeysH2Test extends GameTrackerKeysTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
