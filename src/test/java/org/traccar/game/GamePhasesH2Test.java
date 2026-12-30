package org.traccar.game;

import javax.sql.DataSource;

public class GamePhasesH2Test extends GamePhasesTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
