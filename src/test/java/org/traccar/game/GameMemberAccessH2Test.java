package org.traccar.game;

import javax.sql.DataSource;

public class GameMemberAccessH2Test extends GameMemberAccessTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
