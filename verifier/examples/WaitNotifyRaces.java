/**
 * Evaluation suite for waiter-list (wait / notify / notifyAll) modeling:
 *  1. MissedSignalConsumer + MissedSignalProducer: consumer calls wait() without
 *     checking `ready`, so if producer notifies first, consumer hangs forever (WAIT_DEADLOCK).
 *  2. UnsyncWaiter: calls wait() without holding the monitor (IllegalMonitorStateException).
 *  3. SafeConsumer + SafeProducer: producer sets `ready = 1` and calls notifyAll() under lock;
 *     consumer loops `while (ready == 0) lock.wait();` under lock (SAFE).
 */
public class WaitNotifyRaces {

    static class Signal {
        final Object lock = new Object();
        int ready = 0;
    }

    public static class MissedSignalConsumer implements Runnable {
        private Signal sig;

        @Override
        public void run() {
            synchronized (sig.lock) {
                // BUG: unconditionally calls wait() without checking `sig.ready == 0`
                try {
                    sig.lock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    public static class MissedSignalProducer implements Runnable {
        private Signal sig;

        @Override
        public void run() {
            synchronized (sig.lock) {
                sig.ready = 1;
                sig.lock.notify();
            }
        }
    }

    public static class UnsyncWaiter implements Runnable {
        private Signal sig;

        @Override
        public void run() {
            // BUG: wait() called without holding sig.lock monitor
            try {
                sig.lock.wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public static class SafeConsumer implements Runnable {
        private Signal sig;

        @Override
        public void run() {
            synchronized (sig.lock) {
                while (sig.ready == 0) {
                    try {
                        sig.lock.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
    }

    public static class SafeProducer implements Runnable {
        private Signal sig;

        @Override
        public void run() {
            synchronized (sig.lock) {
                sig.ready = 1;
                sig.lock.notifyAll();
            }
        }
    }
}
