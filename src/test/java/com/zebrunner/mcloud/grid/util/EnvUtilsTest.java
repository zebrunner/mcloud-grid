package com.zebrunner.mcloud.grid.util;

import org.testng.Assert;
import org.testng.annotations.Test;

import java.time.Duration;
import java.util.Map;

public class EnvUtilsTest {
    private static final Duration DEFAULT = Duration.ofMinutes(1);

    private static Duration read(Map<String, String> env) {
        return EnvUtils.getDurationInSeconds("TIMEOUT", DEFAULT, env::get);
    }

    @Test
    public void readsSeconds() {
        Assert.assertEquals(read(Map.of("TIMEOUT", "90")), Duration.ofSeconds(90));
        Assert.assertEquals(read(Map.of("TIMEOUT", " 5 ")), Duration.ofSeconds(5));
    }

    @Test
    public void missingOrBlankValueIsDefault() {
        Assert.assertEquals(read(Map.of()), DEFAULT);
        Assert.assertEquals(read(Map.of("TIMEOUT", " ")), DEFAULT);
    }

    @Test
    public void readsInt() {
        Assert.assertEquals(EnvUtils.getInt("THRESHOLD", 15, Map.of("THRESHOLD", " 20 ")::get), 20);
        Assert.assertEquals(EnvUtils.getInt("THRESHOLD", 15, Map.<String, String>of()::get), 15);
        Assert.assertEquals(EnvUtils.getInt("THRESHOLD", 15, Map.of("THRESHOLD", "15%")::get), 15);
    }

    @Test
    public void intOutOfItsRangeIsDefault() {
        Assert.assertEquals(EnvUtils.getInt("PERCENT", 50, 0, 100, Map.of("PERCENT", " 100 ")::get), 100);
        Assert.assertEquals(EnvUtils.getInt("PERCENT", 50, 0, 100, Map.of("PERCENT", "101")::get), 50);
        Assert.assertEquals(EnvUtils.getInt("PERCENT", 50, 0, 100, Map.of("PERCENT", "-1")::get), 50);
        Assert.assertEquals(EnvUtils.getInt("PERCENT", 50, 0, 100, Map.of("PERCENT", "half")::get), 50);
    }

    @Test
    public void invalidValueIsDefault() {
        // used to fail the class initialization of the proxy with NumberFormatException
        Assert.assertEquals(read(Map.of("TIMEOUT", "10m")), DEFAULT);
    }

    @Test
    public void negativeValueIsDefault() {
        // a negative timeout expires at once or fails the timers that use it
        Assert.assertEquals(read(Map.of("TIMEOUT", "-5")), DEFAULT);
        Assert.assertNull(EnvUtils.getDurationInSeconds("TIMEOUT", null, Map.of("TIMEOUT", "-1")::get));
        Assert.assertEquals(read(Map.of("TIMEOUT", "0")), Duration.ZERO);
    }
}
