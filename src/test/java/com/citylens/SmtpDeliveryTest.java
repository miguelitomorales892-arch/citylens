package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.citylens.auth.SmtpVerificationSender;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import jakarta.mail.internet.MimeMessage;
import java.security.SecureRandom;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

class SmtpDeliveryTest {
  private static final String FROM = "sender@example.test";
  private static final String TO = "reader@example.test";

  @Test
  void deliversOneMessageOverLoopbackSmtp() throws Exception {
    // 只启动本机回环 SMTP，端口由系统分配。测试独立创建客户端，即使开发机已有外部
    // 邮件账号也不会使用该账号投递。GreenMail 在内存中接收并解析实际的 SMTP 报文。
    GreenMail inbox = new GreenMail(new ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_SMTP));
    inbox.start();
    try {
      JavaMailSenderImpl client = new JavaMailSenderImpl();
      client.setHost("127.0.0.1");
      client.setPort(inbox.getSmtp().getPort());
      client.setDefaultEncoding("UTF-8");
      client.getJavaMailProperties().setProperty("mail.smtp.connectiontimeout", "5000");
      client.getJavaMailProperties().setProperty("mail.smtp.timeout", "5000");
      client.getJavaMailProperties().setProperty("mail.smtp.writetimeout", "5000");
      String code = Integer.toString(100000 + new SecureRandom().nextInt(900000));
      new SmtpVerificationSender(Optional.of(client), FROM).send(TO, code);

      // 断言真实收件结果，不能把“发送方法返回”当作收件成功。只比较正文是否包含验证码，
      // 即便断言失败，也不把完整邮件正文或随机验证码写入测试报告。
      assertTrue(inbox.waitForIncomingEmail(5000, 1));
      MimeMessage[] received = inbox.getReceivedMessages();
      assertEquals(1, received.length);
      MimeMessage mail = received[0];
      assertEquals(FROM, mail.getFrom()[0].toString());
      assertEquals(1, mail.getAllRecipients().length);
      assertEquals(TO, mail.getAllRecipients()[0].toString());
      assertEquals("觅城邮箱验证码", mail.getSubject());
      assertTrue(mail.getContent().toString().contains(code));
    } finally {
      inbox.stop();
    }
  }

  @Test
  void rejectsMissingConfigurationAndMultipleRecipientsBeforeSending() {
    // 未开启邮件功能时允许应用启动。缺少客户端或发件人时均应明确失败，不能回退到日志发码。
    JavaMailSender client = mock(JavaMailSender.class);
    SmtpVerificationSender disabled = new SmtpVerificationSender(Optional.empty(), FROM);
    SmtpVerificationSender noFrom = new SmtpVerificationSender(Optional.of(client), "");
    SmtpVerificationSender sender = new SmtpVerificationSender(Optional.of(client), FROM);
    assertThrows(IllegalStateException.class, () -> disabled.send(TO, "unused"));
    assertThrows(IllegalStateException.class, () -> noFrom.send(TO, "unused"));
    assertThrows(IllegalStateException.class, () -> sender.send(TO + "," + FROM, "unused"));
    assertThrows(IllegalStateException.class, () -> sender.send(TO + "\r\nCc: " + FROM, "unused"));
    verifyNoInteractions(client);
  }

  @Test
  void hidesSmtpDiagnosticsFromTheExceptionChain() {
    // 伪造一条含敏感信息的通道异常。上层只能收到固定提示，记录整个异常链也不会泄露原文。
    JavaMailSender client = mock(JavaMailSender.class);
    doThrow(new MailSendException("sensitive provider response"))
        .when(client)
        .send(any(SimpleMailMessage.class));
    SmtpVerificationSender sender = new SmtpVerificationSender(Optional.of(client), FROM);
    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> sender.send(TO, "unused"));
    assertEquals("验证码邮件发送失败", failure.getMessage());
    assertNull(failure.getCause());
  }
}
