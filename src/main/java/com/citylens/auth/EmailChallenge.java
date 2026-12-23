package com.citylens.auth;

import cn.hutool.crypto.digest.DigestUtil;
import com.citylens.config.LoginRedis;
import com.citylens.config.LoginRedis.Step;
import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** 用途由登录或绑定接口确定。绑定码还必须属于申请时登录的用户，防止跨账号使用。 */
@Component
public class EmailChallenge {
  private static final SecureRandom RANDOM = new SecureRandom();
  // 只接受一个常规 ASCII 地址。排除地址列表、换行和显示名称，支持常见的点号和加号别名。
  private static final Pattern ADDRESS =
      Pattern.compile(
          "[a-z0-9_+%-]+(?:\\.[a-z0-9_+%-]+)*@"
              + "(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}");
  private final LoginRedis redis;
  private final VerificationSender sender;

  public EmailChallenge(LoginRedis redis, VerificationSender sender) {
    this.redis = redis;
    this.sender = sender;
  }

  public static String normalize(String raw) {
    if (raw == null || raw.length() > 254) {
      return null;
    }
    String address = raw.trim().toLowerCase(Locale.ROOT);
    return address.indexOf('@') <= 64 && ADDRESS.matcher(address).matches() ? address : null;
  }

  // 用户主键为正数，0 只用于未登录的登录请求。使用同一套键生成逻辑防止写入和校验走不同库。
  private boolean execute(String action, String email, long owner, String code) {
    String suffix = (owner == 0 ? "LOGIN:" : "BIND:") + email;
    String digest = DigestUtil.sha256Hex(suffix + ":" + owner + ":" + code);
    Step step =
        switch (action) {
          case "issue" -> Step.EMAIL_ISSUE;
          case "verify" -> Step.EMAIL_VERIFY;
          case "cancel" -> Step.EMAIL_CANCEL;
          default -> throw new IllegalArgumentException("unknown challenge operation");
        };
    long result =
        redis.execute(
            step,
            List.of("email:code:" + suffix, "email:cooldown:" + suffix),
            action,
            Long.toString(owner),
            digest);
    // 极少数情况下新旧随机码恰好相同，不能把仍可使用的旧数字再次寄出。
    if (result == -1) {
      throw new IllegalStateException("请重新申请验证码");
    }
    return result == 1;
  }

  /** 先抢发信名额，避免多实例并发发送。SMTP 失败后撤销本次验证码，同时保留限流窗口。 */
  public boolean issue(String email, long owner) {
    String code = String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
    if (!execute("issue", email, owner, code)) {
      return false;
    }
    try {
      sender.send(email, code);
      return true;
    } catch (RuntimeException failure) {
      execute("cancel", email, owner, code);
      throw new IllegalStateException("邮件发送失败，请稍后再试");
    }
  }

  public boolean consume(String email, long owner, String code) {
    return code != null && code.matches("[0-9]{6}") && execute("verify", email, owner, code);
  }
}
