package org.traccar.game;

import javax.sql.DataSource;

public class GameTransportPenaltiesH2Test extends GameTransportPenaltiesTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
