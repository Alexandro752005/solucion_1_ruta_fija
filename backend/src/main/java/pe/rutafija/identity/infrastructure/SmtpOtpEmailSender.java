package pe.rutafija.identity.infrastructure;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import pe.rutafija.identity.application.OtpEmailSender;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

@Component
@ConditionalOnProperty(name = "app.otp.email.provider", havingValue = "smtp", matchIfMissing = true)
public class SmtpOtpEmailSender implements OtpEmailSender {

    private final ObjectProvider<JavaMailSender> mailSenderProvider;
    private final String username;
    private final String password;
    private final String allowedSender;
    private final OtpEmailRecipientPolicy recipientPolicy;

    public SmtpOtpEmailSender(
            ObjectProvider<JavaMailSender> mailSenderProvider,
            @Value("${spring.mail.username:}") String username,
            @Value("${spring.mail.password:}") String password,
            @Value("${app.otp.email.allowed-sender:}") String allowedSender,
            OtpEmailRecipientPolicy recipientPolicy
    ) {
        this.mailSenderProvider = mailSenderProvider;
        this.username = username;
        this.password = password;
        this.allowedSender = allowedSender;
        this.recipientPolicy = recipientPolicy;
    }

    @Override
    public void sendVerificationCode(String recipient, String code, Instant expiresAt) {
        String authorizedRecipient = recipientPolicy.authorizedRecipient(recipient);
        if (authorizedRecipient == null
                || username.isBlank()
                || password.isBlank()
                || !username.equalsIgnoreCase(allowedSender.strip())) {
            throw OtpEmailMessage.deliveryUnavailable();
        }
        JavaMailSender mailSender = mailSenderProvider.getIfAvailable();
        if (mailSender == null) {
            throw OtpEmailMessage.deliveryUnavailable();
        }
        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, false, StandardCharsets.UTF_8.name());
            helper.setFrom(username);
            helper.setTo(authorizedRecipient);
            helper.setSubject(OtpEmailMessage.SUBJECT);
            helper.setText(OtpEmailMessage.text(code, expiresAt), false);
            mailSender.send(message);
        } catch (MessagingException | MailException exception) {
            // Keep provider details, message bodies, and credentials out of application logs.
            throw OtpEmailMessage.deliveryUnavailable();
        }
    }
}
