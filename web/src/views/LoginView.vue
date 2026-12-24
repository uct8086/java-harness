<script setup>
import { shallowRef } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { login } from '@/api/client'

const router = useRouter()
const route = useRoute()
const username = shallowRef('')
const password = shallowRef('')
const error = shallowRef('')
const loading = shallowRef(false)

async function onSubmit() {
  if (!username.value.trim() || !password.value) {
    error.value = '请输入用户名和密码'
    return
  }
  loading.value = true
  error.value = ''
  try {
    await login(username.value.trim(), password.value)
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/'
    router.replace(redirect)
  } catch (e) {
    error.value = e.response?.data?.error || '登录失败，请重试'
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <section class="login-brand" aria-label="产品标识">
      <div class="brand-top">
        <span class="brand-mark serif" aria-hidden="true">U8</span>
        <p class="brand-kicker mono">UCT8086 · AGENT HARNESS / CONSOLE</p>
      </div>
      <div class="brand-main">
        <h1 class="brand-title">UCT8086-AI<br />Harness Console</h1>
        <p class="brand-lead">
          多模型 Agent 运行时 · 知识档案 · 技能与记忆 · MCP 工具编排。离线内网可用，不依赖外部资源。
        </p>
        <div class="brand-meta mono" aria-hidden="true">
          <span>MYSQL TRUTH SOURCE</span>
          <span>PGVECTOR ARCHIVE</span>
          <span>SSE STREAM</span>
        </div>
      </div>
      <div class="brand-foot">
        <span class="stamp-chip mono">
          <span class="stamp-dot" aria-hidden="true"></span>
          INTERNAL CONSOLE · SECURE SESSION
        </span>
      </div>
    </section>

    <section class="login-panel">
      <form class="login-card" @submit.prevent="onSubmit">
        <div class="login-heading">
          <p class="page-kicker">AUTHENTICATION / SIGN IN</p>
          <h2 class="login-title">登录控制台</h2>
          <p class="login-sub">使用你的 harness 账号进入工作台。</p>
        </div>

        <div class="field">
          <label class="label" for="login-username">用户名</label>
          <input
            id="login-username"
            v-model="username"
            class="input"
            type="text"
            placeholder="请输入用户名"
            autocomplete="username"
            :disabled="loading"
          />
        </div>

        <div class="field">
          <label class="label" for="login-password">密码</label>
          <input
            id="login-password"
            v-model="password"
            class="input"
            type="password"
            placeholder="请输入密码"
            autocomplete="current-password"
            :disabled="loading"
          />
        </div>

        <p v-if="error" class="notice notice-err" role="alert">{{ error }}</p>

        <button type="submit" class="btn btn-primary login-submit" :disabled="loading">
          {{ loading ? '登录中…' : '进入工作台 →' }}
        </button>

        <p class="login-foot mono">COOKIE AUTH · SESSION PERSISTED</p>
      </form>
    </section>
  </div>
</template>

<style scoped>
.login-page {
  min-height: 100vh;
  display: grid;
  grid-template-columns: minmax(0, 1.05fr) minmax(0, .95fr);
  background: var(--paper);
}

.login-brand {
  position: relative;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 32px;
  padding: clamp(32px, 6vw, 72px);
  color: var(--ink-text);
  background:
    radial-gradient(circle at 12% 8%, rgba(180, 83, 9, .24), transparent 26rem),
    radial-gradient(rgba(255, 255, 255, .055) 0.6px, transparent 0.6px) 0 0 / 18px 18px,
    linear-gradient(160deg, #18203a 0%, #10162a 62%, #0d1222 100%);
  overflow: hidden;
}

.login-brand::after {
  content: "";
  position: absolute;
  inset: 0;
  pointer-events: none;
  background: linear-gradient(90deg, transparent 49.8%, rgba(255, 255, 255, .05) 50%, transparent 50.2%);
  background-size: 100% 100%;
}

.brand-top,
.brand-main,
.brand-foot {
  position: relative;
  z-index: 1;
}

.brand-top {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}

.brand-mark {
  display: inline-grid;
  place-items: center;
  width: 44px;
  height: 44px;
  border: 1px solid rgba(245, 194, 123, .6);
  border-radius: 8px;
  background: rgba(180, 83, 9, .18);
  color: #f5c27b;
  font-size: 19px;
  font-weight: 600;
  letter-spacing: -.02em;
  box-shadow: inset 0 0 0 2px rgba(16, 22, 42, .5);
}

.brand-kicker {
  font-size: 10px;
  letter-spacing: .2em;
  color: rgba(236, 231, 217, .62);
}

.brand-main {
  display: flex;
  flex-direction: column;
  gap: 18px;
  max-width: 34ch;
}

.brand-title {
  font-family: var(--font-serif);
  font-size: clamp(38px, 5.4vw, 66px);
  line-height: 1.02;
  font-weight: 600;
  letter-spacing: -.01em;
  color: #f8f4e8;
}

.brand-lead {
  font-size: 13.5px;
  line-height: 1.75;
  color: rgba(236, 231, 217, .72);
}

.brand-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 18px;
  padding-top: 14px;
  border-top: 1px solid var(--ink-line);
  font-size: 9px;
  letter-spacing: .16em;
  color: rgba(236, 231, 217, .45);
}

.brand-foot {
  position: relative;
  z-index: 1;
}

.brand-foot .stamp-chip {
  border-color: rgba(255, 255, 255, .16);
  background: rgba(255, 255, 255, .05);
  color: rgba(236, 231, 217, .62);
}

.login-panel {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: clamp(24px, 5vw, 64px);
  background:
    radial-gradient(rgba(20, 26, 46, .06) 0.7px, transparent 0.7px) 0 0 / 18px 18px,
    linear-gradient(180deg, rgba(255, 253, 248, .7), rgba(243, 237, 224, 0) 45%);
}

.login-card {
  width: min(420px, 100%);
  display: flex;
  flex-direction: column;
  gap: 14px;
  padding: clamp(24px, 4vw, 38px);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  background: var(--panel);
  box-shadow: var(--shadow-lg);
}

.login-heading {
  display: flex;
  flex-direction: column;
  gap: 5px;
  margin-bottom: 4px;
}

.login-title {
  font-family: var(--font-serif);
  font-size: 28px;
  line-height: 1.15;
  font-weight: 600;
  color: var(--text);
}

.login-sub {
  font-size: 12.5px;
  color: var(--text-muted);
}

.login-submit {
  margin-top: 4px;
  padding: 11px 14px;
  font-size: 14px;
}

.login-foot {
  margin-top: 2px;
  text-align: center;
  font-size: 8.5px;
  letter-spacing: .16em;
  color: var(--text-faint);
}

@media (max-width: 860px) {
  .login-page {
    grid-template-columns: 1fr;
  }

  .login-brand {
    padding: 24px 20px;
    gap: 18px;
  }

  .brand-title {
    font-size: clamp(30px, 8vw, 42px);
  }

  .brand-lead {
    max-width: 60ch;
  }

  .login-panel {
    padding: 24px 16px 36px;
  }
}
</style>
