package com.citylens.dto;

import com.citylens.entity.Shop;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.regex.Pattern;

/** 只接收可编辑的门店资料。销量、评价数、评分和时间戳不从浏览器写入。 */
public record ShopForm(
    Long id,
    String name,
    Long typeId,
    String images,
    String area,
    String address,
    Double x,
    Double y,
    BigDecimal avgPrice,
    String openHours) {

  private static final Pattern COVER =
      Pattern.compile(
          "/assets/places/(bakery|books|coffee|grill|hotpot|music|noodles|park|sushi|tea)\\.svg");

  private static boolean outside(Double value, double bound) {
    return value != null && (!Double.isFinite(value) || Math.abs(value) > bound);
  }

  private static boolean invalid(String text, int limit, boolean required) {
    return text != null && ((required && text.isBlank()) || text.length() > limit);
  }

  public String validate(boolean create) {
    if (create ? id != null : id == null || id <= 0) {
      return "门店编号无效";
    }
    if (create
        && (name == null
            || typeId == null
            || images == null
            || address == null
            || x == null
            || y == null)) {
      return "请填写门店名称、分类、图片、地址和坐标";
    }
    if (!create
        && name == null
        && typeId == null
        && images == null
        && area == null
        && address == null
        && x == null
        && y == null
        && avgPrice == null
        && openHours == null) {
      return "请至少填写一项门店资料";
    }
    if (invalid(name, 128, true)
        || invalid(area, 128, false)
        || invalid(address, 255, true)
        || invalid(openHours, 32, false)) {
      return "门店名称和地址不能为空，请核对字段长度";
    }
    if (typeId != null && typeId <= 0) {
      return "门店分类无效";
    }
    if (outside(x, 180) || outside(y, 85.05112878)) {
      return "经纬度超出支持范围";
    }
    if (avgPrice != null
        && (avgPrice.signum() < 0
            || avgPrice.stripTrailingZeros().scale() > 0
            || avgPrice.compareTo(BigDecimal.valueOf(1000000)) > 0)) {
      return "人均消费须为 0 至 1000000 的整数元";
    }
    if (images != null) {
      String[] files = images.split(",", -1);
      if (files.length > 9 || Arrays.stream(files).anyMatch(p -> !COVER.matcher(p).matches())) {
        return "请选择 1 至 9 张站内门店插画";
      }
    }
    return null;
  }

  public Shop toShop() {
    Shop shop =
        new Shop()
            .setId(id)
            .setTypeId(typeId)
            .setName(name == null ? null : name.strip())
            .setImages(images)
            .setArea(area == null ? null : area.strip())
            .setAddress(address == null ? null : address.strip())
            .setX(x)
            .setY(y)
            .setAvgPrice(avgPrice == null ? null : avgPrice.longValueExact())
            .setOpenHours(openHours == null ? null : openHours.strip());
    if (id == null) {
      shop.setSold(0).setComments(0).setScore(0);
    }
    return shop;
  }
}
