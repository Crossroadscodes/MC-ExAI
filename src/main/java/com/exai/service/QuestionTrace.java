package com.exai.service;

import java.util.Collections;
import java.util.Map;

/** Optional, request-local observer of player question execution. */
@FunctionalInterface
public interface QuestionTrace {
    QuestionTrace NONE = (stage, details) -> {};

    void event(String stage, Map<String, ?> details);

    default void event(String stage) { event(stage, Collections.emptyMap()); }

    default void event(String stage, String key, Object value) {
        event(stage, Collections.singletonMap(key, value));
    }
}
