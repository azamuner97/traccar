package org.traccar.game;

import javax.sql.DataSource;

public class GameAppH2Test extends GameAppTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
