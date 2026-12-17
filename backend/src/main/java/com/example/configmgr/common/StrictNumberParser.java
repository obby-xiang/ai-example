package com.example.configmgr.common;

public final class StrictNumberParser {
    private StrictNumberParser() {
    }

    public static long parseLong(String value) {
        return Long.parseLong(value);
    }

    public static int parseInt(String value) {
        return Integer.parseInt(value);
    }

    public static double parseDouble(String value) {
        return Double.parseDouble(value);
    }
}
