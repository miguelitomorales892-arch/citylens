package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.citylens.dto.ShopForm;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class ShopFormTest {
  private static final String COVER = "/assets/places/coffee.svg";

  private ShopForm form(Long id, String covers, Double y, String price) {
    return new ShopForm(
        id, "  湖畔咖啡  ", 5L, covers, "", "湖心街 1 号", 120.0, y, new BigDecimal(price), "08:00–18:00");
  }

  @Test
  void newShopsStartWithZeroRatingsAndUpdatesDoNotWriteThem() {
    var create = form(null, COVER, 30.2, "20");
    assertNull(create.validate(true));
    assertNotNull(create.validate(false));
    var shop = create.toShop();
    assertEquals("湖畔咖啡", shop.getName());
    assertEquals(0, shop.getScore());
    assertEquals(0, shop.getComments());
    assertEquals(0, shop.getSold());
    var edit = form(2L, COVER, 30.2, "20");
    assertNotNull(edit.validate(true));
    assertNull(edit.validate(false));
    assertNull(edit.toShop().getSold());
    assertNull(edit.toShop().getScore());
    assertNull(edit.toShop().getComments());
  }

  @Test
  void invalidCoversCoordinatesAndFractionalPricesAreRejected() {
    for (String path :
        new String[] {
          "",
          COVER + ",",
          "https://example.org/photo",
          "/assets/places/../coffee.svg",
          (COVER + ",").repeat(9) + COVER
        }) {
      assertNotNull(form(null, path, 31.0, "20").validate(true));
    }
    assertNotNull(form(null, COVER, 91.0, "20").validate(true));
    assertNotNull(form(null, COVER, Double.NaN, "20").validate(true));
    assertNotNull(form(null, COVER, 31.0, "12.5").validate(true));
    assertNotNull(form(null, COVER, 31.0, "-1").validate(true));
    assertNotNull(form(null, COVER, 31.0, "1000001").validate(true));
  }
}
