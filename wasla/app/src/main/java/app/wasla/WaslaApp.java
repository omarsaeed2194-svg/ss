package app.wasla;

import android.app.Application;

public class WaslaApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Notifs.createChannels(this);
    }
}
