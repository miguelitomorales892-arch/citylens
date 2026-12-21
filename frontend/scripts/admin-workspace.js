import { AdminShops, AdminVouchers } from "./admin-catalog.js";
import { AdminOps } from "./admin-ops.js";
import { parseSection, sections, sectionHash } from "./admin-routes.js";

export function mount(root, api, userId) {
  const el = document.createElement("div");
  root.append(el);
  return new Vue({
    el,
    components: { AdminShops, AdminVouchers, AdminOps },
    data: { userId, sections, ...parseSection(location.hash), leaving: false, error: "" },
    created() {
      this.sync();
      window.addEventListener("hashchange", this.sync);
    },
    beforeDestroy() {
      window.removeEventListener("hashchange", this.sync);
    },
    methods: {
      api,
      sync() {
        Object.assign(this, parseSection(location.hash));
        document.title = this.section.title + " · 觅城管理后台";
        window.scrollTo(0, 0);
      },
      navigate(options) { location.hash = sectionHash(options); },
      async logout() {
        if (this.leaving) return;
        this.leaving = true;
        try {
          await api("/user/logout", { method: "POST" });
          sessionStorage.removeItem("token");
          location.replace("/");
        } catch {
          this.error = "退出失败，请重试。";
          this.leaving = false;
        }
      },
    },
    template: `
      <div class="console">
        <header class="console-top">
          <div>
            <a href="/" class="console-brand" aria-label="觅城首页">
              <img src="/assets/favicon.svg" alt="" width="36" height="36">觅城
            </a>
            <span class="console-title">管理后台</span>
            <a class="console-home" href="/"><i class="el-icon-back" aria-hidden="true"></i> 返回前台</a>
            <span class="console-user"><i class="el-icon-user" aria-hidden="true"></i> 管理员 {{ userId }}</span>
            <button :disabled="leaving" @click="logout"><i class="el-icon-switch-button" aria-hidden="true"></i> 退出</button>
          </div>
        </header>
        <div class="console-frame">
          <aside>
            <nav aria-label="管理功能">
              <template v-for="(item, index) in sections">
                <h2 v-if="!index || sections[index - 1].group !== item.group" :key="item.group">{{ item.group }}</h2>
                <a :key="item.page" :href="'#' + item.page" :aria-current="section.page === item.page ? 'page' : null">
                  <i :class="'el-icon-' + item.icon" aria-hidden="true"></i>{{ item.title }}
                </a>
              </template>
            </nav>
          </aside>
          <main>
            <p v-if="error" role="alert" class="admin-error">{{ error }}</p>
            <div class="console-heading">
              <h1>{{ section.title }}</h1>
              <p>{{ section.hint }}</p>
            </div>
            <admin-shops v-if="section.page === 'shops'" :api="api" :key="'shops'+shopId"
              :shop-id="shopId" @navigate="navigate"></admin-shops>
            <admin-vouchers v-else-if="section.page === 'vouchers'" :api="api" :key="'vouchers'+shopId"
              :shop-id="shopId" @navigate="navigate"></admin-vouchers>
            <admin-ops v-else :key="section.page+'-'+shopId+'-'+voucherId" :api="api"
              :section="section.page" :voucher-id="voucherId" :shop-id="shopId" @navigate="navigate"></admin-ops>
          </main>
        </div>
      </div>`,
  });
}
