package com.exai.entity;

public enum AnswerMethod {
    RAG, AGENT, AGENT_FAILED, UNKNOWN;

    public static AnswerMethod fromString(String value) {
        if (value == null) return UNKNOWN;
        try {
            return valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return UNKNOWN;
        }
    }
}
