package org.traccar.api.game;

import org.traccar.game.GameSchemaFixture;

import javax.sql.DataSource;

public class GameMirrorDevicesH2Test extends GameMirrorDevicesTest {

    @Override
    protected DataSource database() throws Exception {
        return GameSchemaFixture.model2();
    }

}
