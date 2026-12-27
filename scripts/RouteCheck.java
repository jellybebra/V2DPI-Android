import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;

/** Runs in a separate Android process using the system route and TLS trust store.
 * No accounts, cookies, authorization headers, exit IPs or response bodies in output. */
public final class RouteCheck {
    private static void measure(String label, String url) {
        long start = System.nanoTime();
        HttpsURLConnection conn = null;
        try {
            conn = (HttpsURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(8200);
            conn.setReadTimeout(8200);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestProperty("Connection", "close");
            int status = conn.getResponseCode();
            String fields = "";
            if (status == 200) {
                try (BufferedReader in = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                    for (int i = 0; i < 80; i++) {
                        String line = in.readLine();
                        if (line == null) break;
                        if (line.matches("loc=[A-Z]{2}|warp=(off|on|plus)")) fields += " " + line;
                    }
                }
            }
            System.out.println(label + " " + status + fields + " " + ((System.nanoTime() - start) / 1000000) + " ms");
        } catch (Exception failure) {
            System.out.println(label + " " + failure.getClass().getSimpleName());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static void main(String[] args) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        executor.execute(() -> measure("IP", "https://1.1.1.1/cdn-cgi/trace"));
        executor.execute(() -> measure("CF", "https://www.cloudflare.com/cdn-cgi/trace"));
        executor.shutdown();
        executor.awaitTermination(25, TimeUnit.SECONDS);
    }
}
