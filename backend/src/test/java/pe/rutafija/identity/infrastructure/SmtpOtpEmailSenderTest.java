package pe.rutafija.identity.infrastructure;

import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.javamail.JavaMailSender;
import pe.rutafija.identity.application.OtpEmailSender;
import pe.rutafija.shared.exception.ExternalServiceUnavailableException;

import java.time.Instant;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SmtpOtpEmailSenderTest {

    private static final String SENDER = "sender@rutafija.test";
    private static final String AUTHORIZED_RECIPIENT = "recipient@rutafija.test";
    private static final String SECRET = "application-password-must-not-leak";

    @Test
    void sendsPlainOtpOnlyToTheConfiguredAuthorizedRecipient() throws Exception {
        JavaMailSender javaMailSender = mock(JavaMailSender.class);
        MimeMessage mimeMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(javaMailSender.createMimeMessage()).thenReturn(mimeMessage);
        OtpEmailSender sender = sender(javaMailSender, SENDER, AUTHORIZED_RECIPIENT);

        sender.sendVerificationCode(
                AUTHORIZED_RECIPIENT,
                "012345",
                Instant.parse("2026-10-14T17:05:00Z")
        );

        verify(javaMailSender).send(mimeMessage);
        assertThat(((InternetAddress) mimeMessage.getFrom()[0]).getAddress()).isEqualTo(SENDER);
        assertThat(((InternetAddress) mimeMessage.getRecipients(Message.RecipientType.TO)[0]).getAddress())
                .isEqualTo(AUTHORIZED_RECIPIENT);
        assertThat(mimeMessage.getSubject()).contains("verificación");
        assertThat(mimeMessage.getContent().toString()).contains("012345");
    }

    @Test
    void allowsAnyValidGmailAddressUsingTheExactDomainPolicy() throws Exception {
        JavaMailSender javaMailSender = mock(JavaMailSender.class);
        MimeMessage mimeMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(javaMailSender.createMimeMessage()).thenReturn(mimeMessage);
        OtpEmailSender sender = sender(javaMailSender, SENDER, "", "gmail.com");

        sender.sendVerificationCode("User.Name+tag@GmAiL.CoM", "012345", Instant.parse("2026-10-14T17:05:00Z"));

        verify(javaMailSender).send(mimeMessage);
        assertThat(((InternetAddress) mimeMessage.getRecipients(Message.RecipientType.TO)[0]).getAddress())
                .isEqualTo("user.name+tag@gmail.com");
    }

    @Test
    void rejectsMalformedOrMisleadingGmailRecipientsBeforeContactingSmtp() {
        JavaMailSender javaMailSender = mock(JavaMailSender.class);
        OtpEmailSender sender = sender(javaMailSender, SENDER, "", "gmail.com");
        var invalidRecipients = java.util.List.of(
                "user@gmail.com.attacker.test",
                "user@mail.gmail.com",
                "user@gmail.com,attacker@example.test",
                "not-an-email",
                "user..name@gmail.com",
                "user@gmail.com" + (char) 13 + "Bcc:attacker@example.test"
        );

        for (String invalidRecipient : invalidRecipients) {
            assertThatThrownBy(() -> sender.sendVerificationCode(invalidRecipient, "012345",
                    Instant.parse("2026-10-14T17:05:00Z")))
                    .isInstanceOf(ExternalServiceUnavailableException.class);
        }
        verifyNoInteractions(javaMailSender);
    }

    @Test
    void rejectsEveryRecipientOutsideTheExplicitLocalPilotAllowlist() {
        JavaMailSender javaMailSender = mock(JavaMailSender.class);
        OtpEmailSender sender = sender(javaMailSender, SENDER, AUTHORIZED_RECIPIENT);

        assertThatThrownBy(() -> sender.sendVerificationCode(
                "another-recipient@example.com",
                "012345",
                Instant.parse("2026-10-14T17:05:00Z")
        ))
                .isInstanceOf(ExternalServiceUnavailableException.class)
                .hasMessage("External service unavailable");

        verifyNoInteractions(javaMailSender);
    }

    @Test
    void hidesProviderAuthenticationDetailsFromTheCaller() throws Exception {
        JavaMailSender javaMailSender = mock(JavaMailSender.class);
        MimeMessage mimeMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(javaMailSender.createMimeMessage()).thenReturn(mimeMessage);
        doThrow(new MailAuthenticationException("SMTP rejected " + SECRET))
                .when(javaMailSender)
                .send(mimeMessage);
        OtpEmailSender sender = sender(javaMailSender, SENDER, AUTHORIZED_RECIPIENT);

        assertThatThrownBy(() -> sender.sendVerificationCode(
                AUTHORIZED_RECIPIENT,
                "012345",
                Instant.parse("2026-10-14T17:05:00Z")
        ))
                .isInstanceOf(ExternalServiceUnavailableException.class)
                .hasMessage("External service unavailable")
                .hasNoCause()
                .hasNoSuppressedExceptions();
    }

    @Test
    void rejectsAConfiguredSenderOutsideTheApprovedPilotAccount() {
        JavaMailSender javaMailSender = mock(JavaMailSender.class);
        OtpEmailSender sender = sender(
                javaMailSender,
                "other-account@rutafija.test",
                AUTHORIZED_RECIPIENT
        );

        assertThatThrownBy(() -> sender.sendVerificationCode(
                AUTHORIZED_RECIPIENT,
                "012345",
                Instant.parse("2026-10-14T17:05:00Z")
        ))
                .isInstanceOf(ExternalServiceUnavailableException.class)
                .hasMessage("External service unavailable");

        verifyNoInteractions(javaMailSender);
    }

    @ParameterizedTest
    @ValueSource(strings = {"username", "password", "sender"})
    void rejectsMissingCredentialsOrSenderBeforeContactingSmtp(String missing) {
        JavaMailSender javaMailSender = mock(JavaMailSender.class);
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("mailSender", javaMailSender);
        var sender = new SmtpOtpEmailSender(beans.getBeanProvider(JavaMailSender.class),
                missing.equals("username") ? "" : SENDER,
                missing.equals("password") ? "" : SECRET,
                missing.equals("sender") ? "" : SENDER,
                new OtpEmailRecipientPolicy(AUTHORIZED_RECIPIENT, ""));

        assertThatThrownBy(() -> sender.sendVerificationCode(AUTHORIZED_RECIPIENT, "012345",
                Instant.parse("2026-10-14T17:05:00Z")))
                .isInstanceOf(ExternalServiceUnavailableException.class);
        verifyNoInteractions(javaMailSender);
    }

    private OtpEmailSender sender(
            JavaMailSender javaMailSender,
            String configuredSender,
            String recipients
    ) {
        return sender(javaMailSender, configuredSender, recipients, "");
    }

    private OtpEmailSender sender(
            JavaMailSender javaMailSender,
            String configuredSender,
            String recipients,
            String domains
    ) {
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("mailSender", javaMailSender);
        ObjectProvider<JavaMailSender> provider = beanFactory.getBeanProvider(JavaMailSender.class);
        return new SmtpOtpEmailSender(provider, configuredSender, SECRET, SENDER,
                new OtpEmailRecipientPolicy(recipients, domains));
    }
}
