package org.traccar.game;

import javax.sql.DataSource;

public class GamePlayingFieldsH2Test extends GamePlayingFieldsTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
