package com.equimaps.capacitor_background_geolocation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class StationaryDetectorTest {
    private static final double LAT = 39.47;
    private static final double LON = -0.376;
    private static final long TIMEOUT = 300000;

    private final StationaryDetector detector = new StationaryDetector(100, TIMEOUT);

    // Reports a fix some metres north of the origin.
    private boolean fix(double metres, double accuracy, long time) {
        return detector.onFix(LAT + metres / 111195, LON, accuracy, time);
    }

    @Test
    public void becomesStationaryAfterTimeoutWithinRadius() {
        assertFalse(fix(0, 10, 0));
        assertFalse(fix(30, 10, TIMEOUT - 1));
        assertTrue(fix(20, 10, TIMEOUT));
        assertTrue(detector.isStationary());
    }

    @Test
    public void becomesStationaryWithoutFurtherFixes() {
        fix(0, 10, 0);
        assertFalse(detector.onTick(TIMEOUT - 1));
        assertTrue(detector.onTick(TIMEOUT));
        assertFalse(detector.onTick(TIMEOUT + 1));
    }

    @Test
    public void staysMovingWhileWalking() {
        for (int minute = 0; minute < 60; minute += 1) {
            fix(minute * 60, 10, minute * 60000L);
            assertFalse(detector.isStationary());
        }
    }

    @Test
    public void impreciseFixDoesNotEndStationary() {
        fix(0, 10, 0);
        detector.onTick(TIMEOUT);
        assertFalse(fix(600, 1500, TIMEOUT + 1000));
        assertTrue(detector.isStationary());
        assertTrue(fix(2000, 1500, TIMEOUT + 2000));
        assertFalse(detector.isStationary());
    }

    @Test
    public void ignoresFixesOutOfOrder() {
        fix(0, 10, 1000);
        detector.onTick(1000 + TIMEOUT);
        assertFalse(fix(5000, 10, 500));
        assertTrue(detector.isStationary());
    }

    @Test
    public void anchorFollowsTheDevice() {
        assertFalse(detector.isNearAnchor(LAT, LON));
        fix(0, 10, 0);
        assertTrue(detector.isNearAnchor(LAT, LON));
        fix(400, 80, 1000);
        assertFalse(detector.isNearAnchor(LAT, LON));
    }

    @Test
    public void neverStationaryBeforeFirstFix() {
        assertFalse(detector.onTick(TIMEOUT * 10));
        assertEquals(TIMEOUT, detector.remaining(TIMEOUT * 10));
    }

    @Test
    public void remainingCountsFromAnchor() {
        fix(0, 10, 1000);
        fix(10, 10, 61000);
        assertEquals(TIMEOUT - 60000, detector.remaining(61000));
    }
}
