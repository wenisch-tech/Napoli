package tech.wenisch.napoli.assistant;

/** The button that ends an answer in progress. */
public final class Stop {

    /** Thrown out of the work when it has been stopped. */
    public static final class Stopped extends RuntimeException {
    }

    private boolean stopped;
    private Runnable action;

    public synchronized void stop() {
        stopped = true;
        if (action != null) {
            action.run();
        }
    }

    public synchronized boolean stopped() {
        return stopped;
    }

    public synchronized void check() {
        if (stopped) {
            throw new Stopped();
        }
    }

    /** What has to be interrupted right now; runs at once when stop was already asked for. */
    synchronized void onStop(Runnable interrupt) {
        action = interrupt;
        if (stopped) {
            interrupt.run();
        }
    }
}
