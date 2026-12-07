package com.guicedee.mailclient.test;

import com.google.inject.Key;
import com.google.inject.name.Names;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.IGuiceDiscovery;
import com.guicedee.client.services.lifecycle.IGuicePreDestroy;
import com.guicedee.mailclient.MailConnectionOptions;
import com.guicedee.mailclient.MailService;
import com.guicedee.mailclient.implementations.MailClientModule;
import com.guicedee.mailclient.implementations.MailClientPreStartup;
import com.guicedee.modules.services.jsonrepresentation.IJsonRepresentation;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.ext.mail.MailClient;
import io.vertx.ext.mail.MailConfig;
import io.vertx.ext.mail.MailMessage;
import io.vertx.ext.mail.StartTLSOptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
public class MailResetTest {
    private static final String ENABLED = "GUICEDEE_MAIL_RESET_FIXTURE";
    private static final String PARTIAL_FAILURE = "GUICEDEE_MAIL_RESET_PARTIAL_FAILURE";
    private static final String PORT = "MAIL_RESET_CONNECTION_PORT";
    private static final String SENDER = "MAIL_RESET_CONNECTION_DEFAULT_FROM";
    private static final String RECIPIENT = "recipient@example.test";
    private static final int SMTP_PORT = 1025;
    private static final int HTTP_PORT = 8025;
    private static MailClient closingClient;
    private static Throwable closedClientFailure;

    @Test
    void replacesPooledSmtpClientsAndSettingsInOneProcess() throws Exception {
        try (var sinkA = mailpit(); var sinkB = mailpit(); var http = HttpClient.newHttpClient()) {
            sinkA.start();
            sinkB.start();
            var context = IGuiceContext.instance();
            var borrowedVertx = Vertx.vertx();
            var borrowedConfig = new MailConfig().setHostname(sinkA.getHost()).setPort(sinkA.getMappedPort(SMTP_PORT))
                    .setStarttls(StartTLSOptions.DISABLED).setKeepAlive(true);
            var borrowed = MailClient.create(borrowedVertx, borrowedConfig);
            Map<String, String> properties = new HashMap<>();
            try {
                set(properties, "GUICEDEE_DISCOVERY_MODE", "spi");
                set(properties, ENABLED, "true");
                set(properties, PARTIAL_FAILURE, "false");
                set(properties, "MAIL_RESET_CONNECTION_HOSTNAME", sinkA.getHost());
                set(properties, PORT, String.valueOf(sinkA.getMappedPort(SMTP_PORT)));
                set(properties, SENDER, "a@example.test");
                set(properties, "MAIL_RESET_PARTIAL_PORT", "invalid-port");

                var first = context.inject();
                await(context.getLoadingFinished());
                var old = first.getInstance(service());
                await(old.sendText(RECIPIENT, "reset-a", "message-a"));
                assertMessage(http, sinkA, "reset-a", "a@example.test", "message-a", 1);
                await(borrowed.sendMail(borrowedMessage("borrowed-before")));
                closingClient = first.getInstance(Key.get(MailClient.class, Names.named("reset-connection")));
                context.destroy();
                assertClean();
                assertNotNull(closedClientFailure, "The old client accepted mail during teardown");
                assertTrue(closedClientFailure.getMessage().toLowerCase(java.util.Locale.ROOT).contains("closed"),
                        closedClientFailure.toString());

                System.setProperty(PORT, String.valueOf(sinkB.getMappedPort(SMTP_PORT)));
                System.setProperty(SENDER, "b@example.test");
                var second = context.inject();
                await(context.getLoadingFinished());
                var current = second.getInstance(service());
                assertNotSame(first, second);
                assertNotSame(old, current);
                await(current.sendText(RECIPIENT, "reset-b", "message-b"));
                assertMessage(http, sinkB, "reset-b", "b@example.test", "message-b", 1);
                assertMessage(http, sinkA, "reset-a", "a@example.test", "message-a", 2);
                context.destroy();
                assertClean();
                await(borrowed.sendMail(borrowedMessage("borrowed-after")));
                assertMessage(http, sinkA, "borrowed-after", "borrowed@example.test", "borrowed", 3);

                System.setProperty(PARTIAL_FAILURE, "true");
                var failure = assertThrows(RuntimeException.class, context::inject);
                assertTrue(String.valueOf(failure.getCause()).contains("invalid-port"), failure.toString());
                assertTrue(context.existingInjector().isEmpty());
                assertClean();

                System.setProperty(ENABLED, "false");
                var disabled = context.inject();
                await(context.getLoadingFinished());
                assertNull(disabled.getExistingBinding(service()));
                assertClean();
                System.out.println("MAIL_RESET_OK A=1 B=1 oldClient=closed borrowed=usable failedStart=clean disabled=0");
            } finally {
                try {
                    context.destroy();
                } finally {
                    properties.forEach((key, prior) -> {
                        if (prior == null) System.clearProperty(key);
                        else System.setProperty(key, prior);
                    });
                    closingClient = null;
                    closedClientFailure = null;
                    try {
                        await(borrowed.close());
                    } finally {
                        await(borrowedVertx.close());
                    }
                }
            }
        }
    }

    private static GenericContainer<?> mailpit() {
        var image = DockerImageName.parse("axllent/mailpit:v1.33.1@sha256:aef2aacc11f075ec0fb6874275ee4a421e688e11a96ebb296134d1735c7761ce");
        return new GenericContainer<>(image).withExposedPorts(SMTP_PORT, HTTP_PORT)
                .waitingFor(Wait.forHttp("/api/v1/messages").forPort(HTTP_PORT));
    }

    private static void assertMessage(HttpClient http, GenericContainer<?> sink, String subject, String from,
                                      String body, int count) throws Exception {
        var origin = "http://" + sink.getHost() + ":" + sink.getMappedPort(HTTP_PORT);
        var messages = get(http, origin + "/api/v1/messages").path("messages");
        assertEquals(count, messages.size());
        var matching = messages.valueStream().filter(message -> subject.equals(message.path("Subject").asString())).toList();
        assertEquals(1, matching.size());
        var message = get(http, origin + "/api/v1/message/" + matching.getFirst().path("ID").asString());
        assertEquals(from, message.path("From").path("Address").asString());
        assertEquals(RECIPIENT, message.path("To").get(0).path("Address").asString());
        assertEquals(body, message.path("Text").asString().strip());
    }

    private static tools.jackson.databind.JsonNode get(HttpClient http, String url) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return IJsonRepresentation.getObjectMapper().readTree(response.body());
    }

    private static Key<MailService> service() {
        return Key.get(MailService.class, Names.named("reset-connection"));
    }

    private static MailMessage borrowedMessage(String subject) {
        return new MailMessage().setFrom("borrowed@example.test").setTo(RECIPIENT).setSubject(subject).setText("borrowed");
    }

    private static void assertClean() {
        assertTrue(MailClientModule.getMailClients().isEmpty());
        assertTrue(MailClientPreStartup.getPackageMailConnections().isEmpty());
        assertTrue(MailClientPreStartup.getConnectionsByName().isEmpty());
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    private static void set(Map<String, String> original, String key, String value) {
        original.put(key, System.setProperty(key, value));
    }

    @MailConnectionOptions(value = "reset-connection", keepAlive = true,
            startTls = MailConnectionOptions.StartTLSMode.DISABLED)
    public static class Connection {}

    @MailConnectionOptions(value = "reset-partial")
    public static class InvalidConnection {}

    public static class Index implements IGuiceDiscovery<Index> {
        @Override
        public List<Class<?>> classes() {
            if (!Boolean.getBoolean(ENABLED)) return List.of();
            if (Boolean.getBoolean(PARTIAL_FAILURE)) return List.of(Connection.class, InvalidConnection.class);
            return List.of(Connection.class);
        }
    }

    public static class ClosureCheck implements IGuicePreDestroy<ClosureCheck> {
        @Override
        public void onDestroy() {
            if (closingClient == null) return;
            try {
                await(closingClient.sendMail(borrowedMessage("stale")));
            } catch (ExecutionException failed) {
                closedClientFailure = failed.getCause();
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            } finally {
                closingClient = null;
            }
        }

        @Override
        public Integer shutdownSortOrder() {
            return Integer.MAX_VALUE - 900;
        }
    }
}
