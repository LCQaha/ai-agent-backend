package com.lcq.aiagent.kb.auth;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EmailUploadAuthorizationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "KB_AUTH_TEST_JDBC_URL", matches = ".+")
    void freshBrowserOnlySeesCooldownAndIssuedChallengeRemainsVerifiable() throws Exception {
        var dataSource = new DriverManagerDataSource(System.getenv("KB_AUTH_TEST_JDBC_URL"));
        var jdbc = new JdbcTemplate(dataSource);
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var mail = mock(JavaMailSender.class);
        var authorization = new EmailUploadAuthorization(jdbc, transactions, mail, "test@example.org", "admin@example.org");
        String schema = new ClassPathResource("db/kb-auth.sql").getContentAsString(StandardCharsets.UTF_8);

        transactions.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            assertEquals("kb_auth_test", jdbc.queryForObject("select current_database()", String.class));
            jdbc.execute(schema);
            assertNull(authorization.nextCodeAt());
            var issued = authorization.requestCode();
            assertEquals(Duration.ofMinutes(4), Duration.between(issued.resendAt(), issued.expiresAt()));
            assertEquals(issued.resendAt(), authorization.nextCodeAt());

            // Advance the resend window without sleeping or changing the saved challenge.
            jdbc.update("UPDATE public.kb_upload_challenge SET issued_at = issued_at - interval '23 seconds'");
            var throttled = assertThrows(ResponseStatusException.class, authorization::requestCode);
            assertEquals(HttpStatus.TOO_MANY_REQUESTS, throttled.getStatusCode());
            assertEquals("37", throttled.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));

            var message = ArgumentCaptor.forClass(SimpleMailMessage.class);
            verify(mail).send(message.capture());
            String receivedCode = message.getValue().getText().split("验证码：")[1].substring(0, 8);
            assertThrows(ResponseStatusException.class, () -> authorization.verify(UUID.randomUUID(), receivedCode));
            var grant = authorization.verify(issued.challengeId(), receivedCode);
            assertEquals(grant.expiresAt(), authorization.requireGrant("Bearer " + grant.token()));
            assertThrows(ResponseStatusException.class, () -> authorization.verify(issued.challengeId(), receivedCode));
            assertEquals(issued.resendAt().minusSeconds(23), authorization.nextCodeAt());

            jdbc.update("UPDATE public.kb_upload_challenge SET issued_at = issued_at - interval '37 seconds'");
            assertNull(authorization.nextCodeAt());
            assertNotEquals(issued.challengeId(), authorization.requestCode().challengeId());
        });
    }
}
