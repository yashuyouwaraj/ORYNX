package com.orynx.memory.security;

public final class MemoryUserContext {

    private static final ThreadLocal<Long> CURRENT_USER_ID = new ThreadLocal<>();
    private static final ThreadLocal<String> CURRENT_BEARER_TOKEN = new ThreadLocal<>();

    private MemoryUserContext() {
    }

    public static void set(Long userId, String bearerToken) {
        CURRENT_USER_ID.set(userId);
        CURRENT_BEARER_TOKEN.set(bearerToken);
    }

    public static Long getUserId() {
        return CURRENT_USER_ID.get();
    }

    public static String getBearerToken() {
        return CURRENT_BEARER_TOKEN.get();
    }

    public static void clear() {
        CURRENT_USER_ID.remove();
        CURRENT_BEARER_TOKEN.remove();
    }
}
