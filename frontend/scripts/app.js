import { createFavorites, FavoritesPage, SaveButton } from "./favorites.js";
import { GuideCover } from "./city-guide.js";
import { createApi, images, imagePath, money, safeReturn } from "./api.js";
import { followReservation, reservationMessages } from "./reservation.js";
import { OrderHistory, orderStatusName } from "./order-history.js";
import { readSandboxEnabled, SandboxPayment } from "./sandbox-payment.js";
import { MerchantRedeem, VoucherActions } from "./voucher-actions.js";
import { BlogComments } from "./blog-comments.js";
import { InboxPage, InboxOrder, unreadCount } from "./inbox.js";
import { followInbox } from "./inbox-stream.js";
import { ShopRecommendations } from "./shop-recommendations.js";
import { MerchantDashboard } from "./merchant-dashboard.js";
import { ShopRanking, spreadCovers, toggleNoteLike } from "./discovery.js";
import { showAdminLink } from "./admin-access.js";
import "./components.js";
import "./verification-form.js";
import { ShopExplorer, catalogReturn } from "./shop-explorer.js";
import { DailySign, AuthorConnections, ProfileBio, ProfileInterests } from "./profile.js";

Vue.component("save-button", SaveButton);
const query = new URLSearchParams(location.search);
const routes = {
  "/": "home",
  "/index.html": "home",
  "/shop-list.html": "shops",
  "/shop-detail.html": "shop",
  "/blog-detail.html": "blog",
  "/blog-edit.html": "publish",
  "/login.html": "login",
  "/login2.html": "login",
  // 复用已放行的个人主页地址，带 tab=inbox 时进入当前登录用户的消息中心。
  "/info.html": query.get("tab") === "inbox" ? "inbox"
    : query.get("tab") === "favorites" && !query.has("id") ? "favorites" : "profile",
  "/other-info.html": "profile",
  "/orders.html": "orders",
  "/vouchers.html": "vouchers",
};
const page = routes[location.pathname] || "not-found";
const feedViews = ["hot", "picks", "follow", "score", "heat"];
const offerViews = ["all", "free", "paid", "flash"];
const homeView = page === "home" && feedViews.includes(query.get("feed")) ? query.get("feed") : "hot";
let app;
const api = createApi({
  tokenProvider: () => sessionStorage.getItem("token"),
  onUnauthorized: (quiet) => {
    sessionStorage.removeItem("token");
    if (app) {
      // 令牌失效后旧请求不再重连，以免下一位登录用户看到上一个账号的履约进度。
      app.clearOrderSession();
      app.user = null;
      app.authIssue = "";
    }
    if (!quiet) {
      location.assign(
        "/login.html?return=" +
          encodeURIComponent(location.pathname + location.search + location.hash),
      );
    }
  },
});

app = new Vue({
  el: "#app",
  components: {
    GuideCover, FavoritesPage, ShopExplorer, DailySign, AuthorConnections, ProfileBio, ProfileInterests,
    OrderHistory, SandboxPayment, MerchantRedeem, VoucherActions, BlogComments,
    InboxPage, InboxOrder, ShopRecommendations, ShopRanking, MerchantDashboard,
  },
  data: {
    page,
    favorites: createFavorites(api, (object, key, value) => Vue.set(object, key, value)),
    user: null,
    // 未读数按登录会话查询，关联目标只用来定位已有的业务详情，不携带用户身份。
    inboxUnread: null,
    inboxOrderId: query.get("order") || "",
    inboxCommentId: query.get("comment") || "",
    userReady: false,
    checkingIdentity: false,
    authIssue: "",
    adminLink: false,
    types: [],
    typesError: false,
    browseUrl: location.pathname + location.search + location.hash,
    catalogBack: page === "shop" ? catalogReturn(query.get("from")) : "",
    navigation: [
      { key: "home", label: "发现", url: "/", icon: "house" },
      { key: "shops", label: "找店", url: "/shop-list.html", icon: "map-location" },
      { key: "publish", label: "写笔记", url: "/blog-edit.html", icon: "plus" },
      { key: "vouchers", label: "领券中心", url: "/vouchers.html", icon: "tickets" },
      { key: "orders", label: "我的订单", url: "/orders.html", icon: "document" },
      { key: "inbox", label: "消息中心", url: "/info.html?tab=inbox", icon: "bell" },
      { key: "profile", label: "我的", url: "/info.html", icon: "user" },
    ],
    canCopy: !!navigator.clipboard?.writeText,
    loading: true,
    pageError: "",
    keyword: query.get("keyword") || "",
    toast: null,
    dialog: null,
    blogs: [],
    blogPage: 1,
    blogLoading: false,
    blogHasMore: true,
    feed: homeView === "follow" ? "follow" : "hot",
    feedLastId: Date.now(),
    feedOffset: 0,
    homeView,
    compactFeed: false,
    homeShops: [],
    homeOffer: null,
    asideError: "",
    noteQuery: "",
    noteFilter: "",
    notesBusy: false,
    notesError: "",
    notesTotal: 0,
    notesPage: 0,
    likedBy: [],
    offerFilter: offerViews.includes(query.get("filter")) ? query.get("filter") : "all",
    heldOnly: query.get("tab") === "held",
    paying: false,
    shop: null,
    vouchers: [],
    shopBlogs: [],
    blog: null,
    blogShop: null,
    following: false,
    followingBusy: false,
    galleryIndex: 0,
    claimBusy: "",
    orderError: "",
    offerShopsPage: 1,
    offerShopsTotal: 0,
    offers: [],
    offerLoading: false,
    offerHasMore: true,
    profileUser: null,
    orders: [],
    orderPage: 1,
    orderTotal: 0,
    orderLoading: false,
    // 页面进入浏览器前进/后退缓存时也要卸载凭证组件，清空买家与商家两端的短期凭证。
    pageHidden: false,
    // 在订单列表统一查询后端开关，避免每张卡片分别请求。
    sandboxEnabled: false,
    channelReady: false,
    pendingRequest: null,
    requestMessage: "",
    // 绑定状态只在登录用户自己的资料页查询，未知时不展示绑定表单。
    // 不在公开用户资料中附带邮箱，也不在浏览器保存用户与邮箱的对应关系。
    emailBound: null,
    bindingOpen: false,
    bindingError: false,
    publishShops: [],
    shopQuery: "",
    publishShopLoading: false,
    uploadBusy: false,
    publishBusy: false,
    draft: {
      title: "",
      content: "",
      shopId: query.get("shop") || "",
      pictures: [],
    },
    draftSaved: false,
  },
  computed: {
    filteredOffers() {
      if (this.offerFilter === "free") return this.offers.filter((v) => v.payValue === 0);
      if (this.offerFilter === "paid") return this.offers.filter((v) => v.payValue > 0);
      if (this.offerFilter === "flash") return this.offers.filter((v) => v.type === 1);
      return this.offers;
    },
    loginLink() {
      if (this.page === "login") return location.pathname + location.search;
      return "/login.html?return=" + encodeURIComponent(this.browseUrl);
    },
    activeNav() {
      if (this.page === "inbox" || this.page === "favorites") return "profile";
      if (this.page === "vouchers") {
        return "vouchers";
      }
      if (["shops", "shop"].includes(this.page)) {
        return "shops";
      }
      return ["home", "blog"].includes(this.page) ? "home" : this.page;
    },
    isOwnProfile() {
      return (
        !query.get("id") ||
        (this.user && String(query.get("id")) === String(this.user.id))
      );
    },
    shopPictures() {
      return images(this.shop && this.shop.images);
    },
    blogPictures() {
      return images(this.blog && this.blog.images);
    },
    profileName() {
      return this.profileUser ? this.profileUser.nickName : "探店记录员";
    },
  },
  created() {
    this.toastTimer = null;
    // 多页应用离开时浏览器可能缓存整页，不一定调用 Vue 的销毁钩子。
    // 离开时关闭长连接，从前进/后退缓存恢复时先补查一次。
    this.reservationController = null;
    window.addEventListener("pagehide", this.pauseReservation);
    window.addEventListener("pageshow", this.resumeReservation);
    // 切换标签页通常没有 pagehide。单独监听可见性，后台暂停，重新可见时从本页游标续读。
    document.addEventListener("visibilitychange", this.refreshVisibleSession);
    window.addEventListener("storage", this.updateInboxConnection);
    this.boot();
  },
  beforeDestroy() {
    clearTimeout(this.toastTimer);
    this.offerObserver?.disconnect();
    this.pauseReservation();
    window.removeEventListener("pagehide", this.pauseReservation);
    window.removeEventListener("pageshow", this.resumeReservation);
    document.removeEventListener("visibilitychange", this.refreshVisibleSession);
    window.removeEventListener("storage", this.updateInboxConnection);
  },
  watch: {
    dialog(value) {
      this.$nextTick(() => {
        if (value) {
          this.dialogOrigin = document.activeElement;
          document.body.style.overflow = "hidden";
          const button =
            this.$refs.dialogPanel &&
            this.$refs.dialogPanel.querySelector("button");
          if (button) {
            button.focus();
          }
        } else {
          document.body.style.overflow = "";
          if (this.dialogOrigin) {
            this.dialogOrigin.focus();
          }
        }
      });
    },
  },
  methods: {
    requestApi(path, options) {
      return api(path, options);
    },
    images,
    imagePath,
    money,
    typeName(id) {
      const type = this.types.find((item) => String(item.id) === String(id));
      return type ? type.name : "本地好店";
    },
    async loadTypes() {
      try {
        this.types = (await api("/shop-type/list")).data || [];
        this.typesError = false;
      } catch (error) {
        this.typesError = true;
        if (this.page !== "home") this.showError(error);
      }
    },
    async copyOrderId(id) {
      try {
        await navigator.clipboard.writeText(String(id));
        this.notify("已复制订单号");
      } catch {
        this.notify("无法访问剪贴板，请选中订单号复制", "error");
      }
    },
    date(value) {
      if (!value) {
        return "—";
      }
      const time = new Date(value);
      return Number.isNaN(time.getTime())
        ? "—"
        : time.toLocaleDateString("zh-CN");
    },
    // 与状态流水共用一套显示名称，避免将自动超时关闭误标为用户主动取消。
    orderStatus: orderStatusName,
    notify(message, kind = "success") {
      this.toast = { message, kind };
      clearTimeout(this.toastTimer);
      this.toastTimer = setTimeout(() => {
        this.toast = null;
      }, 4500);
    },
    showError(error) {
      if (error.status !== 401) {
        this.notify(error.message || "操作失败，请重试", "error");
      }
    },
    reload() {
      location.reload();
    },
    trapDialog(event) {
      const controls = this.$refs.dialogPanel.querySelectorAll(
        "button:not([disabled]), a[href], input, select, textarea",
      );
      const first = controls[0];
      const last = controls[controls.length - 1];
      if (event.shiftKey && document.activeElement === first) {
        event.preventDefault();
        last.focus();
      }
      if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault();
        first.focus();
      }
    },
    requireUser(back = location.pathname + location.search + location.hash) {
      if (this.authIssue || this.checkingIdentity) {
        this.notify(this.authIssue || "正在验证登录状态，请稍候。", "error");
        return false;
      }
      if (this.user) {
        return true;
      }
      location.assign("/login.html?return=" + encodeURIComponent(back));
      return false;
    },
    async boot() {
      if (this.checkingIdentity) return;
      const retrying = !!this.authIssue;
      const privatePage = ["orders", "publish", "blog", "profile", "inbox", "favorites"].includes(this.page)
        || (this.page === "home" && this.feed === "follow");
      let issue = "";
      if (sessionStorage.getItem("token")) {
        this.checkingIdentity = true;
        try {
          const { data } = await api("/user/me", { quiet: true });
          if (!data?.id) throw new Error("缺少用户编号");
          this.user = data;
        } catch (error) {
          // 兼容旧版 success=false、断网和鉴权超时。只有明确的 401 能判定登录失效。
          this.user = null;
          if (error.status !== 401) {
            issue = error.authUnavailable ? error.message : "暂时无法确认登录状态，请稍后重新验证。";
          }
        } finally {
          this.checkingIdentity = false;
        }
      }
      this.authIssue = issue;
      this.favorites.reset(this.user?.id);
      this.userReady = !issue;
      if (privatePage && !this.user) {
        this.loading = false;
        if (!issue) this.requireUser();
        return;
      }
      if (this.user) {
        // 仅在当前页面内记录通过身份校验的会话，不跨标签页保存消息游标。
        this.inboxSession = sessionStorage.getItem("token");
        this.checkAdminLink();
        this.refreshUnread();
        this.updateInboxConnection();
      }
      // 手动复核只续接尚未启动的私有页面，避免重载公开店铺再记一次浏览。
      if (retrying && !privatePage) return;
      this.loading = true;
      // 分类名可后补，不让分类服务延迟阻塞正文，也不在登录、订单等页面发起无用请求。
      if (["home", "shops", "shop", "profile"].includes(this.page)) this.loadTypes();
      try {
        if (this.page === "home") {
          await this.loadHome();
        }
        if (this.page === "shop") {
          await this.loadShop();
          if (location.hash === "#coupons") {
            this.$nextTick(() => document.getElementById("coupons")?.scrollIntoView());
          }
        }
        if (this.page === "blog") {
          await this.loadBlog();
          if (location.hash === "#comment-heading") {
            this.$nextTick(() => document.getElementById("comment-heading")?.scrollIntoView());
          }
        }
        if (this.page === "vouchers") {
          await this.loadOffers(true);
        }
        if (this.page === "profile") {
          await this.loadProfile();
        }
        if (this.page === "orders") {
          await this.loadOrders();
          this.watchRequest();
        }
        if (this.page === "publish") {
          await this.loadPublishShops();
        }
      } catch (error) {
        if (error.status !== 401) {
          this.pageError = error.message;
        }
      } finally {
        this.loading = false;
      }
      if ((this.page === "vouchers" || this.page === "shop") && /^#voucher-[1-9]\d{0,18}$/.test(location.hash)) {
        // 登录返回时只定位，券的可领状态重新由接口决定，须再次点击并确认。
        this.$nextTick(() => {
          const card = document.getElementById(location.hash.slice(1));
          if (!card) {
            if (!this.pageError) this.notify("当前列表中没找到这张券，请重新选择。", "error");
            return;
          }
          card.focus({ preventScroll: true });
          card.scrollIntoView({ block: "center" });
        });
      }
      if (location.hash === "#save-focus" && (this.page === "shop" || this.page === "blog")) {
        this.$nextTick(() => document.getElementById("save-focus")?.scrollIntoView({ block: "center" }));
      }
      document.title =
        (this.shop
          ? this.shop.name
          : this.blog
            ? this.blog.title
            : {
                shops: "发现好店",
                vouchers: "超值优惠",
                profile: this.profileName,
                inbox: "消息中心",
                favorites: "我的收藏",
                orders: "我的订单",
                publish: "发布探店笔记",
                login: "欢迎回来",
              }[this.page] || "发现身边的好去处") + " · 觅城 CityLens";
    },
    search() {
      location.assign(
        "/shop-list.html?" +
          new URLSearchParams({ keyword: this.keyword.trim() }),
      );
    },
    async loadHome() {
      const results = await Promise.allSettled([
        this.loadBlogs(true),
        api("/shop/catalog", { params: { page: 1, size: 6, sort: "score" } }),
      ]);
      if (results[1].status === "fulfilled") {
        this.homeShops = results[1].value.data || [];
      } else {
        this.asideError = results[1].reason.message;
      }
      if (!this.homeShops.length) return;
      // 页尾优惠临近可见时才查券。先等笔记列表完成布局，避免空列表让页尾提前进入视口。
      await this.$nextTick();
      const footer = this.$refs.footer;
      if (!globalThis.IntersectionObserver || !footer) return this.loadHomeOffer();
      this.offerObserver = new IntersectionObserver(entries => {
        if (!entries.some(entry => entry.isIntersecting)) return;
        this.offerObserver.disconnect();
        this.loadHomeOffer();
      }, { rootMargin: "200px" });
      this.offerObserver.observe(footer);
    },
    async loadHomeOffer() {
      // 只从评分靠前的三家取首页优惠，更多券在领券中心按需加载。
      const ids = [...new Set(this.homeShops.map(shop => String(shop.id)))].slice(0, 3);
      this.homeOffer = null;
      if (!ids.length) return;
      try {
        const { data } = await api("/voucher/list/batch", {
          params: { ids: ids.join(",") }, quiet: true,
        });
        const offers = data.filter(offer =>
          ids.includes(String(offer.shopId)) && offer.orderable !== false && !offer.type);
        this.homeOffer = offers.find(offer => offer.payValue === 0) || offers[0] || null;
      } catch {
        // 页尾推荐加载失败时保留发现页主体，避免用过期的券引导用户进店。
      }
    },
    updateChannel(key, value, defaultValue) {
      const url = new URL(location.href);
      if (value === defaultValue) url.searchParams.delete(key);
      else url.searchParams.set(key, value);
      url.hash = "";
      history.replaceState(history.state, "", url);
      this.browseUrl = url.pathname + url.search;
    },
    changeOfferFilter(filter) {
      if (!offerViews.includes(filter) || this.offerFilter === filter) return;
      this.offerFilter = filter;
      this.updateChannel("filter", filter, "all");
    },
    async changeFeed(feed) {
      if (!feedViews.includes(feed) || feed === this.homeView || this.blogLoading) return;
      if (feed === "follow" && !this.requireUser("/?feed=follow")) return;
      this.homeView = feed;
      this.updateChannel("feed", feed, "hot");
      if (feed !== "hot" && feed !== "follow") return;
      if (feed === this.feed) return;
      this.feed = feed;
      this.pageError = "";
      await this.loadBlogs(true);
    },
    async loadBlogs(reset = false) {
      if (this.blogLoading) {
        return;
      }
      this.blogLoading = true;
      this.pageError = "";
      if (reset) {
        this.blogs = [];
        this.blogPage = 1;
        this.feedLastId = Date.now();
        this.feedOffset = 0;
      }
      try {
        let endpoint = "/blog/hot";
        let params = { current: this.blogPage };
        if (this.page === "profile") {
          endpoint = this.isOwnProfile ? "/blog/of/me" : "/blog/of/user";
          params.id = query.get("id");
        } else if (this.feed === "follow") {
          if (!this.requireUser()) {
            return;
          }
          endpoint = "/blog/of/follow";
          params = { lastId: this.feedLastId, offset: this.feedOffset };
        }
        const result = await api(endpoint, { params });
        const rows =
          this.feed === "follow" && this.page !== "profile"
            ? (result.data && result.data.list) || []
            : result.data || [];
        if (this.page === "profile" && this.profileUser) {
          rows.forEach((blog) => {
            blog.name = blog.name || this.profileUser.nickName;
            blog.icon = blog.icon || this.profileUser.icon;
          });
        }
        this.blogs = this.blogs.concat(endpoint === "/blog/hot" ? spreadCovers(rows) : rows);
        if (this.page === "home" && rows.length) this.labelPlaces(rows);
        // 普通列表每页 10 条，关注流采用独立的时间游标，不能共用页长规则。
        this.blogHasMore = endpoint === "/blog/of/follow" ? rows.length > 0 : rows.length >= 10;
        this.blogPage += 1;
        if (result.data && result.data.minTime != null) {
          this.feedLastId = result.data.minTime;
          this.feedOffset = result.data.offset;
        }
      } catch (error) {
        this.pageError = error.message;
      } finally {
        this.blogLoading = false;
      }
    },
    async labelPlaces(rows) {
      // 门店名仅用于标注笔记来源。按批次补查，不逐篇访问详情或计入浏览统计。
      const ids = [...new Set(rows.map(note => note.shopId).filter(Boolean))];
      if (!ids.length) return;
      try {
        const { data } = await api("/shop/batch", { params: { ids: ids.join(",") }, quiet: true });
        const names = new Map(data.map(shop => [String(shop.id), shop.name]));
        rows.forEach(note => this.$set(note, "placeName", names.get(String(note.shopId))));
      } catch {
        // 补充信息暂时不可用时，笔记本身仍可阅读。
      }
    },
    async like(blog) {
      if (!this.requireUser() || blog.busy) {
        return;
      }
      this.$set(blog, "busy", true);
      try {
        const fresh = await toggleNoteLike(api, blog);
        this.$set(blog, "liked", fresh.liked);
        this.$set(blog, "isLike", fresh.isLike);
        if (this.page === "blog") await this.loadLikes();
      } catch (error) {
        this.showError(error);
      } finally {
        this.$set(blog, "busy", false);
      }
    },
    async loadShop() {
      const id = query.get("id");
      if (!/^\d+$/.test(id || "")) {
        throw new Error("店铺地址无效，请从店铺列表重新进入");
      }
      this.shop = (await api("/shop/" + id)).data;
      if (!this.shop) {
        throw new Error("没有找到这家店铺");
      }
      await Promise.all([
        api("/voucher/list/" + id)
          .then(({ data }) => { this.vouchers = data || []; })
          .catch(() => { this.notify("优惠券暂时加载失败，可刷新重试", "error"); }),
        this.loadShopNotes(true),
      ]);
    },
    async loadShopNotes(reset = false) {
      if (this.notesBusy) return;
      const keyword = reset ? this.noteQuery.trim() : this.noteFilter;
      if (keyword && (keyword.length < 2 || keyword.length > 40)) {
        this.notify("请输入 2 到 40 个字搜索笔记", "error");
        return;
      }
      const current = reset ? 1 : this.notesPage + 1;
      this.notesBusy = true;
      this.notesError = "";
      try {
        const result = await api(keyword ? "/blog/search" : "/blog/of/shop", {
          params: { shopId: this.shop.id, keyword, current },
        });
        this.shopBlogs = (reset ? [] : this.shopBlogs).concat(result.data || []);
        this.noteFilter = keyword;
        this.notesPage = current;
        this.notesTotal = Number(result.total || 0);
      } catch (error) {
        this.notesError = error.message;
      } finally {
        this.notesBusy = false;
      }
    },
    async loadLikes() {
      try {
        this.likedBy = (await api("/blog/likes/" + this.blog.id)).data || [];
      } catch {
        this.likedBy = [];
      }
    },
    async shopSummary(id) {
      // 补查关联门店不走记入访问量的详情接口。
      const { data } = await api("/shop/batch", { params: { ids: id } });
      return data?.find(shop => String(shop.id) === String(id)) || null;
    },
    async loadBlog() {
      const id = query.get("id");
      if (!/^\d+$/.test(id || "")) {
        throw new Error("笔记地址无效，请从首页重新进入");
      }
      this.blog = (await api("/blog/" + id)).data;
      if (!this.blog) {
        throw new Error("没有找到这篇笔记");
      }
      this.loadLikes();
      try {
        this.blogShop = await this.shopSummary(this.blog.shopId);
      } catch {
        /* The note remains readable if its shop is unavailable. */
      }
      if (this.user && String(this.user.id) !== String(this.blog.userId)) {
        this.following = Boolean(
          (await api("/follow/or/not/" + this.blog.userId)).data,
        );
      }
    },
    async toggleFollow() {
      if (!this.requireUser() || this.followingBusy) {
        return;
      }
      this.followingBusy = true;
      try {
        await api("/follow/" + this.blog.userId + "/" + !this.following, {
          method: "PUT",
        });
        this.following = !this.following;
        this.notify(this.following ? "已关注这位作者" : "已取消关注");
      } catch (error) {
        this.showError(error);
      } finally {
        this.followingBusy = false;
      }
    },
    async loadOffers(initial = false) {
      if (this.offerLoading || !this.offerHasMore) return;
      this.offerLoading = true;
      try {
        const page = this.offerShopsPage;
        const result = await api("/shop/catalog", {
          params: { page, size: 20, sort: "score" },
        });
        const total = Number(result.total);
        if (!Array.isArray(result.data) || !Number.isSafeInteger(total) || total < 0) {
          throw new Error("店铺列表暂时不可用，请重试");
        }
        const groups = new Map();
        for (const shop of result.data) {
          const id = String(shop.id);
          if (!groups.has(id)) groups.set(id, { shop, rows: [] });
        }
        if (groups.size) {
          const { data } = await api("/voucher/list/batch", {
            params: { ids: [...groups.keys()].join(",") },
          });
          if (!Array.isArray(data)) throw new Error("优惠列表暂时不可用，请重试");
          const seen = new Set(this.offers.map(voucher => String(voucher.id)));
          for (const voucher of data) {
            const group = groups.get(String(voucher.shopId));
            const id = String(voucher.id);
            if (!group || seen.has(id)) continue;
            // 限时券仍展示时段和不可领取的原因，按钮由服务端准入标记控制。
            if (voucher.orderable === false && voucher.type !== 1) continue;
            seen.add(id);
            group.rows.push({
              ...voucher, shopName: group.shop.name, cover: images(group.shop.images)[0], catalogPage: page,
            });
          }
        }
        // 整批成功后才合并列表并翻页，失败重试仍查询本页，不丢失已加载的券。
        this.offers = this.offers.concat([...groups.values()].flatMap(group => group.rows));
        this.offerShopsTotal = total;
        this.offerHasMore = groups.size > 0 && page * 20 < total;
        this.offerShopsPage = page + 1;
        this.pageError = "";
      } catch (error) {
        this.showError(error);
        if (initial === true) {
          throw error;
        }
      } finally {
        this.offerLoading = false;
      }
    },
    claim(voucher, catalogPage = 1) {
      // 追加页的券不在首次加载结果内，直接回到对应门店，避免逐页重放请求。
      const path = catalogPage > 1 ? "/shop-detail.html?id=" + voucher.shopId : location.pathname + location.search;
      if (this.claimBusy || !this.requireUser(path + "#voucher-" + voucher.id)) return;
      this.dialog = { kind: "claim", voucher };
    },
    async confirmClaim() {
      const voucher = this.dialog.voucher;
      this.dialog = null;
      this.claimBusy = String(voucher.id);
      try {
        const result = await api(
          "/voucher-order/" +
            (voucher.type ? "seckill/" : "ordinary/") +
            voucher.id,
          { method: "POST" },
        );
        location.assign(
          "/orders.html" +
            (voucher.type
              ? "?request=" + encodeURIComponent(String(result.data))
              : ""),
        );
      } catch (error) {
        if (error.authUnavailable) {
          this.showError(error);
        } else if (!error.status || error.status >= 500) {
          try {
            const existing = (
              await api("/voucher-order/of/voucher/" + voucher.id)
            ).data;
            if (existing) {
              location.assign("/orders.html");
              return;
            }
          } catch {
            /* Leave the uncertain result visible; do not automatically resubmit. */
          }
          this.notify("提交结果暂未确认，请到我的订单查看后再操作", "error");
        } else {
          this.showError(error);
        }
      } finally {
        this.claimBusy = "";
      }
    },
    async loadProfile() {
      if (!this.isOwnProfile && !/^[1-9]\d*$/.test(query.get("id"))) {
        throw new Error("作者地址无效，请从笔记重新进入");
      }
      this.profileUser = this.isOwnProfile
        ? this.user
        : (await api("/user/" + query.get("id"))).data;
      if (!this.profileUser) {
        throw new Error("这位用户暂时没有公开资料");
      }
      if (this.isOwnProfile) {
        // 邮箱状态查询失败时保留签到和笔记列表，用户可以单独重试这一项。
        this.loadEmailBinding();
      }
      await this.loadBlogs(true);
    },
    async logout() {
      try {
        await api("/user/logout", { method: "POST", quiet: true });
      } catch (error) {
        if (error.status !== 401) {
          this.showError(error);
          return;
        }
      }
      sessionStorage.removeItem("token");
      this.clearOrderSession();
      location.assign("/");
    },
    async loadOrders() {
      if (this.orderLoading) {
        return;
      }
      this.orderLoading = true;
      this.orderError = "";
      // 查询开关与加载列表并行。沙箱不可用时仍然可以查看订单和状态流水。
      this.loadSandboxStatus();
      try {
        const result = await api(this.heldOnly ? "/voucher-order/mine/vouchers" : "/voucher-order/mine", {
          params: { page: this.orderPage },
        });
        this.orders = result.data || [];
        this.orderTotal = Number(result.total || 0);
      } catch (error) {
        this.orderError = error.message;
      } finally {
        this.orderLoading = false;
      }
    },
    async switchOrders(held) {
      if (this.orderLoading || this.heldOnly === held) return;
      this.heldOnly = held;
      this.orders = [];
      this.orderTotal = 0;
      const url = new URL(location.href);
      if (held) url.searchParams.set("tab", "held");
      else url.searchParams.delete("tab");
      history.replaceState(null, "", url);
      await this.orderPageTo(1);
    },
    async confirmMock() {
      const order = this.dialog?.order;
      if (order?.mock_enabled !== true || this.paying || this.orderLoading || this.orderError) return;
      this.dialog = null;
      this.paying = true;
      try {
        await api("/voucher-order/" + order.order_id + "/pay/mock", {
          method: "POST",
          params: { expectedPayCents: order.pay_cents },
        });
        this.notify("模拟付款成功，未发生真实扣款");
      } catch (error) {
        this.showError(error);
      } finally {
        await this.loadOrders();
        this.paying = false;
      }
    },
    async loadSandboxStatus() {
      this.disableSandbox();
      const controller = new AbortController();
      this.sandboxController = controller;
      const enabled = await readSandboxEnabled(api, controller.signal);
      if (!controller.signal.aborted) {
        this.sandboxEnabled = enabled;
        this.channelReady = true;
      }
    },
    disableSandbox() {
      // 离开订单页、退出登录或重新加载时，旧请求和付款链接一并失效。
      this.sandboxController?.abort();
      this.sandboxController = null;
      this.sandboxEnabled = false;
      this.channelReady = false;
    },
    async orderPageTo(pageNumber) {
      this.orderPage = pageNumber;
      await this.loadOrders();
    },
    stopReservation() {
      this.reservationController?.abort();
      this.reservationController = null;
    },
    pauseInbox() {
      this.inboxController?.abort();
      this.inboxController = null;
      clearTimeout(this.inboxTimer);
      this.inboxTimer = null;
    },
    updateInboxConnection() {
      if (!this.user || this.pageHidden || document.hidden) {
        this.pauseInbox();
        return;
      }
      if (this.inboxSession !== sessionStorage.getItem("token")) {
        // 浏览器恢复旧页面时可能已经换了账号。先清理上一人的状态，重新走登录校验，
        // 禁止拿新令牌沿用旧账号的游标或在旧页面中合并另一个人的消息。
        this.clearOrderSession();
        this.user = null;
        location.reload();
        return;
      }
      if (!this.inboxSession || this.inboxController) return;
      const owner = this.inboxSession;
      const controller = new AbortController();
      this.inboxController = controller;
      followInbox({
        api, signal: controller.signal, after: this.inboxCursor,
        active: () => this.user && !document.hidden && !this.pageHidden &&
          sessionStorage.getItem("token") === owner,
        onCursor: (id) => {
          // 首次连接与消息列表并行请求。若列表先返回，补查两次请求之间可能新增的记录。
          if (this.inboxCursor == null) this.$refs.inbox?.checkStart(id);
          this.inboxCursor = id;
        },
        onReady: (count) => {
          this.countRequest?.abort();
          this.inboxUnread = count;
        },
        onMessage: (item) => {
          // 当前可见分类以外的通知也要更新总数。秒杀进度已有专门的提示和订单刷新，
          // 收件箱只更新角标与消息行，不额外弹窗或重复调用订单逻辑。
          this.$refs.inbox?.receive(item);
          if (this.inboxTimer == null) {
            // 断线补读可能连续返回整批消息，合并一小段时间内的重复计数查询。
            this.inboxTimer = setTimeout(() => {
              this.inboxTimer = null;
              if (!controller.signal.aborted) this.refreshUnread();
            }, 120);
          }
        },
      }).finally(() => {
        if (this.inboxController === controller) this.inboxController = null;
      });
    },
    async refreshUnread() {
      if (!this.user || this.pageHidden) return;
      // 多条消息连续标记已读时，仅允许最后一次查询更新导航角标。
      this.countRequest?.abort();
      const controller = new AbortController();
      this.countRequest = controller;
      const count = await unreadCount(api, controller.signal);
      if (!controller.signal.aborted) this.inboxUnread = count;
    },
    clearInboxCount() {
      this.pauseInbox();
      this.countRequest?.abort();
      this.inboxUnread = null;
    },
    visitMessage(path) {
      // 仅接收 inboxLink 依据消息类型与编号生成的站内地址。
      location.assign(path);
    },
    refreshVisibleSession() {
      this.updateInboxConnection();
      this.checkAdminLink();
    },
    hideAdminLink() {
      this.accessRequest?.abort();
      this.adminLink = false;
    },
    async checkAdminLink() {
      this.hideAdminLink();
      if (!this.user || this.pageHidden || document.hidden) return;
      const owner = sessionStorage.getItem("token");
      const request = this.accessRequest = new AbortController();
      const allowed = await showAdminLink(api, request.signal);
      if (!request.signal.aborted && owner === sessionStorage.getItem("token")) {
        this.adminLink = allowed;
      }
    },
    clearOrderSession() {
      this.favorites.reset();
      this.hideAdminLink();
      // 登出、令牌失效或切换身份时，一并移除订单数据与版本记录。
      // 避免恢复浏览器缓存时沿用前一个账号的订单号和结果。
      this.clearInboxCount();
      this.inboxSession = null;
      this.inboxCursor = null;
      this.stopReservation();
      this.disableSandbox();
      this.orders = [];
      this.orderTotal = 0;
      this.pendingRequest = null;
      this.requestMessage = "";
    },
    pauseReservation() {
      this.pageHidden = true;
      this.favorites.reset();
      this.hideAdminLink();
      this.clearInboxCount();
      this.stopReservation();
      this.disableSandbox();
    },
    resumeReservation(event) {
      this.pageHidden = false;
      if (!event.persisted) return;
      if ((this.inboxSession || null) !== sessionStorage.getItem("token")) {
        location.reload();
        return;
      }
      if (!["orders", "inbox", "profile", "favorites"].includes(this.page)) {
        this.favorites.reset(this.user?.id);
        this.checkAdminLink();
        this.updateInboxConnection();
        this.refreshUnread();
        return;
      }
      // 同一标签页可能已经退出或登录了另一个账号。返回旧页面时先重走登录校验，
      // 由后端按当前令牌判断请求归属，不能沿用旧页面缓存的用户和履约结果。
      this.clearOrderSession();
      this.profileUser = null;
      this.blogs = [];
      this.bindingOpen = false;
      this.emailBound = null;
      this.user = null;
      this.boot();
    },
    async refreshOrders() {
      // 手动刷新同时重新核对本次抢购。旧请求先取消，避免两条订阅并行更新页面。
      this.stopReservation();
      await this.loadOrders();
      this.watchRequest();
    },
    handleRefund(number) {
      // 返回退款编号只能说明已收到本次处理结果。成功与超时都重新读取本人订单，
      // 以服务端状态区分退款中和已退款，避免网络中断后仍按旧数据出示凭证。
      if (number) this.notify("退款编号 " + number + "，请查看最新订单状态。");
      else this.notify("暂未确认退款结果，请核对状态，出现「重试原退款」后再试。", "error");
      this.loadOrders();
    },
    watchRequest() {
      const id = query.get("request");
      if (!id || this.pageHidden || !this.user || this.page !== "orders") return;
      this.stopReservation();
      const controller = new AbortController();
      this.reservationController = controller;
      const owner = this.inboxSession;
      // 将已显示版本交给新的查询，避免刷新或浏览器恢复时被滞后的快照覆盖。
      followReservation({
        id,
        api,
        signal: controller.signal,
        active: () => this.user && owner === sessionStorage.getItem("token"),
        initial: this.pendingRequest,
        onChange: (next) => {
          this.pendingRequest = next;
          this.requestMessage = reservationMessages[next.state];
          if (next.state === "SUCCESS") this.loadOrders();
        },
        onError: (message) => {
          this.requestMessage = message;
        },
      });
    },
    cancelOrder(order) {
      this.dialog = { kind: "cancel", order };
    },
    async confirmCancel() {
      const order = this.dialog.order;
      this.dialog = null;
      try {
        await api("/voucher-order/" + order.order_id + "/cancel", {
          method: "POST",
        });
        await this.loadOrders();
        this.notify("订单已取消");
      } catch (error) {
        this.showError(error);
      }
    },
    finishLogin(token) {
      // 两种登录方式返回同一种令牌，沿用原有站内跳转校验。绑定操作不会替换登录令牌。
      sessionStorage.setItem("token", String(token));
      location.assign(safeReturn(query.get("return"), location.origin));
    },
    async loadEmailBinding() {
      if (!this.user || !this.isOwnProfile) return;
      this.bindingError = false;
      try {
        const result = await api("/user/email/bound");
        this.emailBound = result.data;
      } catch (error) {
        if (error.status !== 401) this.bindingError = true;
      }
    },
    finishBinding() {
      this.bindingOpen = false;
      this.emailBound = true;
      this.notify("邮箱绑定成功，下次可使用邮箱登录");
    },
    async loadPublishShops() {
      if (this.publishShopLoading) {
        return;
      }
      this.publishShopLoading = true;
      try {
        this.publishShops =
          (
            await api("/shop/catalog", {
              params: {
                keyword: this.shopQuery.trim(),
                size: 20,
                sort: "score",
              },
            })
          ).data || [];
        // 从门店进入时，目标可能不在评分排序的首屏。
        const id = this.draft.shopId;
        if (id && !this.publishShops.some((shop) => String(shop.id) === String(id))) {
          if (!/^[1-9]\d*$/.test(id)) {
            this.draft.shopId = "";
            throw new Error("店铺地址无效，请重新选择店铺");
          }
          const shop = await this.shopSummary(id);
          if (shop) this.publishShops.unshift(shop);
          else this.draft.shopId = "";
        }
      } catch (error) {
        if (!this.publishShops.some((shop) => String(shop.id) === String(this.draft.shopId))) {
          this.draft.shopId = "";
        }
        this.showError(error);
      } finally {
        this.publishShopLoading = false;
      }
    },
    async upload(event) {
      const files = Array.from(event.target.files || []);
      if (files.length + this.draft.pictures.length > 9) {
        this.notify("最多上传 9 张图片", "error");
        event.target.value = "";
        return;
      }
      if (
        files.some(
          (file) =>
            file.size > 5000000 || !/\.(jpg|jpeg|png|webp)$/i.test(file.name),
        )
      ) {
        this.notify("请选择 5 MB 以内的 JPG、PNG 或 WebP 图片", "error");
        event.target.value = "";
        return;
      }
      this.uploadBusy = true;
      try {
        for (const file of files) {
          const body = new FormData();
          body.append("file", file);
          const result = await api("/upload/blog", { method: "POST", body });
          this.draft.pictures.push(String(result.data));
        }
      } catch (error) {
        this.showError(error);
      } finally {
        this.uploadBusy = false;
        event.target.value = "";
      }
    },
    async removePicture(path) {
      try {
        await api("/upload/blog", { method: "DELETE", params: { name: path } });
        this.draft.pictures = this.draft.pictures.filter(
          (item) => item !== path,
        );
      } catch (error) {
        this.showError(error);
      }
    },
    async saveBlog() {
      if (
        !this.draft.title.trim() ||
        !this.draft.content.trim() ||
        !this.draft.shopId
      ) {
        this.notify("请填写标题、探店内容并选择关联店铺", "error");
        return;
      }
      if (this.publishBusy || this.uploadBusy) {
        return;
      }
      this.publishBusy = true;
      try {
        const result = await api("/blog", {
          method: "POST",
          body: {
            title: this.draft.title.trim(),
            content: this.draft.content.trim(),
            shopId: this.draft.shopId,
            images: this.draft.pictures.join(","),
          },
        });
        this.draftSaved = true;
        location.assign("/blog-detail.html?id=" + result.data);
      } catch (error) {
        this.showError(error);
      } finally {
        this.publishBusy = false;
      }
    },
  },
});

window.addEventListener("beforeunload", (event) => {
  if (
    page === "publish" &&
    !app.draftSaved &&
    (app.draft.title || app.draft.content || app.draft.pictures.length)
  ) {
    event.preventDefault();
    event.returnValue = "";
  }
});
