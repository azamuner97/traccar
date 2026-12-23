package org.traccar.game;

import javax.sql.DataSource;

public class GameSessionLogH2Test extends GameSessionLogTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
