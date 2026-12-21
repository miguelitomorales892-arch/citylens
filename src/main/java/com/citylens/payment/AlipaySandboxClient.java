package com.citylens.payment;

import com.alipay.api.AlipayApiException;
import com.alipay.api.AlipayClient;
import com.alipay.api.AlipayConfig;
import com.alipay.api.AlipayRequest;
import com.alipay.api.AlipayResponse;
import com.alipay.api.DefaultAlipayClient;
import com.alipay.api.domain.AlipayTradeCloseModel;
import com.alipay.api.domain.AlipayTradeFastpayRefundQueryModel;
import com.alipay.api.domain.AlipayTradePagePayModel;
import com.alipay.api.domain.AlipayTradeQueryModel;
import com.alipay.api.domain.AlipayTradeRefundModel;
import com.alipay.api.internal.util.AlipayLogger;
import com.alipay.api.internal.util.AlipaySignature;
import com.alipay.api.request.AlipayTradeCloseRequest;
import com.alipay.api.request.AlipayTradeFastpayRefundQueryRequest;
import com.alipay.api.request.AlipayTradePagePayRequest;
import com.alipay.api.request.AlipayTradeQueryRequest;
import com.alipay.api.request.AlipayTradeRefundRequest;
import java.math.BigDecimal;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 只连接支付宝沙箱，负责协议、签名和单位换算，订单归属和状态转换由业务层负责。 */
@Component
public class AlipaySandboxClient implements SandboxClient {
  // 固定官方沙箱地址，不接受请求参数或外部配置替换网关，避免调试配置误发到正式环境。
  private static final String GATEWAY = "https://openapi-sandbox.dl.alipaydev.com/gateway.do";
  private static final String SIGN_TYPE = "RSA2";
  private static final String CHARSET = "UTF-8";
  private final boolean enabled;
  private final String appId;
  private final String privateKey;
  private final String publicKey;
  private final String notifyUrl;
  private AlipayClient sdk;

  // 此处只读取外部配置，缺少沙箱账号时仍可使用其他模块。应用私钥用于签名，
  // 支付宝公钥用于验签，二者都不能写入源码、请求日志或接口响应。
  public AlipaySandboxClient(
      @Value("${citylens.payment.sandbox-enabled:false}") boolean enabled,
      @Value("${citylens.payment.alipay.app-id:}") String appId,
      @Value("${citylens.payment.alipay.private-key:}") String privateKey,
      @Value("${citylens.payment.alipay.public-key:}") String publicKey,
      @Value("${citylens.payment.alipay.notify-url:}") String notifyUrl) {
    this.enabled = enabled;
    this.appId = appId;
    this.privateKey = privateKey;
    this.publicKey = publicKey;
    this.notifyUrl = notifyUrl;
  }

  private synchronized AlipayClient client() {
    if (sdk != null) {
      return sdk;
    }
    if (!enabled
        || appId.isBlank()
        || privateKey.isBlank()
        || publicKey.isBlank()
        || notifyUrl.isBlank()) {
      throw new IllegalStateException("支付宝沙箱未启用或配置不完整");
    }
    try {
      URI callback = URI.create(notifyUrl);
      if (!"https".equalsIgnoreCase(callback.getScheme())
          || callback.getHost() == null
          || callback.getUserInfo() != null
          || callback.getFragment() != null) {
        throw new IllegalArgumentException("沙箱回调地址必须使用 HTTPS");
      }
      // 本项目只用一个沙箱客户端。关闭 SDK 自带的原始报文日志，避免签名链接和回调内容入日志。
      AlipayLogger.setNeedEnableLogger(false);
      AlipayConfig config = new AlipayConfig();
      config.setServerUrl(GATEWAY);
      config.setAppId(appId);
      config.setPrivateKey(privateKey);
      config.setAlipayPublicKey(publicKey);
      config.setFormat("json");
      config.setCharset(CHARSET);
      config.setSignType(SIGN_TYPE);
      config.setConnectTimeout(3000);
      config.setReadTimeout(8000);
      sdk = new DefaultAlipayClient(config);
      return sdk;
    } catch (AlipayApiException | RuntimeException invalid) {
      // 底层异常可能包含参数，统一返回可公开的错误信息。
      throw new IllegalStateException("请检查沙箱密钥和 HTTPS 通知地址");
    }
  }

  @Override
  public String page(String paymentNo, long cents) {
    AlipayTradePagePayModel order = new AlipayTradePagePayModel();
    order.setOutTradeNo(paymentNo);
    order.setProductCode("FAST_INSTANT_TRADE_PAY");
    order.setSubject("觅城优惠券（沙箱）");
    order.setTotalAmount(yuan(cents));
    AlipayTradePagePayRequest request = new AlipayTradePagePayRequest();
    request.setNotifyUrl(notifyUrl);
    request.setBizModel(order);
    AlipayClient configured = client();
    try {
      // GET 模式只在本地生成签名网址。生成网址和浏览器完成跳转都不能作为付款凭据。
      String url = configured.pageExecute(request, "GET").getBody();
      if (url != null && url.startsWith(GATEWAY + "?")) {
        return url;
      }
    } catch (AlipayApiException | RuntimeException invalid) {
      throw new IllegalStateException("支付宝沙箱签名失败，请检查配置");
    }
    throw new IllegalStateException("支付宝沙箱返回的付款地址无效");
  }

  @Override
  public Trade query(String paymentNo) {
    AlipayTradeQueryModel model = new AlipayTradeQueryModel();
    model.setOutTradeNo(paymentNo);
    AlipayTradeQueryRequest request = new AlipayTradeQueryRequest();
    request.setBizModel(model);
    var response = execute(request);
    // 网关受理查询不代表交易成功。先检查返回单号，再把交易状态和分值交给业务层核对。
    if (!paymentNo.equals(response.getOutTradeNo())
        || response.getTradeStatus() == null
        || response.getTradeStatus().isBlank()
        || response.getTradeNo() == null
        || response.getTradeNo().isBlank()) {
      throw unknown();
    }
    return new Trade(
        paymentNo,
        response.getTradeNo(),
        cents(response.getTotalAmount()),
        response.getTradeStatus());
  }

  @Override
  public boolean close(String paymentNo) {
    AlipayTradeCloseModel model = new AlipayTradeCloseModel();
    model.setOutTradeNo(paymentNo);
    AlipayTradeCloseRequest request = new AlipayTradeCloseRequest();
    request.setBizModel(model);
    // 关单和支付可能同时发生。未得到匹配的成功应答时，不允许本地直接释放库存。
    if (!paymentNo.equals(execute(request).getOutTradeNo())) {
      throw unknown();
    }
    return true;
  }

  @Override
  public boolean refund(String paymentNo, String refundNo, long cents) {
    if (refundNo == null || refundNo.isBlank()) {
      throw new IllegalArgumentException("退款单号不能为空");
    }
    AlipayTradeRefundModel model = new AlipayTradeRefundModel();
    model.setOutTradeNo(paymentNo);
    // 每次重试沿用数据库已登记的退款单号。重新生成会被渠道识别为另一笔退款。
    model.setOutRequestNo(refundNo);
    model.setRefundAmount(yuan(cents));
    AlipayTradeRefundRequest request = new AlipayTradeRefundRequest();
    request.setBizModel(model);
    var response = execute(request);
    if (!paymentNo.equals(response.getOutTradeNo())) {
      throw unknown();
    }
    if ("Y".equals(response.getFundChange()) && cents(response.getRefundFee()) == cents) {
      return true;
    }
    // 重复退款可能返回资金未变化。按同一笔退款查结果，缺状态、仍在处理或金额不符都待核对。
    AlipayTradeFastpayRefundQueryModel lookup = new AlipayTradeFastpayRefundQueryModel();
    lookup.setOutTradeNo(paymentNo);
    lookup.setOutRequestNo(refundNo);
    AlipayTradeFastpayRefundQueryRequest check = new AlipayTradeFastpayRefundQueryRequest();
    check.setBizModel(lookup);
    var result = execute(check);
    if (!paymentNo.equals(result.getOutTradeNo())
        || !refundNo.equals(result.getOutRequestNo())
        || !"REFUND_SUCCESS".equals(result.getRefundStatus())
        || cents(result.getRefundAmount()) != cents) {
      throw unknown();
    }
    return true;
  }

  @Override
  public boolean verify(Map<String, String> params) {
    // 只接受 RSA2。SDK 的 V1 验签会移除 sign 和 sign_type，传入副本保留业务层收到的原值。
    if (params == null
        || !SIGN_TYPE.equals(params.get("sign_type"))
        || params.get("sign") == null
        || params.get("sign").isBlank()
        || (params.containsKey("app_id") && !appId.equals(params.get("app_id")))) {
      return false;
    }
    try {
      client();
      return AlipaySignature.rsaCheckV1(new HashMap<>(params), publicKey, CHARSET, SIGN_TYPE);
    } catch (AlipayApiException | RuntimeException invalid) {
      return false;
    }
  }

  private <T extends AlipayResponse> T execute(AlipayRequest<T> request) {
    AlipayClient configured = client();
    try {
      T response = configured.execute(request);
      // SDK 的 isSuccess 依赖子错误码，同时校验主成功码，防止不完整应答被当作交易成功。
      if (response != null && response.isSuccess() && "10000".equals(response.getCode())) {
        return response;
      }
    } catch (AlipayApiException | RuntimeException unavailable) {
      // 网络超时、响应验签异常都无法推断渠道是否已完成操作，不回传可能带敏感字段的报文。
      throw unknown();
    }
    throw unknown();
  }

  private static String yuan(long cents) {
    if (cents <= 0) {
      throw new IllegalArgumentException("支付或退款金额必须大于零");
    }
    return BigDecimal.valueOf(cents, 2).toPlainString();
  }

  private static long cents(String yuan) {
    // 用整数分完成精确核对。超过两位小数且无法精确表示为分的金额不能四舍五入后入账。
    try {
      long amount = new BigDecimal(yuan).movePointRight(2).longValueExact();
      if (amount > 0) {
        return amount;
      }
    } catch (ArithmeticException | NumberFormatException | NullPointerException invalid) {
      throw unknown();
    }
    throw unknown();
  }

  private static IllegalStateException unknown() {
    return new IllegalStateException("支付宝沙箱结果待核对，请按原业务单号查询");
  }
}
