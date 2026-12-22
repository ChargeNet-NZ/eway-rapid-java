package nz.net.charge.eway.rapid.sdk.message.wire;

import io.netty.channel.Channel;
import nz.net.charge.eway.rapid.sdk.RapidClient;
import nz.net.charge.eway.rapid.sdk.RapidSDK;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The eWAY client attempts to create a new HttpClient per request to eWAY, in order
 * to keep things isolated.  This isn't necessarily very important, but while resolving
 * a more pressing issue (a connection leak), it's the semantic that existed, so we've
 * tried to preserve that behaviour.
 *
 * This primarily attempts to cover the connection leak, by:
 *
 *  * starting a dummy HTTP server
 *  * creating connections to that server
 *  * ensuring no connections persist once completed
 *
 * If you change `RapidClientImpl` to use `HttpClient.create` instead of `HttpClient.newConnection`,
 * this test should fail.
 */
public class RapidConnectionCleanupTest {

    private static final int REQUESTS = 5;

    private final Set<Channel> requestConnections = ConcurrentHashMap.newKeySet();
    private final CountDownLatch requestConnectionsClosed = new CountDownLatch(REQUESTS);

    private DisposableServer rapidApi;

    @BeforeEach
    public void startRapidApi() throws IOException {
        String response = loadResource("transaction-query-response.json");
        rapidApi = HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .handle((request, reply) -> {
                    request.withConnection(connection -> record(connection.channel()));
                    return reply.header("Content-Type", "application/json; charset=utf-8")
                            .sendString(Mono.just(response));
                })
                .bindNow();
    }

    @AfterEach
    public void stopRapidApi() {
        rapidApi.disposeNow();
    }

    @Test
    public void theConnectionForEachRequestIsClosedOnceItsResponseHasBeenRead() throws Exception {
        RapidClient client = RapidSDK.newRapidClient("test-api-key", "test-password",
                "http://127.0.0.1:" + rapidApi.port());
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

    private static String loadResource(String name) throws IOException {
        try (InputStream in = RapidConnectionCleanupTest.class.getResourceAsStream("/wire/" + name)) {
            if (in == null) {
                throw new AssertionError("Missing test resource /wire/" + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
