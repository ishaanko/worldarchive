package dev.ishaanko.worldarchive.support;

public final class Observers {
    private Observers() {
    }

    public static void safely(Runnable observer) {
        try {
            observer.run();
        } catch (RuntimeException ignored) {
            // An observer never changes the outcome of the work it is told about.
        }
    }
}
