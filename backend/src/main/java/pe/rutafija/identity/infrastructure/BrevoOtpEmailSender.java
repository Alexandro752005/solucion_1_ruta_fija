package pe.rutafija.identity.infrastructure;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import pe.rutafija.identity.application.OtpEmailSender;
import pe.rutafija.shared.exception.ExternalServiceUnavailableException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

final class BrevoOtpEmailSender implements OtpEmailSender, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(BrevoOtpEmailSender.class);
    private static final Duration QUOTA_WINDOW = Duration.ofHours(24);
    private static final int MAX_RESPONSE_BYTES = 16 * 1024;

    private final ObjectMapper json;
    private final ObjectReader responseReader;
    private final Clock clock;
    private final URI endpoint;
    private final HttpClient client;
    private final Duration requestTimeout;
    private final String apiKey;
    private final Address sender;
    private final Set<String> allowedRecipients;
    private final int dailyLimit;
    private final Deque<Instant> attempts = new ArrayDeque<>();

    BrevoOtpEmailSender(ObjectMapper json, Clock clock, URI endpoint, Duration connectTimeout,
                       Duration requestTimeout, String apiKey, String senderEmail, String senderName,
                       String allowedRecipients, int dailyLimit) {
        if (apiKey.isBlank() || !apiKey.chars().allMatch(value -> value >= 33 && value <= 126)) {
            throw new IllegalStateException("Brevo OTP requires a valid API key configuration.");
        }
        if (!isSingleAddress(senderEmail)) {
            throw new IllegalStateException("Brevo OTP requires a valid sender email.");
        }
        if (dailyLimit < 1 || dailyLimit > 300) {
            throw new IllegalStateException("Invalid Brevo OTP attempt limit. Configure 1 to 300.");
        }

        this.json = json;
        this.responseReader = json.readerFor(JsonNode.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                      DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        this.clock = clock;
        this.endpoint = endpoint;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .build();
        this.requestTimeout = requestTimeout;
        this.apiKey = apiKey;
        this.sender = new Address(senderEmail, senderName.isBlank() ? null : senderName.strip());
        this.allowedRecipients = OtpEmailMessage.allowedRecipients(allowedRecipients);
        this.dailyLimit = dailyLimit;
    }

    @Override
    public void sendVerificationCode(String recipient, String code, Instant expiresAt) {
        String normalized = OtpEmailMessage.normalizeRecipient(recipient);
        if (!allowedRecipients.contains(normalized) || !isSingleAddress(normalized)) {
            throw OtpEmailMessage.deliveryUnavailable();
        }

        var message = new Message(sender, List.of(new Address(normalized, null)),
                OtpEmailMessage.SUBJECT, OtpEmailMessage.text(code, expiresAt));
        byte[] payload;
        try {
            payload = json.writeValueAsBytes(message);
        } catch (JsonProcessingException exception) {
            throw failed("serialization");
        }
        if (!reserveAttempt()) {
            throw failed("local_quota");
        }

        // A transport-level replay must never be able to read the OTP payload twice.
        var opened = new AtomicBoolean();
        var body = HttpRequest.BodyPublishers.ofInputStream(
                () -> opened.compareAndSet(false, true) ? new ByteArrayInputStream(payload) : null);
        var request = HttpRequest.newBuilder(endpoint)
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.fromPublisher(body, payload.length))
                .build();
        var pending = client.sendAsync(request, response -> response.statusCode() == 201
                ? new AcceptanceBody()
                : HttpResponse.BodySubscribers.replacing(new byte[0]));

        try {
            var response = pending.get(requestTimeout.toNanos(), TimeUnit.NANOSECONDS);
            if (response.statusCode() != 201) {
                throw failed(category(response.statusCode()));
            }
            JsonNode result = responseReader.readValue(response.body());
            JsonNode messageId = result == null ? null : result.get("messageId");
            if (messageId == null || !messageId.isTextual() || messageId.asText().isBlank()) {
                throw failed("invalid_response");
            }
            LOG.debug("OTP email provider=brevo outcome=accepted");
        } catch (TimeoutException exception) {
            pending.cancel(true);
            throw failed("timeout");
        } catch (InterruptedException exception) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw failed("interrupted");
        } catch (ExecutionException exception) {
            Throwable problem = exception.getCause();
            if (problem instanceof HttpTimeoutException) {
                throw failed("timeout");
            }
            throw failed(problem instanceof OversizedResponseException ? "invalid_response" : "transport_error");
        } catch (IOException exception) {
            throw failed("invalid_response");
        }
    }

    private synchronized boolean reserveAttempt() {
        Instant now = clock.instant();
        Instant cutoff = now.minus(QUOTA_WINDOW);
        while (!attempts.isEmpty() && !attempts.getFirst().isAfter(cutoff)) {
            attempts.removeFirst();
        }
        if (attempts.size() >= dailyLimit) {
            return false;
        }
        attempts.addLast(now);
        return true;
    }

    private static boolean isSingleAddress(String value) {
        try {
            var address = new InternetAddress(value, true);
            address.validate();
            return !address.isGroup() && value.equals(address.getAddress()) && address.getPersonal() == null;
        } catch (AddressException exception) {
            return false;
        }
    }

    private static String category(int status) {
        return switch (status) {
            case 400 -> "rejected";
            case 401, 403 -> "unauthorized";
            case 429 -> "provider_rate_limit";
            default -> status >= 500 && status <= 599 ? "provider_unavailable" : "unexpected_status";
        };
    }

    private static ExternalServiceUnavailableException failed(String category) {
        LOG.warn("OTP email provider=brevo outcome={}", category);
        return OtpEmailMessage.deliveryUnavailable();
    }

    @Override
    public void close() {
        client.shutdownNow();
    }

    private record Address(String email, @JsonInclude(JsonInclude.Include.NON_NULL) String name) {}
    private record Message(Address sender, List<Address> to, String subject, String textContent) {}

    private static final class OversizedResponseException extends IOException {}

    private static final class AcceptanceBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream content = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override
        public CompletableFuture<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - content.size()) {
                    result.completeExceptionally(new OversizedResponseException());
                    subscription.cancel();
                    return;
                }
                byte[] part = new byte[buffer.remaining()];
                buffer.get(part);
                content.writeBytes(part);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            result.complete(content.toByteArray());
        }
    }
}
