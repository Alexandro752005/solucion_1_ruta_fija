package pe.rutafija.identity.infrastructure;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import pe.rutafija.shared.exception.ErrorCode;
import pe.rutafija.shared.exception.ExternalServiceUnavailableException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BrevoOtpEmailSenderTest {
    private static final String KEY = "synthetic-api-key-not-for-brevo";
    private static final String RECIPIENT = "recipient@example.test";
    private static final String SENDER = "sender@example.test";
    private static final String CODE = "012345";
    private static final Instant NOW = Instant.parse("2026-12-02T15:00:00Z");

    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger requests = new AtomicInteger();
    private final Logger logger = (Logger) LoggerFactory.getLogger(BrevoOtpEmailSender.class);
    private final ListAppender<ILoggingEvent> logEvents = new ListAppender<>();
    private Level previousLevel;
    private HttpServer server;
    private URI endpoint;
    private BrevoOtpEmailSender sender;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v3/smtp/email");
        previousLevel = logger.getLevel();
        logger.setLevel(Level.WARN);
        logEvents.setContext(logger.getLoggerContext());
        logEvents.start();
        logger.addAppender(logEvents);
    }

    @AfterEach
    void closeResources() {
        logger.detachAppender(logEvents);
        logEvents.stop();
        logger.setLevel(previousLevel);
        if (sender != null) {
            sender.close();
        }
        server.stop(0);
    }

    @Test
    void sendsOneMinimalJsonRequestWithTheApiKeyAndSharedOtpTemplate() throws IOException {
        var captured = new java.util.concurrent.CompletableFuture<Request>();
        serve(exchange -> {
            captured.complete(new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    exchange.getRequestHeaders().getFirst("api-key"),
                    json.readTree(exchange.getRequestBody())));
            respond(exchange, 201, "{\"messageId\":\"synthetic-message\"}");
        });
        createSender(Duration.ofSeconds(3), Clock.fixed(NOW, ZoneOffset.UTC), 250);
        sender.sendVerificationCode("RECIPIENT@EXAMPLE.TEST", CODE, NOW.plusSeconds(300));

        var request = captured.join();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/v3/smtp/email");
        assertThat(request.contentType()).isEqualTo("application/json");
        assertThat(request.apiKey()).isEqualTo(KEY);
        assertThat(request.json().size()).isEqualTo(4);
        assertThat(request.json().at("/sender/email").asText()).isEqualTo(SENDER);
        assertThat(request.json().at("/sender/name").asText()).isEqualTo("Ruta \"Fija\" ñ");
        assertThat(request.json().path("to").size()).isOne();
        assertThat(request.json().at("/to/0").size()).isOne();
        assertThat(request.json().at("/to/0/email").asText()).isEqualTo(RECIPIENT);
        assertThat(request.json().at("/subject").asText()).isEqualTo(OtpEmailMessage.SUBJECT);
        assertThat(request.json().at("/textContent").asText()).contains(CODE, "10:05 hora de Lima");
        assertThat(requests.get()).isOne();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "[]", "null", "", "not-json", "{\"messageId\":42}",
            "{\"messageId\":\" \"}", "{\"messageId\":\"x\"} {}", "{\"messageId\":\"x\",\"messageId\":\"y\"}"})
    void rejectsInvalidSuccessfulResponses(String body) throws IOException {
        serve(exchange -> respond(exchange, 201, body));
        createSender(Duration.ofSeconds(3), Clock.fixed(NOW, ZoneOffset.UTC), 250);
        assertDeliveryFailure();
        assertThat(requests.get()).isOne();
    }

    @Test
    void rejectsOversizedAcceptance() throws IOException {
        serve(exchange -> respond(exchange, 201, "{\"messageId\":\"" + "a".repeat(17_000) + "\"}"));
        createSender(Duration.ofSeconds(3), Clock.fixed(NOW, ZoneOffset.UTC), 250);
        assertDeliveryFailure();
        assertThat(requests.get()).isOne();
    }

    @ParameterizedTest
    @CsvSource({"400,rejected", "401,unauthorized", "403,unauthorized", "429,provider_rate_limit",
            "500,provider_unavailable", "503,provider_unavailable", "200,unexpected_status",
            "202,unexpected_status"})
    void reportsControlledFailureWithoutProviderBodyOrSensitiveData(int status, String category)
            throws IOException {
        serve(exchange -> respond(exchange, status, "{\"message\":\"provider-private "
                + KEY + " " + CODE + " " + RECIPIENT + "\"}"));
        createSender(Duration.ofSeconds(3), Clock.fixed(NOW, ZoneOffset.UTC), 250);
        assertDeliveryFailure();
        assertThat(requests.get()).isOne();
        assertThat(warnings()).contains("outcome=" + category).doesNotContain("provider-private", KEY, CODE, RECIPIENT);
        assertThat(logEvents.list).allSatisfy(event -> assertThat(event.getThrowableProxy()).isNull());
    }

    @Test
    void neverFollowsRedirectOrSendsTheKeyToItsDestination() throws IOException {
        var redirected = new AtomicInteger();
        server.createContext("/other", exchange -> {
            redirected.incrementAndGet();
            exchange.close();
        });
        serve(exchange -> {
            exchange.getResponseHeaders().set("Location", endpoint.resolve("/other").toString());
            respond(exchange, 307, "");
        });
        createSender(Duration.ofSeconds(3), Clock.fixed(NOW, ZoneOffset.UTC), 250);
        assertDeliveryFailure();
        assertThat(requests.get()).isOne();
        assertThat(redirected.get()).isZero();
    }

    @Test
    void boundsTheTimeEvenWhenTheServerSendsHeadersAndStallsTheBody() throws IOException {
        var replyStarted = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        serve(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(201, 30);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            replyStarted.countDown();
            try {
                finish.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
        createSender(Duration.ofSeconds(1), Clock.fixed(NOW, ZoneOffset.UTC), 250);
        try {
            assertDeliveryFailure();
            assertThat(replyStarted.getCount()).isZero();
            assertThat(requests.get()).isOne();
            assertThat(warnings()).contains("outcome=timeout");
        } finally {
            finish.countDown();
        }
    }

    @Test
    void rejectsARefusedConnection() {
        server.start();
        server.stop(0);
        createSender(Duration.ofSeconds(2), Clock.fixed(NOW, ZoneOffset.UTC), 250);
        assertDeliveryFailure();
        assertThat(warnings()).contains("outcome=transport_error");
    }

    @Test
    void doesNotReplayAnAmbiguousSendAfterTheProviderReadsTheRequest() throws IOException {
        serve(exchange -> exchange.getRequestBody().readAllBytes());
        createSender(Duration.ofSeconds(3), Clock.fixed(NOW, ZoneOffset.UTC), 250);
        assertDeliveryFailure();
        assertThat(requests.get()).isOne();
    }

    @Test
    void deniesUnauthorizedRecipientsWithoutContactingTheProvider() throws IOException {
        serve(exchange -> respond(exchange, 201, "{\"messageId\":\"synthetic\"}"));
        createSender(Duration.ofSeconds(3), Clock.fixed(NOW, ZoneOffset.UTC), 250);
        assertThatThrownBy(() -> sender.sendVerificationCode("other@example.test", CODE, NOW))
                .isInstanceOf(ExternalServiceUnavailableException.class);
        assertThat(requests.get()).isZero();
    }

    @Test
    void allowsAnyValidGmailAddressUsingTheExactDomainPolicy() throws IOException {
        var captured = new java.util.concurrent.CompletableFuture<JsonNode>();
        serve(exchange -> {
            captured.complete(json.readTree(exchange.getRequestBody()));
            respond(exchange, 201, "{\"messageId\":\"synthetic\"}");
        });
        sender = new BrevoOtpEmailSender(json, Clock.fixed(NOW, ZoneOffset.UTC), endpoint,
                Duration.ofSeconds(1), Duration.ofSeconds(3), KEY, SENDER, "Ruta",
                new OtpEmailRecipientPolicy("", "gmail.com"), 250);

        sender.sendVerificationCode("User.Name+tag@GmAiL.CoM", CODE, NOW.plusSeconds(300));

        assertThat(captured.join().at("/to/0/email").asText()).isEqualTo("user.name+tag@gmail.com");
        assertThat(requests.get()).isOne();
    }

    @Test
    void rejectsMalformedOrMisleadingGmailRecipientsBeforeContactingTheProvider() throws IOException {
        serve(exchange -> respond(exchange, 201, "{\"messageId\":\"unexpected\"}"));
        sender = new BrevoOtpEmailSender(json, Clock.fixed(NOW, ZoneOffset.UTC), endpoint,
                Duration.ofSeconds(1), Duration.ofSeconds(3), KEY, SENDER, "Ruta",
                new OtpEmailRecipientPolicy("", "gmail.com"), 250);
        var invalidRecipients = java.util.List.of(
                "user@gmail.com.attacker.test",
                "user@mail.gmail.com",
                "user@gmail.com,attacker@example.test",
                "not-an-email",
                "user..name@gmail.com",
                "user@gmail.com" + (char) 13 + "Bcc:attacker@example.test"
        );

        for (String invalidRecipient : invalidRecipients) {
            assertThatThrownBy(() -> sender.sendVerificationCode(invalidRecipient, CODE, NOW))
                    .isInstanceOf(ExternalServiceUnavailableException.class);
        }
        assertThat(requests.get()).isZero();
    }

    @Test
    void countsFailedAttemptsTowardTheLocalRollingBudgetAndReopensAfter24Hours()
            throws IOException {
        serve(exchange -> respond(exchange, 429, "{}"));
        var clock = new MutableClock();
        createSender(Duration.ofSeconds(3), clock, 1);
        assertDeliveryFailure();
        assertDeliveryFailure();
        assertThat(requests.get()).isOne();
        assertThat(warnings()).contains("outcome=local_quota");
        clock.now = NOW.plus(Duration.ofHours(24));
        assertDeliveryFailure();
        assertThat(requests.get()).isEqualTo(2);
    }

    private void createSender(Duration timeout, Clock clock, int dailyLimit) {
        sender = new BrevoOtpEmailSender(json, clock, endpoint, Duration.ofSeconds(1), timeout,
                KEY, SENDER, "Ruta \"Fija\" ñ", RECIPIENT, dailyLimit);
    }

    private String warnings() {
        return logEvents.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    private void assertDeliveryFailure() {
        assertThatThrownBy(() -> sender.sendVerificationCode(RECIPIENT, CODE, NOW.plusSeconds(300)))
                .isInstanceOf(ExternalServiceUnavailableException.class)
                .hasNoCause()
                .satisfies(error -> {
                    var failure = (ExternalServiceUnavailableException) error;
                    assertThat(failure.getCode()).isEqualTo(ErrorCode.EMAIL_DELIVERY_FAILED);
                    assertThat(failure.getUserMessage())
                            .isEqualTo("No se pudo enviar el código de verificación. Inténtalo nuevamente más tarde.");
                });
    }

    private void serve(com.sun.net.httpserver.HttpHandler handler) {
        server.createContext("/v3/smtp/email", exchange -> {
            requests.incrementAndGet();
            try (exchange) {
                handler.handle(exchange);
            }
        });
        server.start();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private record Request(String method, String path, String contentType, String apiKey, JsonNode json) {}

    private static final class MutableClock extends Clock {
        private Instant now = NOW;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
