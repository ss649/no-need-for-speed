/**
 * Tests two nested-lock capabilities:
 *  1. Per-instance lock identity: two `Object` fields (`lock1`, `lock2`) are
 *     tracked separately (`g_lock_Locks_lock1` vs `g_lock_Locks_lock2`) instead
 *     of colliding as `g_lock_Object`.
 *  2. Reentrant lock depth: nested `synchronized (lock1) { synchronized (lock1) { ... } }`
 *     keeps `lock1` held until the outer `exitmonitor` completes.
 */
public class SameTypeAndReentrantLocks {

    static class Locks {
        final Object lock1 = new Object();
        final Object lock2 = new Object();
        int value = 0;
    }

    public static class DeadlockAB implements Runnable {
        private Locks locks;

        @Override
        public void run() {
            synchronized (locks.lock1) {
                synchronized (locks.lock2) {
                    locks.value = locks.value + 1;
                }
            }
        }
    }

    public static class DeadlockBA implements Runnable {
        private Locks locks;

        @Override
        public void run() {
            synchronized (locks.lock2) {
                synchronized (locks.lock1) {
                    locks.value = locks.value + 1;
                }
            }
        }
    }

    public static class SafeOrder implements Runnable {
        private Locks locks;

        @Override
        public void run() {
            synchronized (locks.lock1) {
                synchronized (locks.lock2) {
                    locks.value = locks.value + 1;
                }
            }
        }
    }

    public static class ReentrantWorker implements Runnable {
        private Locks locks;

        @Override
        public void run() {
            synchronized (locks.lock1) {
                synchronized (locks.lock1) {
                    locks.value = locks.value + 1;
                }
                // Still protected by the outer synchronized (locks.lock1)
                locks.value = locks.value + 1;
            }
        }
    }
}
