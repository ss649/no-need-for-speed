/**
 * Standalone Java concurrency example (NO TypestateSpec contracts used).
 * Demonstrates Phase 3: inter-procedural inlining, shared field reads/writes,
 * and `synchronized` monitor lock modeling.
 */
public class BankWithdrawRace {

    static class Account {
        int balance = 0;

        synchronized void initIfZero() {
            if (balance == 0) {
                balance = 1;
            }
        }

        // BUGGY: check-then-act without synchronization
        void withdrawBuggy() {
            if (balance >= 1) {
                balance = balance - 1;
                if (balance < 0) {
                    throw new IllegalStateException("Overdrawn!");
                }
            }
        }

        // FIXED: synchronized monitor prevents concurrent check-then-act
        synchronized void withdrawSafe() {
            if (balance >= 1) {
                balance = balance - 1;
                if (balance < 0) {
                    throw new IllegalStateException("Overdrawn!");
                }
            }
        }
    }

    public static class BuggyWorker implements Runnable {
        private Account account;

        @Override
        public void run() {
            account.initIfZero();
            account.withdrawBuggy();
        }
    }

    public static class SafeWorker implements Runnable {
        private Account account;

        @Override
        public void run() {
            account.initIfZero();
            account.withdrawSafe();
        }
    }
}
