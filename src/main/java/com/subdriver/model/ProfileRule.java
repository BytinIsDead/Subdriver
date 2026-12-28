package com.subdriver.model;

/** One blocklist entry. {@code normalizedValue} is used for matching and de-duplication. */
public record ProfileRule(long profileId, RuleType ruleType, String value, String normalizedValue) {
}
