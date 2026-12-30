package org.traccar.api.game;

import org.traccar.game.GameSchemaFixture;

import javax.sql.DataSource;

public class GamePeopleH2Test extends GamePeopleTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
