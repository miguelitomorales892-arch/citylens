// 手机登录、邮箱登录和绑定都需要输入验证码。复用表单可以统一处理倒计时、
// 防重复提交及错误提示。只有个人主页会开启 binding，绑定成功后沿用当前会话。
Vue.component("verification-form", {
  props: {
    api: { type: Function, required: true },
    binding: Boolean,
  },
  data() {
    return {
      channel: this.binding ? "email" : "phone",
      phone: "",
      email: "",
      code: "",
      sending: false,
      submitting: false,
      error: "",
      notice: "",
      // 两种渠道各自限流。切换回原渠道时保留到期时间，防止重置倒计时。
      retryAt: { phone: 0, email: 0 },
      now: Date.now(),
    };
  },
  computed: {
    busy() {
      return this.sending || this.submitting;
    },
    countdown() {
      return Math.max(0, Math.ceil((this.retryAt[this.channel] - this.now) / 1000));
    },
  },
  beforeDestroy() {
    clearInterval(this.timer);
  },
  methods: {
    switchChannel(channel) {
      if (this.binding || this.busy || channel === this.channel) return;
      this.channel = channel;
      this.resetCode();
    },
    resetCode() {
      // 改了收件人或渠道后旧码不再适用。验证码仅在本表单短暂保留，
      // 不拼进地址栏、日志、浏览器存储或成功消息。
      this.code = "";
      this.notice = "";
      this.error = "";
    },
    validAccount() {
      // 浏览器提前提示常见输入错误。邮箱规范化、绑定归属和限流由服务端最终判定。
      if (this.channel === "email") {
        if (/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(this.email.trim())) return true;
        this.error = "请输入有效的邮箱地址";
      } else {
        // 发送与登录都使用服务端 RegexPatterns.PHONE_REGEX 认可的号段。
        if (/^1([38][0-9]|4[579]|5[0-35-9]|66|7[0135678]|9[89])\d{8}$/.test(this.phone.trim())) return true;
        this.error = "请输入正确的 11 位手机号码";
      }
      return false;
    },
    startCountdown() {
      // 切到后台后浏览器可能降低计时器频率，按截止时间计算剩余秒数更准确。
      // 只有服务端接受发送请求才计时，发送失败时用户可以修正地址再试。
      this.now = Date.now();
      this.retryAt[this.channel] = this.now + 60000;
      clearInterval(this.timer);
      this.timer = setInterval(() => {
        this.now = Date.now();
        if (this.now >= Math.max(this.retryAt.phone, this.retryAt.email)) {
          clearInterval(this.timer);
        }
      }, 1000);
    },
    async sendCode() {
      if (this.busy || this.countdown || !this.validAccount()) return;
      this.sending = true;
      this.resetCode();
      try {
        if (this.channel === "email") {
          // 两个用途必须明确区分。绑定码还与当前用户关联，用户身份由请求头令牌确定。
          await this.api("/user/email/code", {
            method: "POST",
            body: { email: this.email.trim(), purpose: this.binding ? "BIND" : "LOGIN" },
          });
          this.notice = "请求已提交，请查收邮件并使用最新验证码。";
        } else {
          // 保留手机号接口的查询参数，避免改变现有客户端的请求协议。
          await this.api("/user/code", {
            method: "POST",
            params: { phone: this.phone.trim() },
          });
          this.notice = "验证码已生成，请按当前演示环境的说明获取。";
        }
        this.startCountdown();
      } catch (error) {
        this.error = error.message;
      } finally {
        this.sending = false;
      }
    },
    async submit() {
      if (this.busy || !this.validAccount()) return;
      const code = this.code.trim();
      // 验证码按字符串提交，保留开头的 0。
      if (!/^\d{6}$/.test(code)) {
        this.error = "请填写 6 位验证码";
        return;
      }
      this.submitting = true;
      this.resetCode();
      try {
        if (this.binding) {
          await this.api("/user/email/bind", {
            method: "POST",
            body: { email: this.email.trim(), code },
          });
          this.$emit("bound");
          return;
        }
        const useEmail = this.channel === "email";
        const result = await this.api(useEmail ? "/user/email/login" : "/user/login", {
          method: "POST",
          body: useEmail ? { email: this.email.trim(), code } : { phone: this.phone.trim(), code },
        });
        if (!result.data) {
          this.error = "未取得登录凭证，请重新登录";
          return;
        }
        this.$emit("logged-in", result.data);
      } catch (error) {
        this.error = error.message;
      } finally {
        this.submitting = false;
      }
    },
  },
  template: `
    <form class="verification-form" @submit.prevent="submit">
      <div v-if="!binding" class="login-channels" role="group" aria-label="登录方式">
        <button type="button" :disabled="busy" :aria-pressed="channel === 'phone'"
          @click="switchChannel('phone')">手机号登录</button>
        <button type="button" :disabled="busy" :aria-pressed="channel === 'email'"
          @click="switchChannel('email')">邮箱登录</button>
      </div>
      <template v-if="channel === 'phone'">
        <label for="phone">手机号码</label>
        <div class="input-with-prefix">
          <span>+86</span>
          <input id="phone" key="phone" v-model="phone" type="tel" maxlength="11"
            autocomplete="tel-national" placeholder="请输入手机号码"
            :disabled="busy" @input="resetCode" required />
        </div>
      </template>
      <template v-else>
        <label for="email">邮箱地址</label>
        <div class="input-with-prefix">
          <i class="el-icon-message" aria-hidden="true"></i>
          <input id="email" key="email" v-model="email" type="email" maxlength="254" autocomplete="email"
            :placeholder="binding ? '请输入要绑定的邮箱' : '请输入已绑定的邮箱'"
            :disabled="busy" @input="resetCode" required />
        </div>
      </template>
      <label for="code">验证码</label>
      <div class="code-input">
        <input id="code" v-model="code" inputmode="numeric" maxlength="6" autocomplete="one-time-code"
          placeholder="6 位验证码" :disabled="busy" required />
        <button class="text-button" type="button" :disabled="busy || countdown > 0" @click="sendCode">
          {{ sending ? '正在获取…' : countdown ? countdown + ' 秒后重试' : '获取验证码' }}
        </button>
      </div>
      <p v-if="error" class="form-error" role="alert">{{ error }}</p>
      <p v-else-if="notice" class="verification-notice" role="status">{{ notice }}</p>
      <button class="button primary full-width" :disabled="busy" type="submit">
        {{ binding ? (submitting ? '正在绑定…' : '确认绑定') : (submitting ? '正在登录…' : '登录，开始发现') }}
        <i class="el-icon-right" aria-hidden="true"></i>
      </button>
      <p v-if="!binding" class="login-hint">
        {{ channel === 'email' ? '还没绑定邮箱？先用手机号登录，再到个人主页绑定邮箱。' : '首次使用手机号登录将创建账号。登录后可在个人主页绑定邮箱。' }}
      </p>
    </form>
  `,
});
