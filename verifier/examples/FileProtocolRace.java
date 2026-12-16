/**
 * Example verified with an external `--spec verifier/examples/file_protocol.spec`:
 * BuggyWorker closes a shared file while another thread may still write to it.
 * SafeWorker holds the SharedFile monitor across open-write-close.
 */
public class FileProtocolRace {

    static class SharedFile {
        void open() {}
        void write() {}
        void close() {}
    }

    public static class BuggyWorker implements Runnable {
        private SharedFile file;

        @Override
        public void run() {
            file.open();
            file.write();
            file.close();
        }
    }

    public static class SafeWorker implements Runnable {
        private SharedFile file;

        @Override
        public void run() {
            synchronized (file) {
                file.open();
                file.write();
                file.close();
            }
        }
    }
}
