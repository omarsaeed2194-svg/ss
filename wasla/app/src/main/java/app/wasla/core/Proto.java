package app.wasla.core;

import java.util.UUID;

/** Network constants shared by both phones. */
public final class Proto {
    private Proto() {
    }

    /** The SIM phone listens here for the main phone. */
    public static final int TCP_PORT = 48765;

    /** The SIM phone answers discovery broadcasts here. */
    public static final int UDP_PORT = 48766;

    /** Bluetooth service the SIM phone offers; the main phone looks for it on paired phones. */
    public static final UUID BT_UUID = UUID.fromString("7a3f2c1e-5b8d-4e6a-9c0f-1d2e3f4a5b6c");
    public static final String BT_NAME = "Wasla";

    public static final String DISCOVER = "WASLA?1";
    public static final String HERE = "WASLA!1";
}
