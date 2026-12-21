import test from "node:test";
import assert from "node:assert/strict";
import { existsSync } from "node:fs";
import { GuideCover, editorialPhoto, features, cardSources } from "../scripts/city-guide.js";

test("自有示例封面按店铺区分，切换封面类别后以新选择为准", () => {
  assert.equal(editorialPhoto("/assets/places/hotpot.svg", 1), "/assets/photos/hotpot.webp");
  assert.equal(editorialPhoto("/assets/places/hotpot.svg", "6"), "/assets/photos/soup.webp");
  assert.equal(editorialPhoto("/assets/places/coffee.svg", 6), "/assets/photos/coffee.webp");
  assert.equal(editorialPhoto("/assets/avatar.svg", null, 1), "/assets/photos/portraits/park.webp");
  assert.equal(editorialPhoto("/assets/avatar.svg", null, 31), "/assets/avatar.svg");
});

test("上传的笔记、头像及自定义封面不被示例图替换", () => {
  for (const path of [
    "/uploads/blogs/coffee.jpg", "/uploads/avatar.svg", "/assets/places/new.svg",
    "https://example.org/assets/places/hotpot.svg", "/assets/places/hotpot.svg?custom=1",
  ]) assert.equal(editorialPhoto(path, 6, 1), path);
});

function cover() {
  return { ...GuideCover.data(), ...GuideCover.methods };
}

test("每个专题都有本地封面，前一页和后一页可循环切换", () => {
  const state = cover();
  state.move(-1);
  assert.equal(GuideCover.computed.slide.call(state), features.at(-1));
  state.move(1);
  assert.equal(state.index, 0);
  for (const item of features) {
    assert.ok(existsSync(new URL("../assets/photos/" + item.photo + ".webp", import.meta.url)));
    assert.ok(existsSync(new URL("../assets/photos/mobile/" + item.photo + ".webp", import.meta.url)));
    assert.match(item.url, /^\/shop-list\.html\?(type|keyword)=.+$/);
  }
});

test("专题横滑翻页，不拦截纵向浏览、点击或多指手势", () => {
  const state = cover();
  const touch = (clientX, clientY) => ({ clientX, clientY });
  const swipe = (x, y, count = 1) => {
    state.start({ touches: Array(count).fill(touch(100, 100)) });
    state.end({ changedTouches: [touch(x, y)] });
    assert.equal(state.gesture, null);
  };
  swipe(93, 100);
  swipe(40, 180);
  swipe(10, 100, 2);
  assert.equal(state.index, 0);
  swipe(30, 108);
  assert.equal(state.index, 1);
  swipe(170, 100);
  assert.equal(state.index, 0);
});

test("专题按需读取，迟到的图不能覆盖当前选择", () => {
  const state = cover();
  assert.deepEqual(state.visited, [0]);
  state.move(1);
  state.move(1);
  assert.equal(state.visible, 0);
  state.showScene(2);
  state.showScene(1);
  assert.equal(state.visible, 2);
  state.move(-1);
  assert.equal(state.visible, 1);
  assert.deepEqual(state.visited, [0, 1, 2]);
});

test("仅为自带大图提供存在的卡片缩略图", () => {
  for (const id of [1, 2, 4, 5]) {
    const src = editorialPhoto("/assets/avatar.svg", null, id);
    assert.ok(existsSync(new URL(".." + src, import.meta.url)));
  }
  for (const file of ["coffee", "hotpot", "bakery", "books", "noodles", "sushi", "music",
    "grill", "tea", "park", "brunch", "flowers"]) {
    const src = "/assets/photos/" + file + ".webp";
    assert.equal(cardSources(src).split(", ")[1].split(" ")[0], src);
    assert.ok(existsSync(new URL(".." + cardSources(src).split(" ")[0], import.meta.url)));
  }
  for (const src of ["/imgs/park.webp", "https://example.org/assets/photos/books.webp",
    "/assets/photos/soup.webp", "/assets/image-placeholder.svg"]) assert.equal(cardSources(src), null);
});
