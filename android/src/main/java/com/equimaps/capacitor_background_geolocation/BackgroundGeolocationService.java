package com.equimaps.capacitor_background_geolocation;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.location.Location;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import com.getcapacitor.Logger;
import com.google.android.gms.location.CurrentLocationRequest;
import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationAvailability;
import com.google.android.gms.location.LocationCallback;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.Priority;

import java.util.LinkedHashSet;

import androidx.localbroadcastmanager.content.LocalBroadcastManager;

// A bound and started service that is promoted to a foreground service
// (showing a persistent notification) when the first background watcher is
// added, and demoted when the last background watcher is removed.
public class BackgroundGeolocationService extends Service {
    static final String ACTION_BROADCAST = (
            BackgroundGeolocationService.class.getPackage().getName() + ".broadcast"
    );
    private final IBinder binder = new LocalBinder();

    // Must be unique for this application.
    private static final int NOTIFICATION_ID = 28351;

    // The minimum time between location checks prompted by the motion sensor.
    private static final long MOTION_CHECK_INTERVAL = 60000;

    // The maximum duration of a location check.
    private static final long CHECK_DURATION = 20000;

    // The bounds of the time between location checks on devices without a motion
    // sensor. The checks must not overlap, or GPS would always be in use.
    private static final long MIN_CHECK_INTERVAL = 60000;
    private static final long MAX_CHECK_INTERVAL = 24 * 60 * 60 * 1000;

    // Watchers are only accessed from the main thread.
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // How a watcher should obtain its locations.
    static class WatcherConfig {
        float distanceFilter = 0;
        // Increases the distance filter with speed. Zero disables it.
        float elasticityMultiplier = 0;
        // Fixes less accurate than this are not reported. Zero means no limit.
        float accuracyFilter = 0;
        int priority = Priority.PRIORITY_HIGH_ACCURACY;
        long interval = 1000;
        // Zero disables the detection of stationary devices.
        long stationaryTimeout = 0;
        float stationaryRadius = 100;
        long stationaryInterval = 120000;
    }

    private class Watcher {
        public final String id;
        public final Notification backgroundNotification;
        private final WatcherConfig config;
        private final FusedLocationProviderClient client =
                LocationServices.getFusedLocationProviderClient(
                        BackgroundGeolocationService.this
                );
        // Null unless the detection of stationary devices is enabled.
        private final StationaryDetector detector;
        private boolean started = false;
        // The last accurate fix that was within the detector's circle.
        private Location lastNearby;
        private Location lastReported;

        private final LocationCallback locationCallback = new LocationCallback() {
            @Override
            public void onLocationResult(LocationResult locationResult) {
                onLocation(locationResult.getLastLocation());
            }
            @Override
            public void onLocationAvailability(LocationAvailability availability) {
                if (!availability.isLocationAvailable()) {
                    Logger.debug("Location not available");
                }
            }
        };

        // An alarm is used, rather than a Handler, because it keeps time while
        // the device sleeps.
        private final AlarmManager alarmManager = (AlarmManager) getSystemService(
                Context.ALARM_SERVICE
        );
        private boolean tickScheduled = false;
        private final AlarmManager.OnAlarmListener tick = this::onTick;

        // Wakes the device when it is carried away. It is a low power sensor
        // that needs no permission, but not every device has one.
        private final SensorManager sensorManager = (SensorManager) getSystemService(
                Context.SENSOR_SERVICE
        );
        private final Sensor motionSensor = sensorManager.getDefaultSensor(
                Sensor.TYPE_SIGNIFICANT_MOTION
        );
        private long lastMotionCheck = -MOTION_CHECK_INTERVAL;
        private final TriggerEventListener motionListener = new TriggerEventListener() {
            @Override
            public void onTrigger(TriggerEvent event) {
                mainHandler.post(Watcher.this::onMotion);
            }
        };

        Watcher(String id, Notification backgroundNotification, WatcherConfig config) {
            this.id = id;
            this.backgroundNotification = backgroundNotification;
            this.config = config;
            detector = (
                    config.stationaryTimeout > 0
                    ? new StationaryDetector(
                            config.stationaryRadius,
                            config.stationaryTimeout
                    )
                    : null
            );
        }

        private boolean isSavingPower() {
            return started && detector != null && detector.isStationary();
        }

        // Whether the distance filter is applied by 'onLocation', rather than by
        // the location provider. The provider would measure the distance from
        // fixes that were not reported, and hide movement from the detector.
        private boolean filtersDistance() {
            return (
                    detector != null
                    || config.elasticityMultiplier > 0
                    || config.accuracyFilter > 0
            );
        }

        private LocationRequest createRequest() {
            if (detector != null && detector.isStationary()) {
                // GPS is not used at these priorities. Fixes obtained by other
                // apps are free, so accept them more often.
                long interval = Math.max(config.interval, config.stationaryInterval);
                return new LocationRequest.Builder(
                        config.priority == Priority.PRIORITY_LOW_POWER
                        ? Priority.PRIORITY_LOW_POWER
                        : Priority.PRIORITY_BALANCED_POWER_ACCURACY,
                        interval
                ).setMinUpdateIntervalMillis(Math.min(10000, interval)).build();
            }
            return new LocationRequest.Builder(
                    config.priority,
                    // There must be time for several fixes before the timeout,
                    // otherwise a moving device would seem to be stationary.
                    detector == null
                    ? config.interval
                    : Math.min(config.interval, config.stationaryTimeout / 3)
            )
                    .setWaitForAccurateLocation(false)
                    .setMinUpdateDistanceMeters(
                            filtersDistance() ? 0 : config.distanceFilter
                    )
                    .build();
        }

        void start() {
            started = true;
            // According to Android Studio, this method can throw a Security Exception if
            // permissions are not yet granted. Rather than check the permissions, which is fiddly,
            // we simply ignore the exception.
            try {
                client.requestLocationUpdates(
                        createRequest(),
                        locationCallback,
                        Looper.getMainLooper()
                );
            } catch (SecurityException ignore) {}
            scheduleTick();
            armMotionSensor();
        }

        void stop() {
            started = false;
            client.removeLocationUpdates(locationCallback);
            alarmManager.cancel(tick);
            tickScheduled = false;
            if (motionSensor != null) {
                sensorManager.cancelTriggerSensor(motionListener, motionSensor);
            }
        }

        private void scheduleTick() {
            if (detector == null || tickScheduled) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            long delay;
            if (!detector.isStationary()) {
                delay = Math.max(1000, detector.remaining(now));
            } else if (motionSensor == null) {
                delay = Math.min(
                        MAX_CHECK_INTERVAL,
                        Math.max(MIN_CHECK_INTERVAL, config.stationaryInterval)
                );
            } else {
                // Rearm the sensor when that is next allowed. If it already is,
                // the sensor has been armed and there is nothing to wait for.
                delay = lastMotionCheck + MOTION_CHECK_INTERVAL - now;
                if (delay <= 0) {
                    return;
                }
            }
            tickScheduled = true;
            alarmManager.set(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    now + delay,
                    "BackgroundGeolocation",
                    tick,
                    mainHandler
            );
        }

        private void onTick() {
            tickScheduled = false;
            if (!started) {
                return;
            }
            if (detector.isStationary()) {
                // If motion was sensed, the device may not have left the circle
                // until after it was checked, so check it once more.
                checkLocation();
                armMotionSensor();
            } else if (detector.onTick(SystemClock.elapsedRealtime())) {
                onStationaryChanged();
            }
            scheduleTick();
        }

        // The sensor is disabled each time that it is triggered, so this is
        // called again whenever a fix arrives.
        private void armMotionSensor() {
            if (
                    motionSensor != null
                    && isSavingPower()
                    && SystemClock.elapsedRealtime() - lastMotionCheck
                            >= MOTION_CHECK_INTERVAL
            ) {
                sensorManager.requestTriggerSensor(motionListener, motionSensor);
            }
        }

        // The user may just be walking around the building, so check the location
        // rather than assume that they have left.
        private void onMotion() {
            if (!isSavingPower()) {
                return;
            }
            lastMotionCheck = SystemClock.elapsedRealtime();
            checkLocation();
            // The sensor is rearmed by 'onTick'.
            scheduleTick();
        }

        // Finds out whether a stationary device has been carried away. The usual
        // priority is requested, briefly, because coarse fixes can not be relied
        // upon. They are unavailable if there is no network nearby, or if the
        // user has turned off Google Location Accuracy, in which case the
        // provider may keep repeating the last known place.
        private void checkLocation() {
            try {
                client.getCurrentLocation(
                        new CurrentLocationRequest.Builder()
                                .setPriority(config.priority)
                                .setDurationMillis(CHECK_DURATION)
                                .setMaxUpdateAgeMillis(0)
                                .build(),
                        null
                ).addOnSuccessListener(location -> {
                    if (isSavingPower()) {
                        onLocation(location);
                    }
                });
            } catch (SecurityException ignore) {}
        }

        private void onStationaryChanged() {
            Logger.debug(
                    detector.isStationary()
                    ? "Device is stationary, saving power"
                    : "Device is moving"
            );
            // The distance filter may have withheld the place where the device
            // came to rest. Even if it did not, the app must learn that this is
            // the last location for a while.
            if (
                    detector.isStationary()
                    && lastNearby != null
                    && detector.isNearAnchor(
                            lastNearby.getLatitude(),
                            lastNearby.getLongitude()
                    )
            ) {
                report(lastNearby, true);
            }
            stop();
            start();
        }

        private void onLocation(Location location) {
            // A location may be delivered just after the watcher was stopped.
            if (location == null || !started) {
                return;
            }
            boolean accurate = (
                    config.accuracyFilter <= 0
                    || !location.hasAccuracy()
                    || location.getAccuracy() <= config.accuracyFilter
            );
            // Fixes obtained in power saving mode are never reported.
            boolean reportable = accurate && !isSavingPower();
            // Coarse fixes are good enough to notice that the device has moved
            // away, even if they are too inaccurate to be reported.
            boolean changed = detector != null && detector.onFix(
                    location.getLatitude(),
                    location.getLongitude(),
                    location.hasAccuracy() ? location.getAccuracy() : 0,
                    location.getElapsedRealtimeNanos() / 1000000
            );
            if (reportable) {
                if (
                        detector != null
                        && detector.isNearAnchor(
                                location.getLatitude(),
                                location.getLongitude()
                        )
                ) {
                    lastNearby = location;
                }
                if (isFarEnough(location)) {
                    report(location, false);
                }
            }
            if (changed) {
                onStationaryChanged();
            } else {
                scheduleTick();
                armMotionSensor();
            }
        }

        private boolean isFarEnough(Location location) {
            return (
                    !filtersDistance()
                    || lastReported == null
                    // An imprecise fix must be further away than its own error,
                    // otherwise it would be mistaken for movement.
                    || location.distanceTo(lastReported) >= Math.max(
                            location.hasAccuracy() ? location.getAccuracy() : 0,
                            DistanceFilter.scale(
                                    config.distanceFilter,
                                    config.elasticityMultiplier,
                                    location.hasSpeed() ? location.getSpeed() : 0
                            )
                    )
            );
        }

        private void report(Location location, boolean stationary) {
            lastReported = location;
            Intent intent = new Intent(ACTION_BROADCAST);
            intent.putExtra("location", location);
            intent.putExtra("stationary", stationary);
            intent.putExtra("id", id);
            LocalBroadcastManager.getInstance(
                    getApplicationContext()
            ).sendBroadcast(intent);
        }
    }
    // Insertion-ordered, so that the most recently added watcher is known.
    private LinkedHashSet<Watcher> watchers = new LinkedHashSet<Watcher>();

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    // Some devices allow a foreground service to outlive the application's main
    // activity, leading to nasty crashes as reported in issue #59. If we learn
    // that the application has been killed, all watchers are stopped and the
    // service is terminated immediately.
    @Override
    public boolean onUnbind(Intent intent) {
        for (Watcher watcher : watchers) {
            watcher.stop();
        }
        watchers = new LinkedHashSet<Watcher>();
        stopSelf();
        return false;
    }

    // Returns the notification of the most recently added background watcher,
    // which is the one being displayed.
    Notification getNotification() {
        Notification notification = null;
        for (Watcher watcher : watchers) {
            if (watcher.backgroundNotification != null) {
                notification = watcher.backgroundNotification;
            }
        }
        return notification;
    }

    private void promote(Notification notification) {
        try {
            // The 'startForeground' method has been known to fail due to weird
            // permission bugs, so we prevent any exceptions from
            // crashing the app. See issue #86.
            startForeground(NOTIFICATION_ID, notification);
        } catch (Exception exception) {
            Logger.error("Failed to foreground service", exception);
        }
    }

    // Handles requests from the activity.
    public class LocalBinder extends Binder {
        // Plugin methods are not called on the main thread.
        void addWatcher(
                String id,
                Notification backgroundNotification,
                WatcherConfig config
        ) {
            mainHandler.post(() -> add(new Watcher(id, backgroundNotification, config)));
        }

        void removeWatcher(String id) {
            mainHandler.post(() -> remove(id));
        }

        void onPermissionsGranted() {
            mainHandler.post(this::restart);
        }

        private void add(Watcher watcher) {
            watchers.add(watcher);
            watcher.start();

            // Promote the service to the foreground if necessary.
            // Ideally we would only call 'startForeground' if the service is not already
            // foregrounded. Unfortunately, 'getForegroundServiceType' was only introduced
            // in API level 29 and seems to behave weirdly, as reported in #120. However,
            // it appears that 'startForeground' is idempotent, so we just call it repeatedly
            // each time a background watcher is added.
            if (watcher.backgroundNotification != null) {
                promote(watcher.backgroundNotification);
            }
        }

        private void remove(String id) {
            for (Watcher watcher : watchers) {
                if (watcher.id.equals(id)) {
                    watcher.stop();
                    watchers.remove(watcher);
                    // There is a single notification, last set by 'addWatcher'. If
                    // it belonged to the removed watcher, it would otherwise keep
                    // showing that watcher's text, so show a remaining watcher's
                    // notification instead.
                    Notification notification = getNotification();
                    if (notification == null) {
                        stopForeground(true);
                    } else {
                        promote(notification);
                    }
                    return;
                }
            }
        }

        private void restart() {
            // If permissions were granted while the app was in the background, for example in
            // the Settings app, the watchers need restarting.
            for (Watcher watcher : watchers) {
                watcher.stop();
                watcher.start();
            }

            // From Android 14, a location foreground service can not be started
            // without location permissions, so any earlier attempt to promote the
            // service will have failed. See issue #153.
            Notification notification = getNotification();
            if (notification != null) {
                promote(notification);
            }
        }

        void stopService() {
            BackgroundGeolocationService.this.stopSelf();
        }
    }
}
