package pe.rutafija.identity.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;

@Configuration(proxyBeanMethods = false)
class OtpEmailConfiguration {
    private static final URI BREVO_ENDPOINT = URI.create("https://api.brevo.com/v3/smtp/email");

    OtpEmailConfiguration(@Value("${app.otp.email.provider:smtp}") String provider) {
        if (!"smtp".equals(provider) && !"brevo".equals(provider)) {
            throw new IllegalStateException("Invalid OTP email provider. Configure smtp or brevo.");
        }
    }

    @Bean
    OtpEmailRecipientPolicy otpEmailRecipientPolicy(
            @Value("${app.otp.email.allowed-recipients:}") String allowedRecipients,
            @Value("${app.otp.email.allowed-domains:}") String allowedDomains
    ) {
        return new OtpEmailRecipientPolicy(allowedRecipients, allowedDomains);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "app.otp.email.provider", havingValue = "brevo")
    BrevoOtpEmailSender brevoOtpEmailSender(
            ObjectMapper json,
            Clock clock,
            @Value("${app.otp.email.brevo.api-key:}") String apiKey,
            @Value("${app.otp.email.brevo.sender-email:}") String senderEmail,
            @Value("${app.otp.email.brevo.sender-name:}") String senderName,
            @Value("${app.otp.email.brevo.max-attempts-per-24h:250}") String maxAttempts,
            OtpEmailRecipientPolicy recipientPolicy
    ) {
        int dailyLimit;
        try {
            dailyLimit = Integer.parseInt(maxAttempts);
        } catch (NumberFormatException exception) {
            throw new IllegalStateException("Invalid Brevo OTP attempt limit. Configure 1 to 300.");
        }
        return new BrevoOtpEmailSender(json, clock, BREVO_ENDPOINT, Duration.ofSeconds(2),
                Duration.ofSeconds(5), apiKey, senderEmail, senderName, recipientPolicy, dailyLimit);
    }
}
