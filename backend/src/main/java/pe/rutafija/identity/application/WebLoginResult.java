package pe.rutafija.identity.application;

public record WebLoginResult(IssuedSession session, EmailOtpTicket verification, AdaptiveAdminLogin.Delivery delivery) {

    public WebLoginResult(IssuedSession session, EmailOtpTicket verification) {
        this(session, verification, null);
    }

    public boolean requiresEmailVerification() {
        return verification != null;
    }
}
