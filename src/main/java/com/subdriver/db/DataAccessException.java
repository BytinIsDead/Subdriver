package com.subdriver.db;

/** Unchecked wrapper for SQLite access failures. */
public class DataAccessException extends RuntimeException {
    public DataAccessException(String message, Throwable cause) {
        super(message, cause);
    }
}
