package com.glyphvisualizer;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "GlyphViz:Activity";

    private Button   btnToggle;
    private TextView tvStatus;
    private View     statusDot;
    private boolean  mIsVisualizing = false;

    private MediaProjectionManager mProjectionManager;

    // Bound service reference — we deliver the token directly via the bound instance
    private AudioCaptureService mService     = null;
    private boolean             mBound       = false;

    private final ServiceConnection mConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            mService = ((AudioCaptureService.LocalBinder) binder).getService();
            mBound   = true;
            Log.d(TAG, "Service bound");
            // If we have a pending token (projection result arrived before bind), deliver it now
            if (mHasPendingToken && mPendingData != null) {
                Log.d("GlyphViz:Activity", "Delivering pending token via onServiceConnected, resultCode=" + mPendingResultCode);
                mService.startCapture(mPendingResultCode, mPendingData);
                mPendingResultCode = 0;
                mPendingData       = null;
                mHasPendingToken   = false;
            }
        }
        @Override
        public void onServiceDisconnected(ComponentName name) {
            mService = null;
            mBound   = false;
        }
    };

    // Hold token here if service isn't bound yet when result arrives
    private int     mPendingResultCode = 0;
    private Intent  mPendingData       = null;
    private boolean mHasPendingToken   = false;

    private final ActivityResultLauncher<Intent> mProjectionLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                    Log.d(TAG, "Projection granted, resultCode=" + result.getResultCode());
                    deliverToken(result.getResultCode(), result.getData());
                } else {
                    Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show();
                    updateUI(false);
                    stopEverything();
                }
            });

    private final ActivityResultLauncher<String> mNotifPermLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(),
                    granted -> requestMediaProjection());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        btnToggle = findViewById(R.id.btnToggle);
        tvStatus  = findViewById(R.id.tvStatus);
        statusDot = findViewById(R.id.statusDot);

        mProjectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);

        updateUI(false);

        btnToggle.setOnClickListener(v -> {
            if (mIsVisualizing) {
                stopEverything();
                updateUI(false);
            } else {
                requestPermissionsAndStart();
            }
        });
    }

    @Override
    protected void onDestroy() {
        if (mBound) {
            unbindService(mConn);
            mBound = false;
        }
        super.onDestroy();
    }

    private void requestPermissionsAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                mNotifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
                return;
            }
        }
        requestMediaProjection();
    }

    private void requestMediaProjection() {
        mProjectionLauncher.launch(mProjectionManager.createScreenCaptureIntent());
    }

    /**
     * Called after projection permission granted.
     * Starts the foreground service first, then binds to it.
     * Once bound, delivers the token directly via the binder interface.
     */
    private void deliverToken(int resultCode, Intent data) {
        // Start the foreground service (no extras needed — token goes via binder)
        Intent serviceIntent = new Intent(this, AudioCaptureService.class);
        ContextCompat.startForegroundService(this, serviceIntent);

        if (mBound && mService != null) {
            // Already bound (e.g. second tap) — deliver immediately
            Log.d("GlyphViz:Activity", "Delivering token immediately, resultCode=" + resultCode);
            mService.startCapture(resultCode, data);
        } else {
            // Stash token — onServiceConnected will deliver it
            mPendingResultCode = resultCode;
            mPendingData       = data;
            mHasPendingToken   = true;
            bindService(serviceIntent, mConn, Context.BIND_AUTO_CREATE);
        }

        updateUI(true);
    }

    private void stopEverything() {
        if (mBound && mService != null) {
            mService.stopCapture();
        }
        if (mBound) {
            unbindService(mConn);
            mBound   = false;
            mService = null;
        }
        stopService(new Intent(this, AudioCaptureService.class));
    }

    private void updateUI(boolean active) {
        mIsVisualizing = active;
        runOnUiThread(() -> {
            btnToggle.setText(active ? "STOP VISUALIZER" : "START VISUALIZER");
            statusDot.setBackgroundResource(active ? R.drawable.dot_active : R.drawable.dot_inactive);
            tvStatus.setText(active ? "Listening to system audio…" : "Tap to start");
        });
    }
}
