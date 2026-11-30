package com.lcq.aiagent.kb.auth;

import static org.springframework.http.HttpStatus.*;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

@Service
@ConditionalOnProperty(name = "app.kb.enabled", havingValue = "true")
class EmailUploadAuthorization implements UploadAuthorization {
    private final SecureRandom random = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final JavaMailSender sender;
    private final String from;
    private final String developerEmail;

    EmailUploadAuthorization(JdbcTemplate jdbc, TransactionTemplate transactions, JavaMailSender sender,
                             @Value("${spring.mail.username}") String from,
                             @Value("${app.kb.authorization-email}") String developerEmail) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.sender = sender;
        this.from = from;
        this.developerEmail = developerEmail;
    }

    @Override
    public Challenge requestCode() {
        if (!StringUtils.hasText(from) || !StringUtils.hasText(developerEmail)) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "请先配置发件账号和开发者授权邮箱");
        }
        UUID challengeId = UUID.randomUUID();
        String code = String.format(Locale.ROOT, "%08d", random.nextInt(100_000_000));
        var issued = jdbc.query("""
                INSERT INTO public.kb_upload_challenge AS old
                    (slot, challenge_id, code_hash, issued_at, expires_at, attempts)
                VALUES (1, ?, ?, now(), now() + interval '5 minutes', 0)
                ON CONFLICT (slot) DO UPDATE SET challenge_id = excluded.challenge_id,
                    code_hash = excluded.code_hash, issued_at = excluded.issued_at,
                    expires_at = excluded.expires_at, attempts = 0
                WHERE old.issued_at <= now() - interval '60 seconds'
                RETURNING expires_at, issued_at + interval '60 seconds' AS resend_at
                """, (rs, n) -> new Challenge(challengeId, rs.getTimestamp("expires_at").toInstant(),
                        rs.getTimestamp("resend_at").toInstant()), challengeId, codeHash(challengeId, code));
        if (issued.isEmpty()) {
            throw new ResendCooldownException(cooldown().secondsLeft());
        }
        SimpleMailMessage mail = new SimpleMailMessage();
        mail.setFrom(from);
        mail.setTo(developerEmail);
        mail.setSubject("知识库上传验证码");
        mail.setText("验证码：" + code + "。5 分钟内有效。验证成功后可在 15 分钟内申请文件上传许可。");
        try {
            sender.send(mail);
        } catch (MailException ex) {
            jdbc.update("DELETE FROM public.kb_upload_challenge WHERE challenge_id = ?", challengeId);
            throw new ResponseStatusException(BAD_GATEWAY, "授权邮件发送失败，请检查 SMTP 配置后重试");
        }
        return issued.get(0);
    }

    @Override
    public Instant nextCodeAt() {
        return cooldown().resendAt();
    }

    private record Cooldown(Instant resendAt, int secondsLeft) {}

    private Cooldown cooldown() {
        return jdbc.query("""
                SELECT resend_at, ceil(extract(epoch FROM resend_at - now()))::int AS seconds_left
                FROM (SELECT issued_at + interval '60 seconds' AS resend_at
                      FROM public.kb_upload_challenge WHERE slot = 1) active
                WHERE resend_at > now()
                """, (rs, n) -> new Cooldown(rs.getTimestamp("resend_at").toInstant(), rs.getInt("seconds_left")))
                .stream().findFirst().orElse(new Cooldown(null, 0));
    }

    private static class ResendCooldownException extends ResponseStatusException {
        private final HttpHeaders headers = new HttpHeaders();

        ResendCooldownException(int secondsLeft) {
            super(TOO_MANY_REQUESTS, "验证码已发送，请稍后再试");
            headers.set(HttpHeaders.RETRY_AFTER, Integer.toString(secondsLeft));
        }

        @Override
        public HttpHeaders getHeaders() {
            return headers;
        }
    }

    @Override
    public Grant verify(UUID challengeId, String code) {
        Grant grant = transactions.execute(status -> {
            // UPDATE both serializes competing attempts and commits a failed guess.
            var hashes = jdbc.query("""
                    UPDATE public.kb_upload_challenge SET attempts = attempts + 1
                    WHERE challenge_id = ? AND expires_at > now() AND attempts < 5
                    RETURNING code_hash
                    """, (rs, row) -> rs.getBytes(1), challengeId);
            if (hashes.isEmpty() || !MessageDigest.isEqual(hashes.get(0), codeHash(challengeId, code))) {
                return null;
            }
            // Keep the issuance timestamp so verification does not reset the resend cooldown.
            jdbc.update("UPDATE public.kb_upload_challenge SET expires_at = now() WHERE challenge_id = ?", challengeId);
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            jdbc.update("DELETE FROM public.kb_upload_grant WHERE expires_at <= now()");
            var expires = jdbc.queryForObject("""
                    INSERT INTO public.kb_upload_grant (token_hash, expires_at)
                    VALUES (?, now() + interval '15 minutes') RETURNING expires_at
                    """, Timestamp.class, tokenHash(token));
            return new Grant(token, expires.toInstant());
        });
        if (grant == null) {
            throw new ResponseStatusException(UNAUTHORIZED, "验证码无效、已使用或已过期");
        }
        return grant;
    }

    @Override
    public Instant requireGrant(String bearerHeader) {
        if (bearerHeader == null || !bearerHeader.matches("Bearer [A-Za-z0-9_-]{43}")) {
            throw grantRequired();
        }
        return jdbc.query("""
                SELECT expires_at FROM public.kb_upload_grant
                WHERE token_hash = ? AND expires_at > now()
                """, (rs, row) -> rs.getTimestamp(1).toInstant(), tokenHash(bearerHeader.substring(7)))
                .stream().findFirst().orElseThrow(EmailUploadAuthorization::grantRequired);
    }

    private static ResponseStatusException grantRequired() {
        return new ResponseStatusException(UNAUTHORIZED, "上传授权已过期或无效，请重新验证邮箱");
    }

    private static byte[] codeHash(UUID id, String code) {
        var key = new PBEKeySpec(code.toCharArray(), id.toString().getBytes(StandardCharsets.US_ASCII), 120000, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(key).getEncoded();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        } finally {
            key.clearPassword();
        }
    }

    private static byte[] tokenHash(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
