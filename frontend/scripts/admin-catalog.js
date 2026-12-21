import { editorialPhoto } from "./city-guide.js";
import { id as adminId } from "./admin-access.js";
import { money } from "./api.js";

const props = { api: { type: Function, required: true }, shopId: { default: "" } };
const covers = Object.entries({
  coffee: "咖啡", tea: "茶饮", bakery: "面包", hotpot: "火锅", grill: "烤肉",
  sushi: "寿司", noodles: "面食", music: "音乐", books: "图书", park: "户外",
}).map(([key, label]) => ({ path: "/assets/places/" + key + ".svg", label }));

function validId(value) {
  if (!Number.isSafeInteger(value) && typeof value !== "string") return false;
  return Boolean(adminId(String(value)));
}

function coverPath(shop) {
  const source = covers.find((item) => item.path === shop.images?.split(",")[0])?.path || "/assets/image-placeholder.svg";
  return editorialPhoto(source, shop.id);
}

// 直接读取指定门店，不走记录访客和热度的顾客详情接口。
async function fetchShop(api, id, signal) {
  if (!validId(id)) throw new Error("门店编号无效，请重新选择。");
  const { data } = await api("/shop/batch", { params: { ids: id }, signal });
  const shop = data?.find((row) => String(row.id) === String(id));
  if (!shop) throw new Error("找不到这家门店，请重新选择。");
  return shop;
}

const ShopDirectory = {
  props: { api: Function, picking: Boolean, disabled: Boolean },
  data: () => ({
    rows: [], types: [], total: 0, page: 1, size: 8, busy: false,
    keyword: "", typeId: "", applied: {}, error: "", typesError: false,
  }),
  mounted() {
    this.loadTypes();
    this.search();
  },
  beforeDestroy() {
    this.typeRequest?.abort();
    this.lookup?.abort();
  },
  methods: {
    coverPath,
    category(id) { return this.types.find((t) => String(t.id) === String(id))?.name || "分类 " + id; },
    async loadTypes() {
      this.typeRequest?.abort();
      const request = this.typeRequest = new AbortController();
      this.typesError = false;
      try {
        const { data } = await this.api("/shop-type/list", { signal: request.signal });
        if (request.signal.aborted) return;
        if (!Array.isArray(data) || !data.length) throw new Error();
        this.types = data;
        this.$emit("types", data);
      } catch {
        if (!request.signal.aborted) this.typesError = true;
      }
    },
    search() {
      this.applied = { keyword: this.keyword.trim(), typeId: this.typeId };
      return this.load(1);
    },
    async load(page) {
      this.lookup?.abort();
      const request = this.lookup = new AbortController();
      this.busy = true;
      this.error = "";
      this.rows = [];
      this.page = page;
      try {
        const result = await this.api("/shop/catalog", {
          params: { ...this.applied, page, size: this.size }, signal: request.signal,
        });
        if (request.signal.aborted) return;
        this.rows = result.data || [];
        this.total = Number(result.total || 0);
      } catch (error) {
        if (!request.signal.aborted) this.error = error.message;
      } finally {
        if (!request.signal.aborted) this.busy = false;
      }
    },
  },
  template: `
    <section class="admin-panel catalog-list">
      <div class="admin-head">
        <h2>{{ picking ? "选择发券门店" : "门店列表" }} <small v-if="!busy && !error">{{ total }} 家</small></h2>
        <button v-if="!picking" class="admin-btn primary" :disabled="disabled || !types.length" @click="$emit('create')">
          <i class="el-icon-plus" aria-hidden="true"></i> 新增门店
        </button>
      </div>
      <form class="catalog-search" @submit.prevent="search">
        <input type="search" aria-label="门店名称" v-model="keyword" maxlength="50" placeholder="输入门店名称" />
        <select aria-label="门店分类" v-model="typeId" @change="search">
          <option value="">所有分类</option>
          <option v-for="type in types" :key="type.id" :value="String(type.id)">{{ type.name }}</option>
        </select>
        <button class="admin-btn" :disabled="busy">查询</button>
      </form>
      <p v-if="typesError" class="admin-error" role="alert">门店分类暂时不可用。
        <button class="catalog-link" @click="loadTypes">重试</button>
      </p>
      <p v-if="busy" class="admin-hint" role="status">正在读取门店…</p>
      <p v-else-if="error" class="admin-error" role="alert">{{ error }}
        <button class="catalog-link" @click="load(page)">重新查询</button>
      </p>
      <template v-else>
        <p v-if="!rows.length" class="admin-hint">没有匹配的门店。</p>
        <table v-else class="admin-table catalog-shops">
          <thead><tr><th>门店</th><th>分类</th><th>商圈及地址</th><th>人均</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="shop in rows" :key="shop.id">
              <td><div class="catalog-name">
                <img :src="coverPath(shop)" alt="" />
                <div><strong>{{ shop.name }}</strong><small>编号 {{ shop.id }}</small></div>
              </div></td>
              <td><span class="catalog-chip">{{ category(shop.typeId) }}</span></td>
              <td><strong>{{ shop.area || "—" }}</strong><small>{{ shop.address }}</small></td>
              <td>{{ shop.avgPrice == null ? "—" : "¥" + shop.avgPrice }}</td>
              <td>
                <button v-if="picking" class="admin-btn" :disabled="disabled" @click="$emit('select', shop)">选择门店</button>
                <div v-else class="catalog-links">
                  <button class="catalog-link" :disabled="disabled || !types.length" @click="$emit('select', shop)">编辑</button>
                  <button class="catalog-link" :disabled="disabled" @click="$emit('issue', shop.id)">发券</button>
                  <button class="catalog-link" :disabled="disabled" @click="$emit('analytics', shop.id)">统计</button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
        <div v-if="page > 1 || total > size" class="catalog-pager">
          <button class="admin-btn" :disabled="page <= 1" @click="load(page-1)">上一页</button>
          <span class="admin-hint">第 {{ page }} 页</span>
          <button class="admin-btn" :disabled="page * size >= total || page >= 10000" @click="load(page+1)">下一页</button>
        </div>
      </template>
    </section>`,
};

function field(raw, name, limit, optional = false) {
  const value = String(raw ?? "").trim();
  if (!optional && !value) throw new Error("请填写" + name + "。");
  if (value.length > limit) throw new Error(name + "最多 " + limit + " 字。");
  return value;
}

function coordinate(raw, limit, label) {
  const text = String(raw).trim();
  if (!/^-?\d+(\.\d+)?$/.test(text) || Math.abs(Number(text)) > limit) {
    throw new Error(label + "须在 -" + limit + " 与 " + limit + " 之间。");
  }
  return Number(text);
}

function shopDraft(shop = {}) {
  return {
    id: shop.id, name: shop.name || "", typeId: String(shop.typeId || ""),
    area: shop.area || "", address: shop.address || "", openHours: shop.openHours || "",
    x: shop.x ?? "", y: shop.y ?? "", avgPrice: shop.avgPrice ?? "",
    covers: shop.images ? shop.images.split(",") : [],
  };
}

function shopBody(draft, types, original) {
  const name = field(draft.name, "门店名称", 128);
  if (!validId(draft.typeId) || !types.some((type) => String(type.id) === draft.typeId)) {
    throw new Error("请选择有效的门店分类。");
  }
  const avg = String(draft.avgPrice).trim();
  if (avg && (!/^\d+$/.test(avg) || Number(avg) > 1000000)) throw new Error("人均须为 0 至 1000000 的整数元。");
  if (!draft.covers.length || draft.covers.length > 9 ||
      draft.covers.some((path) => !covers.some((item) => item.path === path))) {
    throw new Error("请选择 1 至 9 张站内封面。");
  }
  const body = {
    name, typeId: draft.typeId, images: draft.covers.join(","),
    area: field(draft.area, "商圈", 128, true), address: field(draft.address, "地址", 255),
    x: coordinate(draft.x, 180, "经度"), y: coordinate(draft.y, 85.05112878, "纬度"),
    openHours: field(draft.openHours, "营业时间", 32, true),
  };
  if (avg) body.avgPrice = Number(avg);
  if (original) {
    if (!validId(original.id) || original.id !== draft.id) throw new Error("门店编号无效。");
    // 只更新表单中实际变动的字段，避免覆盖别的管理员刚保存的其他资料。
    for (const key of Object.keys(body)) {
      if (String(body[key]) === String(original[key] ?? "")) delete body[key];
    }
    if (!Object.keys(body).length) throw new Error("门店资料未修改。");
    body.id = original.id;
  }
  return body;
}

function uncertain(error) {
  return !error.status || error.status >= 500 || error.status === 408;
}

export const AdminShops = {
  props,
  components: { ShopDirectory },
  data: () => ({
    types: [], covers, draft: null, original: null, busy: false, error: "", saved: null, verify: false,
  }),
  mounted() {
    if (this.shopId) this.edit(this.shopId);
  },
  beforeDestroy() { this.request?.abort(); },
  methods: {
    editorialPhoto,
    issue(id) { this.$emit("navigate", { page: "vouchers", shopId: String(id) }); },
    chooseCover(path) {
      const selected = this.draft.covers;
      const index = selected.indexOf(path);
      if (index !== -1) selected.splice(index, 1);
      else if (selected.length < 9) selected.push(path);
    },
    close() {
      this.draft = this.original = null;
      this.error = "";
      this.verify = false;
      if (this.types.length === 0) this.$refs.list?.loadTypes();
    },
    async edit(id) {
      if (this.busy) return;
      this.saved = this.original = null;
      this.error = "";
      this.verify = false;
      if (id == null) {
        this.draft = shopDraft();
        return;
      }
      this.busy = true;
      const { signal } = this.request = new AbortController();
      try {
        const shop = await fetchShop(this.api, id, signal);
        if (signal.aborted) return;
        this.original = shop;
        this.draft = shopDraft(shop);
      } catch (error) {
        if (!signal.aborted) this.error = error.message;
      } finally {
        if (!signal.aborted) this.busy = false;
      }
    },
    async save() {
      if (this.busy || this.verify || !this.draft) return;
      this.error = "";
      let body;
      try {
        body = shopBody(this.draft, this.types, this.original);
      } catch (error) {
        this.error = error.message;
        return;
      }
      this.busy = true;
      const { signal } = this.request = new AbortController();
      try {
        const response = body.id != null
          ? await this.api("/shop", { method: "PUT", body, signal })
          : await this.api("/shop", { method: "POST", body, signal });
        if (signal.aborted) return;
        const id = body.id ?? response.data;
        if (!validId(id)) throw new Error();
        const name = body.name || this.original.name;
        this.saved = { name, id };
        this.close();
        const directory = this.$refs.list;
        if (directory) {
          directory.keyword = name.slice(0, 50);
          directory.typeId = "";
          directory.search();
        }
      } catch (error) {
        if (signal.aborted) return;
        this.verify = uncertain(error);
        this.error = this.verify ? "保存结果尚未确认，请返回列表核对后再操作。" : error.message;
      } finally {
        if (!signal.aborted) this.busy = false;
      }
    },
  },
  template: `
    <div class="admin-catalog">
      <div v-if="saved" class="catalog-success" role="status">
        <span>已保存「{{ saved.name }}」 · 编号 {{ saved.id }}</span>
        <button class="catalog-link" @click="issue(saved.id)">为该店发券 →</button>
      </div>
      <p v-if="error && !draft" class="admin-error" role="alert">{{ error }}</p>
      <shop-directory v-show="!draft" ref="list" :api="api" :disabled="busy" @types="types=$event"
        @create="edit()" @select="edit($event.id)" @issue="issue"
        @analytics="$emit('navigate', { page: 'analytics', shopId: String($event) })"></shop-directory>
      <section v-if="draft" class="admin-panel">
        <div class="admin-head">
          <h2>{{ draft.id ? '编辑门店' : '新增门店' }} <small v-if="draft.id">编号 {{ draft.id }}</small></h2>
          <button class="catalog-link" :disabled="busy" @click="close">返回列表</button>
        </div>
        <form class="admin-form catalog-editor" :aria-busy="String(busy)" @submit.prevent="save">
          <label class="admin-field">门店名称
            <input name="name" maxlength="128" v-model="draft.name" required />
          </label>
          <label class="admin-field">门店分类
            <select name="typeId" v-model="draft.typeId" required>
              <option value="" disabled>请选择分类</option>
              <option v-for="type in types" :key="type.id" :value="String(type.id)">{{ type.name }}</option>
            </select>
          </label>
          <label class="admin-field">商圈
            <input name="area" v-model="draft.area" maxlength="128" placeholder="选填" />
          </label>
          <label class="admin-field">详细地址
            <input name="address" v-model="draft.address" maxlength="255" required />
          </label>
          <label class="admin-field">经度
            <input name="x" type="number" min="-180" max="180" step="any" v-model="draft.x" required placeholder="如 120.1581" />
          </label>
          <label class="admin-field">纬度
            <input name="y" type="number" min="-85.05112878" max="85.05112878" step="any" v-model="draft.y" required placeholder="如 30.2514" />
          </label>
          <label class="admin-field">人均消费（元）
            <input name="avgPrice" type="number" min="0" max="1000000" v-model="draft.avgPrice" :placeholder="draft.id ? '留空保留原值' : '选填'" />
          </label>
          <label class="admin-field">营业时间
            <input name="openHours" maxlength="32" v-model="draft.openHours" placeholder="选填，如 09:00–18:00" />
          </label>
          <div class="admin-wide">
            <div class="admin-head">
              <strong>门店封面</strong>
              <button class="catalog-link" type="button" @click="draft.covers=[]">清空重选</button>
            </div>
            <p class="admin-hint">按选择顺序展示，第一张用作封面。最多选择 9 张。</p>
            <div class="catalog-covers" role="group" aria-label="门店封面">
              <button v-for="item in covers" :key="item.path" type="button"
                :aria-pressed="String(draft.covers.includes(item.path))"
                :disabled="draft.covers.length >= 9 && !draft.covers.includes(item.path)" @click="chooseCover(item.path)">
                <img :src="editorialPhoto(item.path, draft.id)" alt="" />{{ item.label }}
                <span v-if="draft.covers.includes(item.path)">{{ draft.covers.indexOf(item.path)+1 }}</span>
              </button>
            </div>
          </div>
          <p v-if="error" class="admin-wide admin-error" role="alert">{{ error }}</p>
          <div class="admin-wide catalog-actions">
            <button class="admin-btn" type="button" :disabled="busy" @click="close">取消</button>
            <button class="admin-btn primary" :disabled="busy || verify">{{ busy ? '保存中…' : '保存门店' }}</button>
          </div>
        </form>
      </section>
    </div>`,
};

// 从十进制文本拼出分，避免 19.99 * 100 等浮点运算影响支付金额。
function cents(value, label) {
  const text = String(value).trim();
  if (!/^\d{1,6}(\.\d{1,2})?$/.test(text)) throw new Error(label + "请填写元，最多两位小数。");
  const [whole, fraction = ""] = text.split(".");
  return Number(whole) * 100 + Number(fraction.padEnd(2, "0"));
}

// datetime-local 直接录入服务端墙钟时间。以 UTC 做纯日期校验，不使用浏览器时区换算。
function localTime(raw) {
  const value = raw.length === 16 ? raw + ":00" : raw;
  if (/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}$/.test(value)) {
    const time = Date.parse(value + "Z");
    if (Number.isFinite(time) && new Date(time).toISOString().slice(0, 19) === value) return value;
  }
  throw new Error("请按页面标明的时区填写有效时间。");
}

function voucherBody(draft, id, serverNow) {
  if (!validId(id)) throw new Error("请重新选择门店。");
  const title = field(draft.title, "券标题", 100);
  if (!title.startsWith("【演示】") && title.length > 96) throw new Error("券标题须为系统前缀预留 4 字。");
  const body = {
    shopId: id, title, subTitle: field(draft.subTitle, "副标题", 200, true),
    rules: field(draft.rules, "使用规则", 1000),
    payValue: cents(draft.payValue, "售价"), actualValue: cents(draft.actualValue, "面值"),
  };
  if (body.actualValue <= 0 || body.actualValue > 10000000) throw new Error("面值须大于 0 且不超过 10 万元。");
  if (body.payValue > body.actualValue) throw new Error("售价不能超过面值。");
  if (draft.flash) {
    if (!/^[1-9]\d{0,5}$/.test(draft.stock) || Number(draft.stock) > 100000) {
      throw new Error("库存须为 1 至 100000 之间的整数。");
    }
    body.stock = Number(draft.stock);
    body.beginTime = localTime(draft.beginTime);
    body.endTime = localTime(draft.endTime);
    if (body.beginTime >= body.endTime) throw new Error("结束时间必须晚于开始时间。");
    if (Date.parse(body.endTime + "Z") <= serverNow) throw new Error("结束时间已过，请调整活动时段。");
  }
  return body;
}

export const AdminVouchers = {
  props,
  components: { ShopDirectory },
  data: () => ({
    shop: null, vouchers: [], draft: null, review: null, created: null,
    allowed: false, checking: false, loading: false, saving: false, verify: false,
    error: "", listError: "", zone: "", serverClock: 0,
  }),
  mounted() { this.initialize(); },
  beforeDestroy() {
    this.request?.abort();
    this.listRequest?.abort();
  },
  methods: {
    money, coverPath,
    displayTime(raw) { return raw ? raw.slice(0, 19).replace("T", " ") : "—"; },
    inventory(id) { this.$emit("navigate", { page: "inventory", voucherId: String(id) }); },
    async initialize() {
      if (this.checking || this.saving) return;
      this.checking = true;
      this.error = "";
      this.allowed = false;
      const { signal } = this.request = new AbortController();
      try {
        const { data } = await this.api("/voucher/manage/capabilities", { signal });
        if (signal.aborted) return;
        if (data?.can_create_voucher !== true) throw new Error("当前账号没有发券权限。");
        // 后端返回无时区 ISO 日期、服务器原时区。用时差校验活动是否已结束。
        const server = Date.parse(String(data.server_time) + "Z");
        if (!data.server_zone || !Number.isFinite(server)) throw new Error("服务端时钟暂不可用。");
        this.zone = data.server_zone;
        this.serverClock = server - Date.now();
        this.allowed = true;
        if (this.shopId) {
          const shop = await fetchShop(this.api, this.shopId, signal);
          if (!signal.aborted) await this.select(shop);
        }
      } catch (error) {
        if (!signal.aborted) this.error = error.message;
      } finally {
        if (!signal.aborted) this.checking = false;
      }
    },
    select(shop) {
      if (!this.allowed || this.saving) return;
      this.listRequest?.abort();
      this.shop = shop;
      this.vouchers = [];
      this.created = null;
      this.error = this.listError = "";
      this.loading = false;
      if (shop) return this.refresh();
    },
    async refresh() {
      if (!this.shop || !this.allowed) return;
      const id = this.shop.id;
      this.listRequest?.abort();
      const { signal } = this.listRequest = new AbortController();
      this.listError = "";
      this.loading = true;
      try {
        const { data } = await this.api("/voucher/list/" + id, { signal });
        if (!signal.aborted) this.vouchers = (data || []).filter((v) => String(v.shopId) === String(id));
      } catch (error) {
        if (!signal.aborted) this.listError = error.message;
      } finally {
        if (!signal.aborted) this.loading = false;
      }
    },
    compose() {
      if (!this.allowed || !this.shop || this.saving) return;
      this.created = null;
      this.error = "";
      this.draft = {
        flash: false, title: "", subTitle: "", rules: "", actualValue: "", payValue: "",
        stock: "", beginTime: "", endTime: "",
      };
    },
    close() {
      if (this.saving) return;
      this.draft = this.review = null;
      this.error = "";
      if (this.verify) this.refresh();
      this.verify = false;
    },
    preview() {
      if (!this.allowed || this.saving || this.verify || !this.draft) return;
      this.error = "";
      try {
        this.review = voucherBody(this.draft, this.shop.id, Date.now() + this.serverClock);
      } catch (error) {
        this.error = error.message;
      }
    },
    async issue() {
      const body = this.review;
      if (this.saving || this.verify || !this.allowed || !body || this.shop?.id !== body.shopId) return;
      const flash = body.stock != null;
      if (flash && Date.parse(body.endTime + "Z") <= Date.now() + this.serverClock) {
        this.error = "结束时间已过，请返回修改。";
        return;
      }
      this.error = "";
      this.saving = true;
      const { signal } = this.request = new AbortController();
      try {
        const { data } = await this.api(flash ? "/voucher/seckill" : "/voucher", { method: "POST", body, signal });
        if (signal.aborted) return;
        if (!validId(data)) throw new Error();
        this.created = { id: data, title: body.title, flash };
        this.draft = this.review = null;
        this.refresh();
      } catch (error) {
        if (signal.aborted) return;
        this.verify = uncertain(error);
        this.error = this.verify ? "发券结果尚未确认，请返回券列表核对，避免重复发券。" : error.message;
      } finally {
        if (!signal.aborted) this.saving = false;
      }
    },
  },
  template: `
    <div class="admin-catalog">
      <p v-if="checking" class="admin-hint" role="status">正在核对发券权限与门店…</p>
      <p v-else-if="error && !draft" class="admin-error" role="alert">{{ error }}
        <button v-if="!allowed" class="catalog-link" @click="initialize">重新查询</button>
      </p>
      <template v-if="allowed && !checking">
        <shop-directory v-if="!shop" picking :api="api" @select="select"></shop-directory>
        <template v-else>
          <div class="admin-panel admin-head catalog-location">
            <div class="catalog-name">
              <img :src="coverPath(shop)" alt="" />
              <div><strong>{{ shop.name }}</strong><small>编号 {{ shop.id }} · {{ shop.address }}</small></div>
            </div>
            <button v-if="!draft" class="admin-btn" @click="select(null)">更换门店</button>
            <button v-else class="catalog-link" :disabled="saving" @click="close">返回券列表</button>
          </div>
          <section v-if="!draft" class="admin-panel">
            <div class="admin-head">
              <h2>门店优惠券</h2>
              <div class="catalog-links">
                <button class="catalog-link" :disabled="loading" @click="refresh">刷新</button>
                <button class="admin-btn primary" @click="compose">新建优惠券</button>
              </div>
            </div>
            <div v-if="created" class="catalog-success" role="status">
              <span>已创建「{{ created.title }}」 · 编号 {{ created.id }}。{{ created.flash ? "活动已提交发布。" : "" }}列表同步可能稍有延迟。</span>
              <button v-if="created.flash" class="catalog-link" @click="inventory(created.id)">核对库存 →</button>
            </div>
            <p v-if="listError" class="admin-error" role="alert">{{ listError }}</p>
            <p v-else-if="loading" class="admin-hint" role="status">正在查询优惠券…</p>
            <p v-else-if="!vouchers.length" class="admin-hint">这家门店暂无上架券。</p>
            <template v-else>
              <p class="admin-hint">显示当前上架的优惠券。限时活动按 {{ zone }} 时间展示。</p>
              <article v-for="item in vouchers" :key="item.id" class="catalog-ticket">
                <div class="catalog-face">
                  <strong>¥{{ money(item.actualValue) }}</strong>
                  <small>{{ item.payValue === 0 ? '免费领取' : '售价 ¥' + money(item.payValue) }}</small>
                </div>
                <div>
                  <small>{{ item.type === 1 ? '限时券' : '普通券' }} · 编号 {{ item.id }}</small>
                  <h3>{{ item.title }}</h3>
                  <p v-if="item.subTitle">{{ item.subTitle }}</p>
                  <p v-if="item.type === 1">{{ displayTime(item.beginTime) }} 至 {{ displayTime(item.endTime) }}</p>
                  <details v-if="item.rules"><summary>使用规则</summary><p>{{ item.rules }}</p></details>
                </div>
                <div class="catalog-status">
                  <span class="catalog-chip" :class="{ muted: !item.orderable }">{{ item.orderable ? '可领取' : '暂不可领' }}</span>
                  <button v-if="item.type === 1" class="catalog-link" @click="inventory(item.id)">库存 {{ item.stock }} · 核对 →</button>
                </div>
              </article>
            </template>
          </section>
          <section v-else class="admin-panel">
            <h2>{{ review ? '确认发券信息' : '新建优惠券' }}</h2>
            <form v-if="!review" class="admin-form catalog-editor" @submit.prevent="preview">
              <div class="admin-wide catalog-choice" role="group" aria-label="优惠券类型">
                <button type="button" :aria-pressed="String(!draft.flash)" @click="draft.flash=false">普通券</button>
                <button type="button" :aria-pressed="String(draft.flash)" @click="draft.flash=true">限时券</button>
              </div>
              <label class="admin-field">券标题
                <input name="title" v-model="draft.title" maxlength="96" required placeholder="如 双人下午茶抵用券" />
                <span class="admin-hint">系统将添加「【演示】」前缀。</span>
              </label>
              <label class="admin-field">副标题
                <input name="subTitle" v-model="draft.subTitle" maxlength="200" placeholder="选填" />
              </label>
              <label class="admin-field">面值（元）
                <input name="actualValue" inputmode="decimal" v-model="draft.actualValue" required placeholder="0.01 至 100000" />
              </label>
              <label class="admin-field">售价（元）
                <input name="payValue" inputmode="decimal" v-model="draft.payValue" required placeholder="免费券填 0" />
              </label>
              <label class="admin-field admin-wide">使用规则
                <textarea name="rules" v-model="draft.rules" maxlength="1000" rows="3" required placeholder="说明可用范围、使用条件和限制"></textarea>
              </label>
              <template v-if="draft.flash">
                <label class="admin-field">发放库存（张）
                  <input name="stock" type="number" v-model="draft.stock" min="1" max="100000" required />
                </label>
                <p class="admin-hint catalog-zone">使用服务器时区 {{ zone }}，请按该时区填写起止时间。</p>
                <label class="admin-field">开始时间
                  <input name="beginTime" v-model="draft.beginTime" type="datetime-local" step="1" required />
                </label>
                <label class="admin-field">结束时间
                  <input name="endTime" v-model="draft.endTime" type="datetime-local" step="1" required />
                </label>
              </template>
              <p v-if="error" class="admin-wide admin-error" role="alert">{{ error }}</p>
              <div class="admin-wide catalog-actions">
                <button type="button" class="admin-btn" @click="close">取消</button>
                <button class="admin-btn primary">核对发券信息</button>
              </div>
            </form>
            <template v-else>
              <article class="catalog-ticket">
                <div class="catalog-face">
                  <strong>¥{{ money(review.actualValue) }}</strong>
                  <small>{{ review.payValue === 0 ? '免费领取' : '售价 ¥' + money(review.payValue) }}</small>
                </div>
                <div>
                  <small>{{ review.stock ? '限时券 · ' + review.stock + ' 张' : '普通券' }}</small>
                  <h3>{{ review.title.startsWith("【演示】") ? review.title : "【演示】" + review.title }}</h3>
                  <p>{{ review.subTitle }}</p>
                  <p v-if="review.stock">{{ displayTime(review.beginTime) }} 至 {{ displayTime(review.endTime) }}（{{ zone }}）</p>
                  <p>{{ review.rules }}</p>
                </div>
              </article>
              <p class="admin-hint">确认后将在「{{ shop.name }}」{{ review.stock ? "创建限时券并提交发布任务。" : "上架此普通券。" }}</p>
              <p v-if="error" class="admin-error" role="alert">{{ error }}</p>
              <div class="catalog-actions">
                <button v-if="verify" class="admin-btn" @click="close">查看券列表</button>
                <template v-else>
                  <button class="admin-btn" :disabled="saving" @click="review=null; error=''">返回修改</button>
                  <button class="admin-btn primary" :disabled="saving" @click="issue">{{ saving ? '提交中…' : '确认发券' }}</button>
                </template>
              </div>
            </template>
          </section>
        </template>
      </template>
    </div>`,
};
