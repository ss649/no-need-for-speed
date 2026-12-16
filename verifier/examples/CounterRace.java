/**
 * Zero-config data-race example: NO assertions, NO throws, NO typestate spec.
 * Demonstrates automatic detection of unsynchronized shared-field races vs.
 * synchronized mutual exclusion.
 */
public class CounterRace {

    static class Counter {
        int count = 0;

        void incBuggy() {
            count = count + 1;
        }

        synchronized void incSafe() {
            count = count + 1;
        }
    }

    public static class BuggyCounterWorker implements Runnable {
        private Counter counter;

        @Override
        public void run() {
            counter.incBuggy();
        }
    }

    public static class SafeCounterWorker implements Runnable {
        private Counter counter;

        @Override
        public void run() {
            counter.incSafe();
        }
    }
}
