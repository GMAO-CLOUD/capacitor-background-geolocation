package com.equimaps.capacitor_background_geolocation;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class DistanceFilterTest {
    @Test
    public void unchangedWhenDisabledOrSlow() {
        assertEquals(100, DistanceFilter.scale(100, 0, 30), 0);
        assertEquals(100, DistanceFilter.scale(100, 1, 1.4), 0);
    }

    @Test
    public void increasesWithSpeed() {
        assertEquals(300, DistanceFilter.scale(100, 1, 13.9), 0);
        assertEquals(600, DistanceFilter.scale(100, 1, 30), 0);
        assertEquals(150, DistanceFilter.scale(100, 0.5, 13.9), 0);
    }

    @Test
    public void isLimited() {
        assertEquals(1000, DistanceFilter.scale(100, 5, 30), 0);
        assertEquals(2000, DistanceFilter.scale(2000, 1, 30), 0);
    }
}
