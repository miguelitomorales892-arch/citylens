// 仅替换项目自带的示例封面。上传图片和外部店铺的自定义图片保持原地址。
const variants = {
  2: ["tea", "brunch"], 6: ["hotpot", "soup"], 7: ["noodles", "braised"],
  8: ["grill", "skewers"], 9: ["sushi", "kaiten"], 12: ["music", "karaoke"],
  13: ["music", "guitar"], 14: ["music", "live"], 15: ["park", "flowers"],
  19: ["books", "kids"], 22: ["books", "paper"],
};
const portraits = { 1: "park", 2: "live", 4: "flowers", 5: "cruise" };

export function editorialPhoto(src, shopId, authorId) {
  if (src === "/assets/avatar.svg" && Object.hasOwn(portraits, authorId)) {
    return "/assets/photos/" + portraits[authorId] + ".webp";
  }
  const cover = /^\/assets\/places\/(coffee|hotpot|bakery|books|noodles|sushi|music|grill|tea|park)\.svg$/.exec(src);
  if (!cover) return src;
  const variant = variants[shopId];
  const name = variant?.[0] === cover[1] ? variant[1] : cover[1];
  return "/assets/photos/" + name + ".webp";
}

export const features = [
  {
    photo: "lakeside", label: "周末特辑", title: "去湖边，", emphasis: "喝杯咖啡",
    intro: "沿着西湖走一走，在树影斑驳的窗边坐一下午。",
    action: "探索咖啡馆", url: "/shop-list.html?type=5",
  },
  {
    photo: "cruise", label: "户外指南", title: "趁清晨，", emphasis: "去玩桨板",
    intro: "从码头出发，换个角度看杭州的山和水。",
    action: "看看桨板社", url: "/shop-list.html?type=4",
  },
  {
    photo: "supper", label: "晚餐灵感", title: "今晚，", emphasis: "一起涮火锅",
    intro: "热辣山椒还是清甜菌汤？约上朋友，围坐一桌。",
    action: "找家火锅店", url: "/shop-list.html?keyword=火锅",
  },
];

export const GuideCover = {
  data: () => ({ index: 0, features, gesture: null }),
  computed: { slide() { return features[this.index]; } },
  methods: {
    move(delta) { this.index = (this.index + delta + features.length) % features.length; },
    start(event) {
      const touch = event.touches[0];
      this.gesture = event.touches.length === 1 ? [touch.clientX, touch.clientY] : null;
    },
    end(event) {
      if (!this.gesture) return;
      const touch = event.changedTouches[0];
      const dx = touch.clientX - this.gesture[0];
      const dy = touch.clientY - this.gesture[1];
      this.gesture = null;
      if (Math.abs(dx) > 42 && Math.abs(dx) > 1.6 * Math.abs(dy)) this.move(dx < 0 ? 1 : -1);
    },
  },
  template: `
    <section class="city-cover" aria-label="杭州精选专题" aria-roledescription="轮播图"
      @keydown.left.prevent="move(-1)" @keydown.right.prevent="move(1)"
      @touchstart.passive="start" @touchcancel="gesture=null" @touchend.passive="end">
      <img v-for="(item,i) in features" :key="item.photo" :src="'/assets/photos/'+item.photo+'.webp'"
        :class="['cover-scene',item.photo,{shown:index===i}]" :fetchpriority="i===0?'high':'low'" alt="" />
      <div class="cover-copy" aria-live="polite" aria-atomic="true">
        <div class="cover-kicker">
          <svg viewBox="0 0 28 28" fill="currentColor" aria-hidden="true">
            <path d="M12 0h4v9l6.4-6.4 3 3L19 12h9v4h-9l6.4 6.4-3 3L16 19v9h-4v-9l-6.4 6.4-3-3L9 16H0v-4h9L2.6 5.6l3-3L12 9Z"/>
          </svg>{{slide.label}}<span></span>杭州
        </div>
        <h1>{{slide.title}}<span>{{slide.emphasis}}
          <svg viewBox="0 0 240 17" preserveAspectRatio="none" aria-hidden="true">
            <path fill="currentColor" d="M2 14Q98-8 226 5q10 1 12 6Q139 3 10 17Z"/>
          </svg>
        </span></h1>
        <p>{{ slide.intro }}</p>
        <a class="cover-cta" :href="slide.url">{{ slide.action }}
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-linecap="round" stroke-linejoin="round" stroke-width="2" aria-hidden="true"><path d="M4 12h16m-7-7 7 7-7 7"/></svg>
        </a>
      </div>
      <div class="cover-control">
        <div class="cover-index"><strong>0{{index+1}}</strong><span>/</span>0{{features.length}}</div>
        <button type="button" aria-label="上一期专题" @click="move(-1)"><i class="el-icon-arrow-left"></i></button>
        <button type="button" aria-label="下一期专题" @click="move(1)"><i class="el-icon-arrow-right"></i></button>
      </div>
    </section>`,
};
