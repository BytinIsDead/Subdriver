package com.subdriver.model;

/** Public account view. Password hashes are never part of this record. */
public record Account(long id, String username, AccountRole role, String createdAt, String updatedAt) {
}
