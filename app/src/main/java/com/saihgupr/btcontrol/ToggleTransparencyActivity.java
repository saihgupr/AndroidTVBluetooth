package com.saihgupr.btcontrol;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import com.saihgupr.btcontrol.sony.SonyController;
import com.saihgupr.btcontrol.sony.SonySession;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Trampoline activity for remotes that can only launch an activity (Button Mapper,
 * tvQuickActions "am start").
 *
 * <p>It finishes inside onCreate and does the Bluetooth toggle on a background thread.
 * Staying on screen for the toggle used to foreground this activity for seconds, which
 * paused the playing app and blanked its video surface (Pluto TV and similar). Finishing
 * at once lets the player keep playing; a broadcast (ACTION_ANC) avoids a screen entirely
 * and is the better path where the mapper supports it.</p>
 */
@SuppressLint("MissingPermission")
public class ToggleTransparencyActivity extends AppCompatActivity {

    private static final String TAG = "ToggleTransparency";
    public static final String ACTION_TOGGLE_TRANSPARENCY = "com.saihgupr.btcontrol.ACTION_TOGGLE_TRANSPARENCY";
    public static final String EXTRA_ADDRESS = "address";
    public static final String EXTRA_NAME = "name";

    private static final long WATCHDOG_MS = 12000;
    private static final long DEBOUNCE_MS = 750;

    // Guards against a double press opening two RFCOMM sockets in a row. Owned by the
    // background toggle once it starts, since this activity is already gone by then.
    private static final AtomicBoolean sInFlight = new AtomicBoolean(false);
    private static long sLastFinishTime = 0;
    private static volatile long sLastRunAt = 0;

    /** True right after this activity muted or unmuted the TV, so the mute watcher stays out. */
    static boolean ranRecently() {
        long at = sLastRunAt;
        return at != 0 && SystemClock.elapsedRealtime() - at < 4000;
    }

    /** For the broadcast path, which restores TV volume the same way. */
    static void markRanRecently() {
        sLastRunAt = SystemClock.elapsedRealtime();
    }

    private BluetoothManagerHelper btHelper;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Remapped remote buttons start this activity after the TV has already handled the
        // mute press. Put the audio back before doing anything slow.
        restoreTvVolume(this);

        if (!acquireGuard()) {
            Log.d(TAG, "Toggle already in flight or debounced");
            finish();
            return;
        }

        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            failWithToast(R.string.status_bt_off, Toast.LENGTH_SHORT);
            return;
        }

        if (!hasConnectPermission()) {
            failWithToast(R.string.noise_control_permission, Toast.LENGTH_LONG);
            return;
        }

        btHelper = new BluetoothManagerHelper(getApplicationContext());

        Intent intent = getIntent();
        String targetAddress = (intent != null) ? intent.getStringExtra(EXTRA_ADDRESS) : null;
        String targetName = (intent != null) ? intent.getStringExtra(EXTRA_NAME) : null;

        BluetoothDevice targetDevice = resolveTargetDevice(adapter, targetAddress, targetName);
        if (targetDevice == null) {
            failWithToast(R.string.noise_control_no_device, Toast.LENGTH_LONG);
            return;
        }

        // The A2DP proxy often reports "not connected" for a moment even when the headset is
        // right there, so go straight for the RFCOMM link instead of waiting on it.
        toggleInBackground(targetDevice);
        finish();
    }

    private void failWithToast(int messageRes, int length) {
        Toast.makeText(this, messageRes, length).show();
        releaseGuard();
        finish();
    }

    private static boolean acquireGuard() {
        if (!sInFlight.compareAndSet(false, true)) {
            return false;
        }
        if (SystemClock.elapsedRealtime() - sLastFinishTime < DEBOUNCE_MS) {
            sInFlight.set(false);
            return false;
        }
        return true;
    }

    private static void releaseGuard() {
        sLastFinishTime = SystemClock.elapsedRealtime();
        sInFlight.set(false);
    }

    private boolean hasConnectPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private BluetoothDevice resolveTargetDevice(BluetoothAdapter adapter, String explicitAddress, String explicitName) {
        try {
            Set<BluetoothDevice> bondedDevices = adapter.getBondedDevices();
            if (bondedDevices == null || bondedDevices.isEmpty()) {
                return null;
            }

            // 1. Explicit Address from Intent
            if (explicitAddress != null && BluetoothAdapter.checkBluetoothAddress(explicitAddress)) {
                for (BluetoothDevice device : bondedDevices) {
                    if (device.getAddress().equalsIgnoreCase(explicitAddress)) {
                        return device;
                    }
                }
            }

            // 2. Explicit Name from Intent
            if (explicitName != null) {
                for (BluetoothDevice device : bondedDevices) {
                    if (device.getName() != null && device.getName().equalsIgnoreCase(explicitName)) {
                        return device;
                    }
                }
            }

            // 3. User's configured Default Device
            String defaultAddress = DevicePrefs.getDefaultDeviceAddress(this);
            if (defaultAddress != null) {
                for (BluetoothDevice device : bondedDevices) {
                    if (device.getAddress().equalsIgnoreCase(defaultAddress)) {
                        return device;
                    }
                }
            }

            // 4. Most recently used device
            BluetoothDevice mostRecent = null;
            long latestTime = -1;
            for (BluetoothDevice device : bondedDevices) {
                long lastUsed = DevicePrefs.getLastUsed(this, device.getAddress());
                if (lastUsed > latestTime) {
                    latestTime = lastUsed;
                    mostRecent = device;
                }
            }
            if (mostRecent != null && latestTime > 0 && SonyController.looksLikeSony(mostRecent)) {
                return mostRecent;
            }

            // 5. A bonded Sony headset: prefer one that is already connected, then the
            //    classic name (not the "LE_..." BLE twin, which has no control service).
            for (BluetoothDevice device : bondedDevices) {
                try {
                    if (SonyController.looksLikeSony(device)
                            && btHelper.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED) {
                        return device;
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Sony check failed for " + device.getAddress(), e);
                }
            }
            for (BluetoothDevice device : bondedDevices) {
                try {
                    String name = device.getName();
                    if (SonyController.looksLikeSony(device) && name != null) {
                        String upper = name.toUpperCase(Locale.US);
                        if (upper.startsWith("WH-") || upper.startsWith("WF-") || upper.startsWith("MDR-")) {
                            return device;
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Sony check failed for " + device.getAddress(), e);
                }
            }
            for (BluetoothDevice device : bondedDevices) {
                try {
                    if (SonyController.looksLikeSony(device)) {
                        return device;
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Sony check failed for " + device.getAddress(), e);
                }
            }

            return null;
        } catch (SecurityException e) {
            Log.e(TAG, "SecurityException while resolving target device", e);
            return null;
        }
    }

    private void toggleInBackground(BluetoothDevice device) {
        final Context appContext = getApplicationContext();
        final int ambientLevel = DevicePrefs.getAmbientLevel(this);
        final Handler main = new Handler(Looper.getMainLooper());
        final AtomicBoolean completed = new AtomicBoolean(false);

        // The Sony session has its own connect/read timeouts, so this only frees the
        // guard and tells the user if something still hangs past the old watchdog.
        final Runnable watchdog = () -> {
            if (!completed.compareAndSet(false, true)) {
                return;
            }
            Log.w(TAG, "toggle timed out");
            Toast.makeText(appContext, R.string.noise_control_timeout, Toast.LENGTH_SHORT).show();
            restoreTvVolume(appContext);
            releaseGuard();
        };
        main.postDelayed(watchdog, WATCHDOG_MS);

        new Thread(() -> {
            SonySession.Result result = null;
            try {
                result = SonyController.toggle(device, ambientLevel);
            } catch (Exception e) {
                Log.e(TAG, "Sony toggle failed", e);
            }
            final SonySession.Result finalResult = result;
            main.post(() -> {
                main.removeCallbacks(watchdog);
                if (!completed.compareAndSet(false, true)) {
                    return;
                }
                if (finalResult != null && finalResult.ok) {
                    SonySession.Mode mode = finalResult.mode != null ? finalResult.mode : SonySession.Mode.UNKNOWN;
                    DevicePrefs.setLastAncMode(appContext, mode.name());
                    Toast.makeText(appContext, getModeToast(mode), Toast.LENGTH_SHORT).show();
                } else {
                    String error = (finalResult != null && finalResult.error != null)
                            ? finalResult.error
                            : appContext.getString(R.string.noise_control_failed);
                    Toast.makeText(appContext, error, Toast.LENGTH_LONG).show();
                }
                restoreTvVolume(appContext);
                releaseGuard();
            });
        }, "toggle-transparency").start();
    }

    private static int getModeToast(SonySession.Mode mode) {
        if (mode == SonySession.Mode.NC) return R.string.noise_control_toast_nc;
        if (mode == SonySession.Mode.AMBIENT) return R.string.noise_control_toast_ambient;
        if (mode == SonySession.Mode.OFF) return R.string.noise_control_toast_off;
        return R.string.noise_control_toast_updated;
    }

    /**
     * Android TV handles the remote mute key below the app layer, so no app can stop that
     * mute. Undoing it as soon as we run is the closest we can get.
     */
    static void restoreTvVolume(Context context) {
        markRanRecently();
        try {
            AudioManager audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (audioManager != null && audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_UNMUTE, 0);
            }
        } catch (Exception e) {
            Log.w(TAG, "could not restore TV volume", e);
        }
    }
}
