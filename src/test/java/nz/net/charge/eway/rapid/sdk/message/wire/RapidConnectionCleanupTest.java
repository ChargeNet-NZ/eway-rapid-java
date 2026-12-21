package nz.net.charge.eway.rapid.sdk.message.wire;

import io.netty.channel.Channel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import nz.net.charge.eway.rapid.sdk.RapidClient;
import nz.net.charge.eway.rapid.sdk.RapidSDK;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The client builds a new TLS context for every request, so it must also clean up after every
 * request. With a pooling HTTP client each request would leave behind a connection pool of its
 * own, because Reactor Netty keeps a separate pool for each TLS context, and that pool would hold
 * on to the TLS context, the JSON codecs and the request for the life of the JVM.
 * <p>
 * What can be seen of that from outside is the connection: a pooled connection stays open after
 * its response, waiting to be reused, and an unpooled one is closed. This test watches for the
 * close.
 * <p>
 * It has to run over HTTPS. The TLS context is not part of the pool key for plain HTTP, which
 * hides the problem.
 */
public class RapidConnectionCleanupTest {

    private static final String STORE_PASSWORD = "changeit";
    private static final int REQUESTS = 5;

    @TempDir
    Path tempDir;

    private DisposableServer rapidApi;
    private SSLSocketFactory originalSocketFactory;
    private final Map<String, String> originalProperties = new HashMap<>();

    private final Set<Channel> requestConnections = ConcurrentHashMap.newKeySet();
    private final CountDownLatch requestConnectionsClosed = new CountDownLatch(REQUESTS);

    @BeforeEach
    public void startRapidApi() throws Exception {
        Path keyStoreFile = selfSignedCertificate();
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keyStoreFile)) {
            keyStore.load(in, STORE_PASSWORD.toCharArray());
        }

        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(keyStore, STORE_PASSWORD.toCharArray());
        SslContext serverTls = SslContextBuilder.forServer(keys).build();

        String response = resource("transaction-query-response.json");
        rapidApi = HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .secure(tls -> tls.sslContext(serverTls))
                .handle((request, reply) -> {
                    request.withConnection(connection -> record(connection.channel()));
                    return reply.header("Content-Type", "application/json; charset=utf-8")
                            .sendString(Mono.just(response));
                })
                .bindNow();

        // the client trusts whatever the JVM trusts, and reads that afresh for every request
        setProperty("javax.net.ssl.trustStore", keyStoreFile.toString());
        setProperty("javax.net.ssl.trustStorePassword", STORE_PASSWORD);
        setProperty("javax.net.ssl.trustStoreType", "PKCS12");

        // the client also checks that it can connect to its endpoint when it is created. That
        // goes through the JDK, which may have settled on its trusted certificates already
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(keyStore);
        SSLContext jdkTls = SSLContext.getInstance("TLS");
        jdkTls.init(null, trust.getTrustManagers(), null);
        originalSocketFactory = HttpsURLConnection.getDefaultSSLSocketFactory();
        HttpsURLConnection.setDefaultSSLSocketFactory(jdkTls.getSocketFactory());
    }

    @AfterEach
    public void stopRapidApi() {
        if (originalSocketFactory != null) {
            HttpsURLConnection.setDefaultSSLSocketFactory(originalSocketFactory);
        }
        originalProperties.forEach((name, value) -> {
            if (value == null) {
                System.clearProperty(name);
            } else {
                System.setProperty(name, value);
            }
        });
        if (rapidApi != null) {
            rapidApi.disposeNow();
        }
    }

    @Test
    public void theConnectionForEachRequestIsClosedOnceItsResponseHasBeenRead() throws Exception {
        RapidClient client = RapidSDK.newRapidClient("test-api-key", "test-password",
                "https://127.0.0.1:" + rapidApi.port());
        assertThat(client.isValid()).isTrue();

        for (int i = 0; i < REQUESTS; i++) {
            assertThat(client.queryTransaction(11735670).block().getErrors()).isEmpty();
        }

        assertThat(requestConnections).as("connections that carried a request").hasSize(REQUESTS);
        assertThat(requestConnectionsClosed.await(10, TimeUnit.SECONDS))
                .as("the client closed every connection that carried a request, %s of %s are still open",
                        requestConnectionsClosed.getCount(), REQUESTS)
                .isTrue();
    }

    /**
     * Only connections that carry a request are recorded. The one the client opens to check its
     * endpoint when it is created is not of interest here.
     */
    private void record(Channel channel) {
        if (requestConnections.add(channel)) {
            channel.closeFuture().addListener(closed -> requestConnectionsClosed.countDown());
        }
    }

    private void setProperty(String name, String value) {
        originalProperties.put(name, System.getProperty(name));
        System.setProperty(name, value);
    }

    /**
     * Has the JDK's keytool generate a short-lived certificate for 127.0.0.1, which avoids
     * keeping a private key in the repository.
     */
    private Path selfSignedCertificate() throws Exception {
        Path keyStoreFile = tempDir.resolve("rapid-test.p12");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");

        Process process = new ProcessBuilder(
                keytool.toString(), "-genkeypair",
                "-alias", "rapid-test",
                "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "2",
                "-dname", "CN=127.0.0.1",
                "-ext", "san=ip:127.0.0.1",
                "-storetype", "PKCS12",
                "-keystore", keyStoreFile.toString(),
                "-storepass", STORE_PASSWORD,
                "-keypass", STORE_PASSWORD)
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(1, TimeUnit.MINUTES)).as("keytool finished").isTrue();
        assertThat(process.exitValue()).as("keytool exit code, output: %s", output).isZero();

        return keyStoreFile;
    }

    private static String resource(String name) throws IOException {
        try (InputStream in = RapidConnectionCleanupTest.class.getResourceAsStream("/wire/" + name)) {
            if (in == null) {
                throw new AssertionError("Missing test resource /wire/" + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
