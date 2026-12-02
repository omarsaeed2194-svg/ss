package app.wasla.core;

/** Network constants shared by both phones. */
public final class Proto {
    private Proto() {
    }

    /** The SIM phone listens here for the main phone. */
    public static final int TCP_PORT = 48765;

    /** The SIM phone answers discovery broadcasts here. */
    public static final int UDP_PORT = 48766;

    public static final String DISCOVER = "WASLA?1";
    public static final String HERE = "WASLA!1";
}
