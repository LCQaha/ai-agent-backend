package com.lcq.aiagent.mail;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.TaskExecutor;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Slf4j
@Component
public class StatusMailComponent {

    private final JavaMailSender mailSender;
    private final TaskExecutor executor;

    @Value("${spring.mail.username}")
    private String from;

    @Value("${app.mail.startup.to}")
    private String recipient;

    @Value("${app.mail.startup.subject}")
    private String subject;

    @Value("${app.mail.startup.body}")
    private String body;

    public StatusMailComponent(JavaMailSender mailSender,
                               @Qualifier("applicationTaskExecutor") TaskExecutor executor) {
        this.mailSender = mailSender;
        this.executor = executor;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (StringUtils.hasText(recipient)) {
            executor.execute(this::sendStartupNotice);
        }
    }

    private void sendStartupNotice() {
        if (!StringUtils.hasText(from)) {
            log.warn("启动通知未发送，请配置 MAIL_USERNAME");
            return;
        }
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(recipient.trim());
        message.setSubject(subject);
        message.setText(body);
        try {
            mailSender.send(message);
            log.info("启动通知已提交到邮件服务器");
        } catch (MailException ex) {
            log.warn("启动通知邮件发送失败", ex);
        }
    }
}
