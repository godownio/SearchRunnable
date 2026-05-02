package demo;

import java.net.URL;
import java.net.URLConnection;

public class SsrfRunnable implements Runnable {
    @Override
    public void run() {
        fetch();
    }

    private void fetch() {
        try {
            URL url = new URL("http://127.0.0.1:8080/internal");
            URLConnection connection = url.openConnection();
            connection.connect();
        } catch (Exception ignored) {
        }
    }
}
