package pe.rutafija.identity.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import pe.rutafija.identity.application.OtpEmailSender;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;

class OtpEmailConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(OtpEmailConfiguration.class, SmtpOtpEmailSender.class)
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean(Clock.class, Clock::systemUTC);

    @Test
    void bindsDomainAndLegacyRecipientAllowListsIntoTheSharedPolicy() {
        context.withPropertyValues(
                "app.otp.email.allowed-domains=gmail.com",
                "app.otp.email.allowed-recipients=legacy@example.test"
        ).run(result -> {
            assertThat(result).hasSingleBean(OtpEmailRecipientPolicy.class);
            var policy = result.getBean(OtpEmailRecipientPolicy.class);
            assertThat(policy.allows("any.user@gmail.com")).isTrue();
            assertThat(policy.allows("legacy@example.test")).isTrue();
            assertThat(policy.allows("other@example.test")).isFalse();
        });
    }

    @Test
    void rejectsMalformedAllowlistConfigurationAtStartup() {
        context.withPropertyValues("app.otp.email.allowed-domains=gmail.com,").run(result ->
                assertThat(result.getStartupFailure()).hasRootCauseMessage(
                        "Invalid OTP email recipient authorization configuration."));
    }

    @Test
    void defaultsToExistingSmtpBeanWithoutBrevoCredentials() {
        assertSmtp(context);
    }

    @Test
    void explicitlySelectsSmtp() {
        assertSmtp(context.withPropertyValues("app.otp.email.provider=smtp"));
    }

    @Test
    void selectsOnlyBrevo() {
        brevo().run(result -> {
            assertThat(result).hasSingleBean(OtpEmailSender.class);
            assertThat(result).hasSingleBean(BrevoOtpEmailSender.class);
            assertThat(result).doesNotHaveBean(SmtpOtpEmailSender.class);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "unknown", "BREVO", "SMTP"})
    void rejectsUnknownOrNonCanonicalProviders(String provider) {
        context.withPropertyValues("app.otp.email.provider=" + provider).run(result ->
                assertThat(result.getStartupFailure()).hasRootCauseMessage(
                        "Invalid OTP email provider. Configure smtp or brevo."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"app.otp.email.brevo.api-key=", "app.otp.email.brevo.api-key=invalid key",
            "app.otp.email.brevo.sender-email=", "app.otp.email.brevo.sender-email=not-an-email",
            "app.otp.email.brevo.max-attempts-per-24h=301",
            "app.otp.email.brevo.max-attempts-per-24h=not-a-number"})
    void rejectsIncompleteOrInvalidBrevoConfiguration(String property) {
        brevo().withPropertyValues(property).run(result -> {
            assertThat(result).hasFailed();
            assertThat(result.getStartupFailure()).hasStackTraceContaining("Brevo OTP");
        });
    }

    private ApplicationContextRunner brevo() {
        return context.withPropertyValues("app.otp.email.provider=brevo",
                "app.otp.email.brevo.api-key=synthetic-key",
                "app.otp.email.brevo.sender-email=sender@example.test");
    }

    private void assertSmtp(ApplicationContextRunner runner) {
        runner.run(result -> {
            assertThat(result).hasSingleBean(OtpEmailSender.class);
            assertThat(result).hasBean("smtpOtpEmailSender");
            assertThat(result).hasSingleBean(SmtpOtpEmailSender.class);
            assertThat(result).doesNotHaveBean(BrevoOtpEmailSender.class);
        });
    }
}
