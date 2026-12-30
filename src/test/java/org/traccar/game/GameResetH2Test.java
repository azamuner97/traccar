package org.traccar.game;

import javax.sql.DataSource;

public class GameResetH2Test extends GameResetTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
