public class NestedMonitorDeadlock implements Runnable {
    private final Object outerLock;
    private final Object innerLock;
    private final boolean isWaiter;

    public NestedMonitorDeadlock(Object outerLock, Object innerLock, boolean isWaiter) {
        this.outerLock = outerLock;
        this.innerLock = innerLock;
        this.isWaiter = isWaiter;
    }

    @Override
    public void run() {
        String threadName = Thread.currentThread().getName();

        if (isWaiter) {
            synchronized (outerLock) {
                System.out.println(threadName + ": Acquired outerLock");
                synchronized (innerLock) {
                    System.out.println(threadName + ": Acquired innerLock, calling wait()...");
                    try {
                        // DEADLOCK HERE: Releases innerLock, but keeps holding outerLock
                        innerLock.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    System.out.println(threadName + ": Resumed");
                }
            }
        } else {
            try { Thread.sleep(100); } catch (InterruptedException ignored) {}

            System.out.println(threadName + ": Waiting to acquire outerLock...");
            // DEADLOCK HERE: Blocked forever because Waiter-Thread still holds outerLock
            synchronized (outerLock) {
                System.out.println(threadName + ": Acquired outerLock");
                synchronized (innerLock) {
                    innerLock.notify();
                    System.out.println(threadName + ": Called notify()");
                }
            }
        }
    }

    public static void main(String[] args) {
        Object outerLock = new Object();
        Object innerLock = new Object();

        Runnable waiterTask = new NestedMonitorDeadlock(outerLock, innerLock, true);
        Runnable notifierTask = new NestedMonitorDeadlock(outerLock, innerLock, false);

        Thread waiter = new Thread(waiterTask, "Waiter-Thread");
        Thread notifier = new Thread(notifierTask, "Notifier-Thread");

        waiter.start();
        notifier.start();
    }
}