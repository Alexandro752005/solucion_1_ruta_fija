package pe.rutafija.identity.infrastructure;

import pe.rutafija.shared.exception.ErrorCode;
import pe.rutafija.shared.exception.ExternalServiceUnavailableException;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

final class OtpEmailMessage {
    static final String SUBJECT = "Código de verificación de Ruta Fija";
    private static final DateTimeFormatter EXPIRY_FORMAT = DateTimeFormatter
            .ofPattern("HH:mm 'hora de Lima'")
            .withZone(ZoneId.of("America/Lima"));

    private OtpEmailMessage() {}

    static String text(String code, Instant expiresAt) {
        return "Tu código de verificación es: " + code
                + "\n\nVence a las " + EXPIRY_FORMAT.format(expiresAt)
                + ". Si no solicitaste este código, puedes ignorar este mensaje.";
    }

    static ExternalServiceUnavailableException deliveryUnavailable() {
        return new ExternalServiceUnavailableException(
                ErrorCode.EMAIL_DELIVERY_FAILED,
                "No se pudo enviar el código de verificación. Inténtalo nuevamente más tarde."
        );
    }
}
