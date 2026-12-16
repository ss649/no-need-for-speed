public class CooperatingObjectsDeadlock implements Runnable {
    static class PaymentService {
        private int balance = 1000;

        public synchronized void processPayment(AuditDashboard dashboard) {
            System.out.println(Thread.currentThread().getName() + ": Locked PaymentService");
            try { Thread.sleep(100); } catch (InterruptedException ignored) {}

            System.out.println(Thread.currentThread().getName() + ": Waiting for AuditDashboard lock...");
            dashboard.recordEvent("Payment completed"); // DEADLOCK HERE
        }

        public synchronized int getBalance() {
            return balance;
        }
    }

    static class AuditDashboard {
        public synchronized void refreshReport(PaymentService service) {
            System.out.println(Thread.currentThread().getName() + ": Locked AuditDashboard");
            try { Thread.sleep(100); } catch (InterruptedException ignored) {}

            System.out.println(Thread.currentThread().getName() + ": Waiting for PaymentService lock...");
            service.getBalance(); // DEADLOCK HERE
        }

        public synchronized void recordEvent(String event) {
            System.out.println(Thread.currentThread().getName() + ": Recorded - " + event);
        }
    }

    private final PaymentService service;
    private final AuditDashboard dashboard;
    private final boolean isPaymentTask;

    public CooperatingObjectsDeadlock(PaymentService service, AuditDashboard dashboard, boolean isPaymentTask) {
        this.service = service;
        this.dashboard = dashboard;
        this.isPaymentTask = isPaymentTask;
    }

    @Override
    public void run() {
        if (isPaymentTask) {
            service.processPayment(dashboard);
        } else {
            dashboard.refreshReport(service);
        }
    }

    public static void main(String[] args) {
        PaymentService service = new PaymentService();
        AuditDashboard dashboard = new AuditDashboard();

        Runnable paymentTask = new CooperatingObjectsDeadlock(service, dashboard, true);
        Runnable dashboardTask = new CooperatingObjectsDeadlock(service, dashboard, false);

        Thread thread1 = new Thread(paymentTask, "Payment-Thread");
        Thread thread2 = new Thread(dashboardTask, "Dashboard-Thread");

        thread1.start();
        thread2.start();
    }
}