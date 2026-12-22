package dev.ishaanko.worldarchive.support;

public final class Observers {
    private Observers() {
    }

    public static void safely(Runnable observer) {
        try {
            observer.run();
        } catch (RuntimeException ignored) {
        }
    }
}
