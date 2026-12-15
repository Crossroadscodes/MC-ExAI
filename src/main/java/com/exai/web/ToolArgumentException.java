package com.exai.web;

/** Validation details that are safe to return to a tool caller. */
final class ToolArgumentException extends IllegalArgumentException {
    final String argument;
    final Integer actualCount;
    final Integer maxCount;

    ToolArgumentException(String argument, String message) {
        this(argument, message, null, null);
    }

    ToolArgumentException(String argument, String message, Integer actualCount, Integer maxCount) {
        super(message);
        this.argument = argument;
        this.actualCount = actualCount;
        this.maxCount = maxCount;
    }
}
