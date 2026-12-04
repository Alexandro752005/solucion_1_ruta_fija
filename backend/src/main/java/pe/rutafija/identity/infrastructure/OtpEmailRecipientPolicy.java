package pe.rutafija.identity.infrastructure;

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Shared fail-closed recipient authorization for the configured OTP email providers. */
final class OtpEmailRecipientPolicy {
    private static final Pattern ADDRESS = Pattern.compile(
            "^[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(?:\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*@"
                    + "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
                    + "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$");
    private static final Pattern DOMAIN = Pattern.compile(
            "^(?=.{1,253}$)[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
                    + "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$");

    private final Set<String> allowedRecipients;
    private final Set<String> allowedDomains;

    OtpEmailRecipientPolicy(String configuredRecipients, String configuredDomains) {
        this.allowedRecipients = parseRecipients(configuredRecipients);
        this.allowedDomains = parseDomains(configuredDomains);
    }

    /** Returns a canonical address only when exactly one valid recipient is authorized. */
    String authorizedRecipient(String recipient) {
        String normalized = normalizeValidAddress(recipient);
        if (normalized == null) {
            return null;
        }
        String domain = normalized.substring(normalized.lastIndexOf('@') + 1);
        return allowedRecipients.contains(normalized) || allowedDomains.contains(domain)
                ? normalized
                : null;
    }

    boolean allows(String recipient) {
        return authorizedRecipient(recipient) != null;
    }

    static String normalizeValidAddress(String rawAddress) {
        if (rawAddress == null || rawAddress.isEmpty()
                || rawAddress.length() > 254
                || rawAddress.chars().anyMatch(Character::isISOControl)
                || !rawAddress.equals(rawAddress.strip())
                || !ADDRESS.matcher(rawAddress).matches()) {
            return null;
        }
        int separator = rawAddress.indexOf('@');
        if (separator < 1 || separator > 64) {
            return null;
        }
        try {
            InternetAddress address = new InternetAddress(rawAddress, true);
            address.validate();
            if (address.isGroup() || address.getPersonal() != null
                    || !rawAddress.equals(address.getAddress())) {
                return null;
            }
        } catch (AddressException exception) {
            return null;
        }
        return rawAddress.toLowerCase(Locale.ROOT);
    }

    private static Set<String> parseRecipients(String configuredRecipients) {
        if (configuredRecipients == null || configuredRecipients.isBlank()) {
            return Set.of();
        }
        String[] recipients = configuredRecipients.split(",", -1);
        List<String> parsed = Arrays.stream(recipients)
                .map(OtpEmailRecipientPolicy::normalizeValidAddress)
                .toList();
        if (parsed.stream().anyMatch(java.util.Objects::isNull)) {
            throw invalidConfiguration();
        }
        Set<String> normalized = Set.copyOf(parsed);
        if (normalized.size() != recipients.length) {
            throw invalidConfiguration();
        }
        return normalized;
    }

    private static Set<String> parseDomains(String configuredDomains) {
        if (configuredDomains == null || configuredDomains.isBlank()) {
            return Set.of();
        }
        String[] domains = configuredDomains.split(",", -1);
        Set<String> normalized = Arrays.stream(domains)
                .map(domain -> domain.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
        if (normalized.size() != domains.length
                || Arrays.stream(domains).anyMatch(domain -> !DOMAIN.matcher(domain).matches())) {
            throw invalidConfiguration();
        }
        return normalized;
    }

    private static IllegalStateException invalidConfiguration() {
        return new IllegalStateException("Invalid OTP email recipient authorization configuration.");
    }
}
