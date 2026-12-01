package io.github.externalvnc.common;

public enum LogLevel {
    DEBUG, INFO, WARN, ERROR;

    public static LogLevel fromPreference(Object value) {
        if (value instanceof String) {
            for (LogLevel level : values()) {
                if (level.name().equals(value)) return level;
            }
        }
        return WARN;
    }

    public boolean includes(LogLevel eventLevel) {
        return eventLevel.ordinal() >= ordinal();
    }
}
