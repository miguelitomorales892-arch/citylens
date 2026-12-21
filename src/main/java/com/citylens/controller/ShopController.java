package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.dto.ShopForm;
import com.citylens.dto.ShopSearchDTO;
import com.citylens.service.IShopService;
import com.citylens.service.IShopTypeService;
import com.citylens.utils.UserHolder;
import jakarta.annotation.Resource;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

// Boot 4 使用 jakarta.annotation.Resource 注入 IShopService，保留原有按名称优先的装配规则。
/**
 * 前端控制器
 *
 * @author 虎哥
 */
@RestController
@RequestMapping("/shop")
public class ShopController {

  private static final String VISITOR_COOKIE = "citylens_vid";
  private static final Pattern VISITOR_ID = Pattern.compile("[0-9a-f]{32}");

  @Resource
  private IShopService shopService;

  @Resource
  private IShopTypeService shopTypeService;

  /**
   * 根据id查询商铺信息
   *
   * @param id 商铺id
   * @return 商铺详情数据
   */
  public Result queryShopById(Long id) {
    return shopService.queryShopDetail(id);
  }

  /** 匿名访客按浏览器标识去重，登录用户只按账号统计。原方法保留给无浏览器的调用。 */
  @GetMapping("/{id}")
  public Result queryShopById(
      @PathVariable("id") Long id,
      @CookieValue(name = VISITOR_COOKIE, required = false) Cookie visitor,
      HttpServletRequest request,
      HttpServletResponse response) {
    if (UserHolder.getUser() != null) {
      // 登录访问不传匿名 Cookie，避免把同一条访问同时算成匿名访客和登录用户。
      return queryShopById(id);
    }
    // Cookie 由客户端提供，不能用来鉴权，也不能把任意文本带进分析消息。
    // 只接受服务生成的格式，合法值直接复用，不因每次刷新页面就重新延长有效期。
    String visitorId = visitor == null ? null : visitor.getValue();
    boolean issue = visitorId == null || !VISITOR_ID.matcher(visitorId).matches();
    if (issue) {
      visitorId = UUID.randomUUID().toString().replace("-", "");
    }
    Result result = shopService.queryShopDetail(id, visitorId);
    if (issue && Boolean.TRUE.equals(result.getSuccess()) && result.getData() != null) {
      // 只有查到店铺才写入浏览器。标识不出现在 URL、响应正文和日志，也不依赖 IP 或设备信息。
      Cookie cookie = new Cookie(VISITOR_COOKIE, visitorId);
      cookie.setHttpOnly(true);
      cookie.setSecure(request.isSecure());
      cookie.setAttribute("SameSite", "Lax");
      cookie.setPath("/");
      cookie.setMaxAge(Math.toIntExact(Duration.ofDays(30).toSeconds()));
      // 共享代理不能把带有新标识的响应复用给另一位访客。服务端店铺缓存仍照常使用。
      response.setHeader("Cache-Control", "private, no-store");
      response.addCookie(cookie);
    }
    return result;
  }

  /** 供 CityLens 使用的只读组合搜索，评分参数按数据库的 10 倍整数传入。 */
  @GetMapping("/search")
  public Result searchShops(ShopSearchDTO criteria) {
    return shopService.searchShops(criteria);
  }

  /** 统一前端的跨分类店铺列表；Agent 的严格搜索接口保持原有条件。 */
  @GetMapping("/catalog")
  public Result catalog(
      @RequestParam(value = "keyword", defaultValue = "") String keyword,
      @RequestParam(value = "typeId", required = false) Long typeId,
      @RequestParam(value = "page", defaultValue = "1") Integer page,
      @RequestParam(value = "size", defaultValue = "12") Integer size,
      @RequestParam(value = "sort", defaultValue = "score") String sort) {
    return shopService.catalog(keyword, typeId, page, size, sort);
  }

  /** CityLens 在组合两站前批量复核候选，直接读取当前店铺数据。 */
  @GetMapping("/batch")
  public Result queryShopsByIds(@RequestParam("ids") List<Long> ids) {
    return shopService.queryShopsByIds(ids);
  }

  /** 供 CityLens 在用户原话中匹配真实商圈，避免猜测地名。 */
  @GetMapping("/areas")
  public Result listAreas() {
    return shopService.listAreas();
  }

  /**
   * 新增商铺信息
   *
   * @param shop 商铺数据
   * @return 商铺id
   */
  @PostMapping
  public Result saveShop(@RequestBody ShopForm shop) {
    return writeShop(shop, true);
  }

  /**
   * 更新商铺信息
   *
   * @param shop 商铺数据
   * @return 无
   */
  @PutMapping
  public Result updateShop(@RequestBody ShopForm shop) {
    return writeShop(shop, false);
  }

  private Result writeShop(ShopForm form, boolean create) {
    String error = form.validate(create);
    if (error != null) {
      return Result.fail(error);
    }
    if (form.typeId() != null && shopTypeService.getById(form.typeId()) == null) {
      return Result.fail("门店分类不存在");
    }
    return create ? shopService.saveShop(form.toShop()) : shopService.update(form.toShop());
  }

  /**
   * 根据商铺类型分页查询商铺信息
   *
   * @param typeId 商铺类型
   * @param current 页码
   * @return 商铺列表
   */
  @GetMapping("/of/type")
  public Result queryShopByType(
      @RequestParam("typeId") Integer typeId,
      @RequestParam(value = "current", defaultValue = "1") Integer current,
      @RequestParam(value = "x", required = false) Double x,
      @RequestParam(value = "y", required = false) Double y) {
    return shopService.queryShopByType(typeId, current, x, y);
  }

  /**
   * 根据商铺名称关键字分页查询商铺信息
   *
   * @param name 商铺名称关键字
   * @param current 页码
   * @return 商铺列表
   */
  @GetMapping("/of/name")
  public Result queryShopByName(
      @RequestParam(value = "name", required = false) String name,
      @RequestParam(value = "current", defaultValue = "1") Integer current) {
    return shopService.queryShopByName(name, current);
  }
}
