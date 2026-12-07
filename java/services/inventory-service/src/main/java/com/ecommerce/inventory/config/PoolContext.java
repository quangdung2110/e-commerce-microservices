package com.ecommerce.inventory.config;

import java.util.function.Supplier;

/**
 * Routes background worker JDBC connections to the dedicated worker Hikari pool so HTTP API
 * traffic and background projection/export workers never starve each other.
 */
public final class PoolContext {

    public enum Pool {
        API,
        WORKER
    }

    private static final ThreadLocal<Pool> CURRENT = new ThreadLocal<>();

    private PoolContext() {
    }

    public static Pool current() {
        Pool pool = CURRENT.get();
        return pool == null ? Pool.API : pool;
    }

    public static <T> T useWorker(Supplier<T> action) {
        Pool previous = CURRENT.get();
        CURRENT.set(Pool.WORKER);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    public static void useWorker(Runnable action) {
        Pool previous = CURRENT.get();
        CURRENT.set(Pool.WORKER);
        try {
            action.run();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
