package com.equimaps.capacitor_background_geolocation;

// Decides whether the device is moving or stationary, given a series of fixes.
// The device is stationary once it has remained within 'radius' metres of an
// anchor point for 'timeout' milliseconds, and is moving again as soon as a fix
// is certain to be outside of that circle.
//
// It has no Android dependencies, so that it can be unit tested. All times are
// in milliseconds and must come from the same monotonic clock.
class StationaryDetector {
    private static final double EARTH_RADIUS = 6371000;

    private final double radius;
    private final long timeout;
    private boolean anchored = false;
    private double anchorLatitude;
    private double anchorLongitude;
    private long anchorTime;
    private long lastFixTime;
    private boolean stationary = false;

    StationaryDetector(double radius, long timeout) {
        this.radius = radius;
        this.timeout = timeout;
    }

    boolean isStationary() {
        return stationary;
    }

    // Whether a place is within the circle that the device last came to.
    boolean isNearAnchor(double latitude, double longitude) {
        return anchored && distance(
                anchorLatitude, anchorLongitude, latitude, longitude
        ) <= radius;
    }

    // Returns true if the state changed.
    boolean onFix(double latitude, double longitude, double accuracy, long time) {
        if (anchored && time < lastFixTime) {
            return false;
        }
        lastFixTime = time;
        // The accuracy is subtracted so that an imprecise fix, which may be
        // hundreds of metres away, is not mistaken for movement.
        if (!anchored || distance(
                anchorLatitude, anchorLongitude, latitude, longitude
        ) - accuracy > radius) {
            anchored = true;
            anchorLatitude = latitude;
            anchorLongitude = longitude;
            anchorTime = time;
            boolean changed = stationary;
            stationary = false;
            return changed;
        }
        return onTick(time);
    }

    // Fixes may stop arriving, for example indoors, so the passage of time must
    // also be reported. Returns true if the state changed.
    boolean onTick(long time) {
        if (!anchored || stationary || time - anchorTime < timeout) {
            return false;
        }
        stationary = true;
        return true;
    }

    // How long to wait before the next call to 'onTick'.
    long remaining(long time) {
        return anchored ? Math.max(0, anchorTime + timeout - time) : timeout;
    }

    static double distance(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.pow(Math.sin(dLat / 2), 2)
                + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2))
                * Math.pow(Math.sin(dLon / 2), 2);
        return 2 * EARTH_RADIUS * Math.asin(Math.min(1, Math.sqrt(a)));
    }
}
