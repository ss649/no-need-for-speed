public class DeadlockExample implements Runnable {
    private final Object firstLock;
    private final Object secondLock;

    public DeadlockExample(Object firstLock, Object secondLock) {
        this.firstLock = firstLock;
        this.secondLock = secondLock;
    }

    @Override
    public void run() {
        String threadName = Thread.currentThread().getName();

        synchronized (firstLock) {
            System.out.println(threadName + ": Holding first lock...");
            try { Thread.sleep(100); } catch (InterruptedException ignored) {}

            System.out.println(threadName + ": Waiting for second lock...");
            synchronized (secondLock) {
                System.out.println(threadName + ": Holding both locks");
            }
        }
    }

    public static void main(String[] args) {
        Object lock1 = new Object();
        Object lock2 = new Object();

        // Pass the locks in opposite order to create a circular dependency
        Runnable task1 = new DeadlockExample(lock1, lock2);
        Runnable task2 = new DeadlockExample(lock2, lock1);

        Thread thread1 = new Thread(task1, "Thread-1");
        Thread thread2 = new Thread(task2, "Thread-2");

        thread1.start();
        thread2.start();
    }
}