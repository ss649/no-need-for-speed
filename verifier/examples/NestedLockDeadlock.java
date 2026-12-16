/**
 * Nested lock ordering example for deadlock detection:
 * - DeadlockWorkerA / DeadlockWorkerB: opposite lock acquisition order (LockA -> LockB vs. LockB -> LockA),
 *   producing a classic AB-BA deadlock.
 * - SafeWorkerA / SafeWorkerB: consistent lock acquisition order (LockA -> LockB),
 *   preventing deadlock.
 */
public class NestedLockDeadlock {

    static class LockA {}

    static class LockB {}

    static class SharedState {
        int valueA = 0;
        int valueB = 0;
    }

    public static class DeadlockWorkerA implements Runnable {
        private final LockA lockA;
        private final LockB lockB;
        private final SharedState state;

        public DeadlockWorkerA(LockA lockA, LockB lockB, SharedState state) {
            this.lockA = lockA;
            this.lockB = lockB;
            this.state = state;
        }

        @Override
        public void run() {
            synchronized (lockA) {
                state.valueA = state.valueA + 1;
                synchronized (lockB) {
                    state.valueB = state.valueB + state.valueA;
                }
            }
        }
    }

    public static class DeadlockWorkerB implements Runnable {
        private final LockA lockA;
        private final LockB lockB;
        private final SharedState state;

        public DeadlockWorkerB(LockA lockA, LockB lockB, SharedState state) {
            this.lockA = lockA;
            this.lockB = lockB;
            this.state = state;
        }

        @Override
        public void run() {
            synchronized (lockB) {
                state.valueB = state.valueB + 1;
                synchronized (lockA) {
                    state.valueA = state.valueA + state.valueB;
                }
            }
        }
    }

    public static class SafeWorkerA implements Runnable {
        private final LockA lockA;
        private final LockB lockB;
        private final SharedState state;

        public SafeWorkerA(LockA lockA, LockB lockB, SharedState state) {
            this.lockA = lockA;
            this.lockB = lockB;
            this.state = state;
        }

        @Override
        public void run() {
            synchronized (lockA) {
                state.valueA = state.valueA + 1;
                synchronized (lockB) {
                    state.valueB = state.valueB + state.valueA;
                }
            }
        }
    }

    public static class SafeWorkerB implements Runnable {
        private final LockA lockA;
        private final LockB lockB;
        private final SharedState state;

        public SafeWorkerB(LockA lockA, LockB lockB, SharedState state) {
            this.lockA = lockA;
            this.lockB = lockB;
            this.state = state;
        }

        @Override
        public void run() {
            synchronized (lockA) {
                state.valueA = state.valueA + 2;
                synchronized (lockB) {
                    state.valueB = state.valueB + state.valueA;
                }
            }
        }
    }
}
