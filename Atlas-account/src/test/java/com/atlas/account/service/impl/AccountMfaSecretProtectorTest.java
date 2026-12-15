package com.atlas.account.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Nested;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class AccountMfaSecretProtectorTest {
    private static final String ENCRYPTION_KEY = Base64.getEncoder().encodeToString(new byte[32]);

    @Test
    void encryptsAndDecryptsWithConfiguredKey() {
        AccountMfaSecretProtector protector = new AccountMfaSecretProtector(ENCRYPTION_KEY);

        String encrypted = protector.encrypt("BASE32SECRET");

        assertNotEquals("BASE32SECRET", encrypted);
        assertEquals("BASE32SECRET", protector.decrypt(encrypted));
    }

    @Test
    void rejectsMissingOrInvalidKeyWhenEncryptionIsRequested() {
        AccountMfaSecretProtector protector = new AccountMfaSecretProtector("");

        assertThrows(IllegalStateException.class, () -> protector.encrypt("BASE32SECRET"));
    }

    @Test
    void rejectsWrongKeyAndTamperedCiphertext() {
        AccountMfaSecretProtector protector = new AccountMfaSecretProtector(ENCRYPTION_KEY);
        String encrypted = protector.encrypt("BASE32SECRET");
        byte[] differentKey = new byte[32];
        differentKey[0] = 1;
        AccountMfaSecretProtector wrongKey = new AccountMfaSecretProtector(
                Base64.getEncoder().encodeToString(differentKey));
        byte[] tamperedBytes = Base64.getDecoder().decode(encrypted);
        tamperedBytes[tamperedBytes.length - 1] ^= 1;
        String tampered = Base64.getEncoder().encodeToString(tamperedBytes);

        assertThrows(IllegalStateException.class, () -> wrongKey.decrypt(encrypted));
        assertThrows(IllegalStateException.class, () -> protector.decrypt(tampered));
        assertThrows(IllegalArgumentException.class, () -> protector.decrypt("not-base64!"));
    }

    @Nested
    static class SmtpAccountEmailSenderTest {

        @Test
        void rejectsPlainHttpActionEndpointsOutsideLoopback() {
            JavaMailSender mailSender = mock(JavaMailSender.class);

            assertThrows(IllegalArgumentException.class, () -> new AccountEmailSenderImpl(
                    mailSender, "no-reply@example.com", "http://accounts.example.com"));
        }

        @Test
        void allowsLoopbackHttpAndSendsActionInstructionsToConfiguredSecureOrigin() {
            JavaMailSender mailSender = mock(JavaMailSender.class);
            AccountEmailSenderImpl localSender = new AccountEmailSenderImpl(
                    mailSender, "no-reply@localhost", "http://127.0.0.1:8080/");
            AccountEmailSenderImpl secureSender = new AccountEmailSenderImpl(
                    mailSender, "no-reply@example.com", "https://accounts.example.com/");

            localSender.sendVerification("buyer@example.com", "local-token");
            secureSender.sendPasswordReset("buyer@example.com", "reset-token");

            ArgumentCaptor<SimpleMailMessage> messages = ArgumentCaptor.forClass(SimpleMailMessage.class);
            verify(mailSender, times(2)).send(messages.capture());
            assertThat(messages.getAllValues().get(0).getText())
                    .contains("http://127.0.0.1:8080/api/auth/verify-email")
                    .contains("local-token");
            assertThat(messages.getAllValues().get(1).getText())
                    .contains("https://accounts.example.com/api/auth/password-reset/confirm")
                    .contains("reset-token");
        }

    }
}