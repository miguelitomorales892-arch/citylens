package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.alipay.api.internal.util.AlipaySignature;
import com.citylens.payment.AlipaySandboxClient;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 使用支付宝官方 SDK 离线验证收银台链接及通知参数，不发起网关请求。 */
class AlipaySandboxClientTest {
  private static final String APP = "2000010100000001";
  private static final String NOTIFY_URL = "https://merchant.example.test/alipay/notify";
  private static final String PAYMENT_NO = "A7731528789073152878";
  private static AlipaySandboxClient client;
  private static String merchantPublicKey;
  private static String platformPrivateKey;

  @BeforeAll
  static void prepareLocalKeys() throws Exception {
    // 真实接入时商户和支付宝分别保管自己的私钥。这里在内存中临时生成两组独立的测试密钥，
    // 让发起支付与接收通知使用不同签名方，避免误用同一组密钥也能通过。测试不读写密钥文件。
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    KeyPair merchant = generator.generateKeyPair();
    KeyPair platform = generator.generateKeyPair();
    Base64.Encoder encoder = Base64.getEncoder();
    merchantPublicKey = encoder.encodeToString(merchant.getPublic().getEncoded());
    platformPrivateKey = encoder.encodeToString(platform.getPrivate().getEncoded());
    client =
        new AlipaySandboxClient(
            true,
            APP,
            encoder.encodeToString(merchant.getPrivate().getEncoded()),
            encoder.encodeToString(platform.getPublic().getEncoded()),
            NOTIFY_URL);
  }

  @Test
  void checkoutUrlTargetsSandboxAndCarriesMerchantSignature() throws Exception {
    // 仅在内存中解析 GET 结果，不打开网页。校验完整网关地址，防止环境配置误指向正式收款。
    URI url = URI.create(client.page(PAYMENT_NO, 1201));
    assertEquals("https", url.getScheme());
    assertEquals("openapi-sandbox.dl.alipaydev.com", url.getRawAuthority());
    assertEquals("/gateway.do", url.getPath());
    Map<String, String> fields = new HashMap<>();
    for (String item : url.getRawQuery().split("&")) {
      // 先按参数分组再分别解码，只切分首个等号，保留签名中的填充字符和业务内容。
      String[] parts = item.split("=", 2);
      fields.put(
          URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
          URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
    }
    assertEquals(APP, fields.get("app_id"));
    assertEquals("alipay.trade.page.pay", fields.get("method"));
    assertEquals(NOTIFY_URL, fields.get("notify_url"));
    assertEquals("RSA2", fields.get("sign_type"));
    assertNotNull(fields.get("sign"));
    JSONObject business = JSONUtil.parseObj(fields.get("biz_content"));
    assertEquals(PAYMENT_NO, business.getStr("out_trade_no"));
    assertEquals("12.01", business.getStr("total_amount"));
    // 支付请求中的 sign_type 参与签名，使用 SDK 的 V2 参数规则从客户端生成的 URL 反向验证。
    assertTrue(AlipaySignature.verifyV2(fields, merchantPublicKey, "UTF-8", "RSA2"));
  }

  @Test
  void notificationAcceptsPlatformSignatureAndRejectsChangedAmount() throws Exception {
    // 异步通知遵循 SDK 的 V1 参数规则，签名原文不含 sign 和 sign_type。
    // 用临时平台私钥生成通知，交给实际适配器使用平台公钥验证，不替换 verify 的返回值。
    Map<String, String> fields = new HashMap<>();
    fields.put("app_id", APP);
    fields.put("seller_id", "1000000000000001");
    fields.put("out_trade_no", PAYMENT_NO);
    fields.put("trade_no", "20000101000000001122");
    fields.put("trade_status", "TRADE_SUCCESS");
    fields.put("total_amount", "12.01");
    String signature = AlipaySignature.sign(fields, platformPrivateKey, "UTF-8", "RSA2");
    fields.put("sign_type", "RSA2");
    fields.put("sign", signature);
    Map<String, String> original = Map.copyOf(fields);
    assertTrue(client.verify(fields));
    assertEquals(original, fields);

    // 仅调整金额一分钱并保留原签名。验签失败的参数不能成为业务入账依据。
    fields.put("total_amount", "12.02");
    assertFalse(client.verify(fields));
  }
}
