package app.wasla;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;

/**
 * Base for every Wasla screen. The app is Arabic-only, so screens are laid out right to left
 * even when the phone itself is set to English, as many phones in Egypt are.
 */
public abstract class WaslaActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().getDecorView().setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
    }
}
