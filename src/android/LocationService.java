package com.plugin.widgetfloat;

import android.Manifest;
import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import android.util.Log;

import com.google.android.gms.location.LocationCallback;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.LocationServices;

import com.google.firebase.FirebaseApp;
import com.google.firebase.firestore.CollectionReference;
import com.google.firebase.firestore.DocumentChange;
import com.google.firebase.firestore.EventListener;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.FirebaseFirestoreException;
import com.google.firebase.firestore.ListenerRegistration;
import com.google.firebase.firestore.QuerySnapshot;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;

public class LocationService extends Service {

    private static final String TAG = "LocationService";
    private static final String PREFS_NAME = "widgetfloat_trip_observer";
    private static final String PREF_DRIVER_ID = "driverId";

    // --- Location fields ---
    private final RequestApi requestApi = new RequestApi();
    private String url = null;
    private String data = null;
    public static final String ACTION_PROCESS_UPDATE = "com.plugin.widgetfloat.UPDATE_LOCATION";
    private long interval = 20000;
    private long fastestInterval = 20000;
    private boolean foregroundStarted = false;

    private LocationCallback locationCallback = new LocationCallback() {
        @Override
        public void onLocationResult(LocationResult locationResult) {
            super.onLocationResult(locationResult);
            if (locationResult != null && locationResult.getLastLocation() != null) {
                double latitude = locationResult.getLastLocation().getLatitude();
                double longitude = locationResult.getLastLocation().getLongitude();

                if (url != null) {
                    try {
                        Map<String, String> headers = new HashMap<>();

                        JSONObject objectData = new JSONObject(data);
                        objectData.put("latitude", latitude);
                        objectData.put("longitude", longitude);

                        JSONArray datas = new JSONArray();
                        datas.put(objectData);

                        requestApi.sendPost(getApplicationContext(), url, datas.toString(), headers);

                        Intent intent = new Intent("location_update");
                        intent.putExtra("latitude", latitude);
                        intent.putExtra("longitude", longitude);
                        sendBroadcast(intent);
                    } catch (JSONException e) {
                        e.printStackTrace();
                    }
                }
            }
        }
    };

    // --- Trip observer fields ---
    private ListenerRegistration tripListenerRegistration = null;
    private String observedDriverId = null;

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    // ========================================================================
    // Foreground notification (shared by location + trip observer)
    // ========================================================================

    private void ensureForeground() {
        if (foregroundStarted) return;

        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (nm != null && nm.getNotificationChannel(Constants.CHANNEL_ID_LOCATION) == null) {
                NotificationChannel channel = new NotificationChannel(
                        Constants.CHANNEL_ID_LOCATION,
                        "Location Service",
                        NotificationManager.IMPORTANCE_LOW   // low = no sound, just persistent icon
                );
                channel.setDescription("Notificacao persistente do servico de localizacao");
                nm.createNotificationChannel(channel);
            }
        }

        Intent resultIntent = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (resultIntent == null) resultIntent = new Intent();
        resultIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                getApplicationContext(), 0, resultIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        NotificationCompat.Builder builder = new NotificationCompat.Builder(
                getApplicationContext(), Constants.CHANNEL_ID_LOCATION)
                .setSmallIcon(getApplication().getResources()
                        .getIdentifier("ic_launcher", "drawable", getPackageName()))
                .setContentTitle("Radar de viagem")
                .setContentText("Filtrando viagens para seu perfil")
                .setContentIntent(pendingIntent)
                .setAutoCancel(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true);

        startForeground(Constants.LOCATION_SERVICE_ID, builder.build());
        foregroundStarted = true;
    }

    // ========================================================================
    // Location service (existing functionality)
    // ========================================================================

    private void startLocationService() {
        ensureForeground();

        LocationRequest locationRequest = new LocationRequest();
        locationRequest.setInterval(interval);
        locationRequest.setFastestInterval(fastestInterval);
        locationRequest.setPriority(LocationRequest.PRIORITY_HIGH_ACCURACY);

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED
                && ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }

        LocationServices.getFusedLocationProviderClient(this)
                .requestLocationUpdates(locationRequest, locationCallback, Looper.getMainLooper());
    }

    private void stopLocationService() {
        LocationServices.getFusedLocationProviderClient(this)
                .removeLocationUpdates(locationCallback);

        // Only stop foreground if trip observer is also not running
        if (tripListenerRegistration == null) {
            stopForeground(true);
            foregroundStarted = false;
            stopSelf();
        }
    }

    // ========================================================================
    // Trip observer (Firestore listener that survives swipe-kill)
    // ========================================================================

    private void startTripObserver(String driverId) {
        // Detach existing listener if any
        if (tripListenerRegistration != null) {
            tripListenerRegistration.remove();
            tripListenerRegistration = null;
        }

        observedDriverId = driverId;
        saveDriverIdForRestart(driverId);
        ensureForeground();

        Log.d(TAG, "startTripObserver driverId=" + driverId);

        try {
            FirebaseApp firebaseApp = FirebaseApp.initializeApp(getApplicationContext());
            FirebaseFirestore db;
            if (firebaseApp != null) {
                db = FirebaseFirestore.getInstance(firebaseApp);
            } else {
                db = FirebaseFirestore.getInstance();
            }

            CollectionReference tripsRef = db.collection("trips");

            tripListenerRegistration = tripsRef
                    .whereArrayContains("callingDriver", driverId)
                    .whereEqualTo("driver", null)
                    .limit(1)
                    .addSnapshotListener(new EventListener<QuerySnapshot>() {
                        @Override
                        public void onEvent(@Nullable QuerySnapshot snapshots,
                                            @Nullable FirebaseFirestoreException e) {
                            if (e != null) {
                                Log.w(TAG, "Firestore listener error", e);
                                return;
                            }
                            if (snapshots == null) return;

                            for (DocumentChange dc : snapshots.getDocumentChanges()) {
                                if (dc.getType() == DocumentChange.Type.ADDED
                                        || dc.getType() == DocumentChange.Type.MODIFIED) {

                                    String tripRef = null;
                                    Object ref = dc.getDocument().getData().get("tripReference");
                                    if (ref != null) tripRef = ref.toString();

                                    Log.d(TAG, "Trip detectada: " + tripRef);

                                    showIncomingTripNotification(tripRef);
                                    broadcastTripDetected(tripRef);
                                }
                            }
                        }
                    });
        } catch (Exception e) {
            Log.e(TAG, "Erro ao iniciar trip observer", e);
        }
    }

    private void stopTripObserver() {
        Log.d(TAG, "stopTripObserver");
        clearSavedDriverId();
        observedDriverId = null;

        if (tripListenerRegistration != null) {
            tripListenerRegistration.remove();
            tripListenerRegistration = null;
        }

        // Only stop foreground if location service is also not running
        // (url != null means location is active)
        if (url == null) {
            stopForeground(true);
            foregroundStarted = false;
            stopSelf();
        }
    }

    /**
     * Shows a high-priority notification that brings the app to the foreground.
     * Uses FullScreenIntent so it works even on the lock screen.
     */
    private void showIncomingTripNotification(String tripReference) {
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);

        // Create high-importance trip channel (with sound + vibration)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            if (nm.getNotificationChannel(Constants.CHANNEL_ID_TRIP) == null) {
                NotificationChannel channel = new NotificationChannel(
                        Constants.CHANNEL_ID_TRIP,
                        "Chamadas de viagem",
                        NotificationManager.IMPORTANCE_HIGH
                );
                channel.setDescription("Notificacoes de novas viagens");
                channel.enableVibration(true);
                channel.setVibrationPattern(new long[]{0, 500, 200, 500, 200, 500});

                Uri alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
                if (alarmSound == null) {
                    alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
                }
                channel.setSound(alarmSound, new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
                nm.createNotificationChannel(channel);
            }
        }

        // Build intent that opens the app's main activity
        Intent launchIntent = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (launchIntent == null) {
            launchIntent = new Intent();
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);

        PendingIntent contentIntent = PendingIntent.getActivity(
                getApplicationContext(), 0, launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        // FullScreenIntent — on many devices this will pop the activity directly
        PendingIntent fullScreenIntent = PendingIntent.getActivity(
                getApplicationContext(), 1, launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Uri alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
        if (alarmSound == null) {
            alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        }

        NotificationCompat.Builder builder = new NotificationCompat.Builder(
                getApplicationContext(), Constants.CHANNEL_ID_TRIP)
                .setSmallIcon(getApplication().getResources()
                        .getIdentifier("ic_launcher", "drawable", getPackageName()))
                .setContentTitle("Nova viagem disponivel!")
                .setContentText("Toque para ver os detalhes da corrida")
                .setContentIntent(contentIntent)
                .setFullScreenIntent(fullScreenIntent, true)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setSound(alarmSound)
                .setVibrate(new long[]{0, 500, 200, 500, 200, 500});

        if (nm != null) {
            nm.notify(Constants.TRIP_NOTIFICATION_ID, builder.build());
        }
    }

    /**
     * Broadcasts an intent so the JS layer (if alive) can react to the trip.
     */
    private void broadcastTripDetected(String tripReference) {
        Intent intent = new Intent("trip_detected");
        if (tripReference != null) {
            intent.putExtra("tripReference", tripReference);
        }
        sendBroadcast(intent);
    }

    // ========================================================================
    // SharedPreferences persistence (survives process death)
    // ========================================================================

    private void saveDriverIdForRestart(String driverId) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        prefs.edit().putString(PREF_DRIVER_ID, driverId).apply();
    }

    private void clearSavedDriverId() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        prefs.edit().remove(PREF_DRIVER_ID).apply();
    }

    private String getSavedDriverId() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        return prefs.getString(PREF_DRIVER_ID, null);
    }

    // ========================================================================
    // Service lifecycle
    // ========================================================================

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Restart after process death (null intent) — resume trip observer if saved
        if (intent == null) {
            String savedDriverId = getSavedDriverId();
            if (savedDriverId != null) {
                Log.d(TAG, "onStartCommand null intent — resuming trip observer driverId=" + savedDriverId);
                startTripObserver(savedDriverId);
            }
            return START_STICKY;
        }

        String action = intent.getAction();
        if (action != null) {
            switch (action) {
                case Constants.ACTION_START_LOCATION_SERVICE:
                    url = intent.getExtras().getString("url");
                    data = intent.getExtras().getString("data");
                    interval = intent.getExtras().getLong("interval", 20000);
                    fastestInterval = intent.getExtras().getLong("fastestInterval", 20000);
                    startLocationService();
                    break;

                case Constants.ACTION_STOP_LOCATION_SERVICE:
                    stopLocationService();
                    break;

                case Constants.ACTION_START_TRIP_OBSERVER:
                    String driverId = intent.getStringExtra("driverId");
                    if (driverId != null) {
                        startTripObserver(driverId);
                    }
                    break;

                case Constants.ACTION_STOP_TRIP_OBSERVER:
                    stopTripObserver();
                    break;
            }
        }

        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        Log.d(TAG, "onTaskRemoved — scheduling restart");

        String savedDriverId = getSavedDriverId();
        if (savedDriverId != null) {
            Intent restartIntent = new Intent(getApplicationContext(), LocationService.class);
            restartIntent.setAction(Constants.ACTION_START_TRIP_OBSERVER);
            restartIntent.putExtra("driverId", savedDriverId);

            // On O+ we must use getForegroundService, otherwise the system blocks the start
            PendingIntent restartPending;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                restartPending = PendingIntent.getForegroundService(
                        getApplicationContext(), 1, restartIntent,
                        PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE);
            } else {
                restartPending = PendingIntent.getService(
                        getApplicationContext(), 1, restartIntent,
                        PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE);
            }

            AlarmManager alarmManager =
                    (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (alarmManager != null) {
                // Use WAKEUP so it fires even with screen off, and allowWhileIdle for Doze
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(
                            AlarmManager.ELAPSED_REALTIME_WAKEUP,
                            SystemClock.elapsedRealtime() + 1000,
                            restartPending);
                } else {
                    alarmManager.set(
                            AlarmManager.ELAPSED_REALTIME_WAKEUP,
                            SystemClock.elapsedRealtime() + 1000,
                            restartPending);
                }
                Log.d(TAG, "Restart scheduled via AlarmManager for driverId=" + savedDriverId);
            }
        }

        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        Log.d(TAG, "onDestroy");
        if (tripListenerRegistration != null) {
            tripListenerRegistration.remove();
            tripListenerRegistration = null;
        }
        super.onDestroy();
    }
}
