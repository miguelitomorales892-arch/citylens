package com.citylens.auth;

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

/** 以纯文本发送邮箱验证码，邮件中不附带用户资料、会话令牌或登录链接。 */
@Component
public class SmtpVerificationSender implements VerificationSender {
  private final Optional<JavaMailSender> sender;
  private final String from;

  // 未设置 spring.mail.host 时，Boot 默认不会创建邮件客户端。保留手机登录等原有功能，
  // 只在实际请求发信时返回明确失败。发件人由运行环境提供，允许邮件账号与发件地址不同。
  public SmtpVerificationSender(
      Optional<JavaMailSender> sender, @Value("${citylens.mail.from:}") String from) {
    this.sender = sender;
    this.from = from;
  }

  @Override
  public void send(String email, String code) {
    if (sender.isEmpty() || from.isBlank()) {
      throw new IllegalStateException("邮箱验证码服务尚未配置");
    }
    try {
      // 一个验证码只能投递到一个邮箱。严格校验地址，拒绝把逗号分隔的收件人列表或换行
      // 拼入邮件头。这里保留边界检查，即使将来增加调用入口也不能把验证码转发给第三人。
      SimpleMailMessage message = new SimpleMailMessage();
      message.setFrom(singleAddress(from));
      message.setTo(singleAddress(email));
      message.setSubject("觅城邮箱验证码");
      message.setText("您的验证码为 " + code + "，请在有效期内使用。请勿向他人透露。");
      sender.get().send(message);
    } catch (AddressException | MailException failure) {
      // 邮件异常可能带有收件地址、服务器应答或投递失败的邮件。全局异常处理会打印堆栈，
      // 因此只传递脱敏提示，不把底层异常或邮件正文写到日志和 HTTP 响应。
      throw new IllegalStateException("验证码邮件发送失败");
    }
  }

  private String singleAddress(String value) throws AddressException {
    if (value == null || value.contains("\r") || value.contains("\n")) {
      throw new AddressException();
    }
    InternetAddress address = new InternetAddress(value, true);
    if (!value.equals(address.getAddress()) || address.isGroup()) {
      throw new AddressException();
    }
    return value;
  }
}
