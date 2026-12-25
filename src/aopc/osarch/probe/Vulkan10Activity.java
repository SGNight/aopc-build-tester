// SPDX-License-Identifier: MIT
/*
 * The Vulkan 1.0 question, in a process of its own.
 *
 * A Vulkan 1.0 instance may not ask for a 1.1 command: the driver refuses
 * it, and the loader has to answer with the 1.0 data.  Before the loader
 * was fixed the loader called a pointer it had never filled in, and the
 * process died with SIGSEGV at address 0 -- so the question is asked here,
 * in a process of its own, where it can take that process down and leave
 * the report alone.
 *
 * The answer is in the log (adb logcat -d -s AOPC-OSARCH:I) and on the
 * screen, which is the whole point of the separate process: a crash here
 * is a measurement, and the report is still there afterwards.
 */
package aopc.osarch.probe;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.widget.TextView;

public class Vulkan10Activity extends Activity {
    private static final String TAG = "AOPC-OSARCH";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        String answer;
        try {
            System.loadLibrary("aopcprobe");
            answer = ProbeActivity.nativeVulkan10();
        } catch (Throwable t) {
            answer = "the call did not come back: " + t;
        }
        Log.i(TAG, "vulkan 1.0: " + answer);

        TextView text = new TextView(this);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(18);
        text.setGravity(Gravity.TOP);
        text.setPadding(24, 24, 24, 24);
        text.setTextColor(0xFFE6E6E6);
        text.setText("The Vulkan 1.0 question\n\n" + answer
                + "\n\n(a 1.0 instance may not ask for a 1.1 command: the driver"
                + " refuses it and the loader answers with the 1.0 data.  Before"
                + " the loader was fixed, this call killed the process.)");
        setContentView(text);
        getWindow().getDecorView().setBackgroundColor(0xFF101014);
    }
}
