package pe.rutafija.identity.infrastructure;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OtpEmailRecipientPolicyTest {

    @Test
    void authorizesValidAddressesForAnExactCaseInsensitiveDomain() {
        var policy = new OtpEmailRecipientPolicy("", "GmAiL.CoM");

        assertThat(policy.authorizedRecipient("User.Name+tag@GMAIL.COM"))
                .isEqualTo("user.name+tag@gmail.com");
        assertThat(policy.allows("another.user@gmail.com")).isTrue();
    }

    @Test
    void preservesPreviouslyAuthorizedIndividualRecipients() {
        var policy = new OtpEmailRecipientPolicy("Legacy.User@Example.test", "gmail.com");

        assertThat(policy.authorizedRecipient("LEGACY.USER@example.test"))
                .isEqualTo("legacy.user@example.test");
        assertThat(policy.allows("new.user@example.test")).isFalse();
    }

    @Test
    void rejectsDeceptiveDomainsAndSubdomains() {
        var policy = new OtpEmailRecipientPolicy("", "gmail.com");

        assertThat(policy.allows("user@gmail.com.attacker.test")).isFalse();
        assertThat(policy.allows("user@mail.gmail.com")).isFalse();
        assertThat(policy.allows("user@notgmail.com")).isFalse();
    }

    @Test
    void failsClosedWhenBothAllowListsAreEmpty() {
        var policy = new OtpEmailRecipientPolicy("", "");

        assertThat(policy.allows("valid@gmail.com")).isFalse();
        assertThat(policy.allows("valid@example.test")).isFalse();
    }

    @Test
    void rejectsMultipleInvalidAndControlCharacterAddresses() {
        var policy = new OtpEmailRecipientPolicy("", "gmail.com");

        assertThat(policy.allows("one@gmail.com,two@gmail.com")).isFalse();
        assertThat(policy.allows("user@gmail.com" + (char) 10 + "Bcc:attacker@example.test")).isFalse();
        assertThat(policy.allows("user..name@gmail.com")).isFalse();
        assertThat(policy.allows("<User Name> user@gmail.com")).isFalse();
    }

    @Test
    void rejectsMalformedConfiguredAllowLists() {
        assertThatThrownBy(() -> new OtpEmailRecipientPolicy("not-an-email", "gmail.com"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new OtpEmailRecipientPolicy("user@example.test,user@example.test", ""))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new OtpEmailRecipientPolicy("", "gmail.com,"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new OtpEmailRecipientPolicy("", "gmail.com.attacker.test\n"))
                .isInstanceOf(IllegalStateException.class);
    }
}
