package com.equimaps.capacitor_background_geolocation;

// Scales the distance filter with speed, so that locations are reported at a
// similar rate whether the user is walking or driving.
class DistanceFilter {
    private static final double MAX_DISTANCE = 1000;

    // The speed is in metres per second. It is rounded to the nearest 5 m/s, so
    // the filter is not increased at walking pace.
    static double scale(double distance, double multiplier, double speed) {
        double scaled = distance * multiplier * Math.round(speed / 5);
        return Math.max(distance, Math.min(MAX_DISTANCE, scaled));
    }
}
