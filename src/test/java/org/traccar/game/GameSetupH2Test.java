package org.traccar.game;

import javax.sql.DataSource;

public class GameSetupH2Test extends GameSetupTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
