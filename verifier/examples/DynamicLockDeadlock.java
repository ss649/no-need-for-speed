public class DynamicLockDeadlock implements Runnable {
    static class Account {
        final String name;
        int balance;

        Account(String name, int balance) {
            this.name = name;
            this.balance = balance;
        }
    }

    private final Account fromAccount;
    private final Account toAccount;
    private final int amount;

    public DynamicLockDeadlock(Account fromAccount, Account toAccount, int amount) {
        this.fromAccount = fromAccount;
        this.toAccount = toAccount;
        this.amount = amount;
    }

    @Override
    public void run() {
        transfer(fromAccount, toAccount, amount);
    }

    private static void transfer(Account from, Account to, int amount) {
        String threadName = Thread.currentThread().getName();

        synchronized (from) {
            System.out.println(threadName + ": Locked " + from.name);
            try { Thread.sleep(100); } catch (InterruptedException ignored) {}

            System.out.println(threadName + ": Waiting for " + to.name + "...");
            synchronized (to) { // DEADLOCK HERE
                from.balance -= amount;
                to.balance += amount;
                System.out.println(threadName + ": Transferred " + amount);
            }
        }
    }

    public static void main(String[] args) {
        Account accountA = new Account("Account-A", 1000);
        Account accountB = new Account("Account-B", 1000);

        Runnable transferAtoB = new DynamicLockDeadlock(accountA, accountB, 100);
        Runnable transferBtoA = new DynamicLockDeadlock(accountB, accountA, 200);

        Thread thread1 = new Thread(transferAtoB, "Thread-1");
        Thread thread2 = new Thread(transferBtoA, "Thread-2");

        thread1.start();
        thread2.start();
    }
}