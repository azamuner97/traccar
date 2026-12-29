package org.traccar.game;

import javax.sql.DataSource;

public class GameSentPositionH2Test extends GameSentPositionTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
