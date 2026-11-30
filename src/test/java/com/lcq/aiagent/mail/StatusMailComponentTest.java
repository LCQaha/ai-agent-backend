package com.lcq.aiagent.mail;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

@ActiveProfiles({"test", "test-mail"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class StatusMailComponentTest {

    @Autowired
    Environment environment;

    @MockitoBean
    JavaMailSender mailSender;

    @Test
    void applicationStartupSendsNoticeToConfiguredRecipient() {
        var sent = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender, timeout(5000)).send(sent.capture());

        var message = sent.getValue();
        assertThat(message.getFrom()).isEqualTo(environment.getRequiredProperty("spring.mail.username"));
        assertThat(message.getTo()).containsExactly(environment.getRequiredProperty("app.mail.startup.to"));
        assertThat(message.getSubject()).isEqualTo(environment.getRequiredProperty("app.mail.startup.subject"));
        assertThat(message.getText()).isEqualTo(environment.getRequiredProperty("app.mail.startup.body"));
    }
}
