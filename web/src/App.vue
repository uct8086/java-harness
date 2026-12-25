<script setup>
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { getCurrentUser, logout } from '@/api/client'
import ToastHost from '@/components/ui/ToastHost.vue'
import TooltipHost from '@/components/ui/TooltipHost.vue'

const collapsed = ref(false)
const mobileOpen = ref(false)
const user = ref(null)
const router = useRouter()
const route = useRoute()

// Login page renders standalone (no sidebar/chrome).
const isLoginPage = computed(() => route.name === 'login')

// Only show nav entries that are real, navigable pages (have an icon in meta).
// This excludes the login route and the catch-all 404 redirect route.
// `evalOnly` routes stay hidden until /api/auth/me reports canEvaluate=true.
const navRoutes = computed(() =>
  router.options.routes.filter(
    (r) => r.meta && r.meta.icon && (!r.meta.evalOnly || user.value?.canEvaluate === true)
  )
)

const navItems = computed(() =>
  navRoutes.value.map((r, index) => ({
    path: r.path,
    name: r.name,
    title: r.meta.title,
    code: r.meta.code || r.meta.icon || '',
    index: String(index + 1).padStart(2, '0')
  }))
)

const activePath = computed(() => route.path)
const userInitial = computed(() => {
  const label = user.value?.displayName || user.value?.username || '?'
  return String(label).trim().charAt(0).toUpperCase() || '?'
})

function isActive(item) {
  if (item.path === '/') return activePath.value === '/'
  return activePath.value === item.path || activePath.value.startsWith(`${item.path}/`)
}

async function loadUser() {
  if (isLoginPage.value) {
    user.value = null
    return
  }
  try {
    user.value = await getCurrentUser()
  } catch (e) {
    user.value = null
  }
}

// Reload user info whenever the route changes (e.g. after login redirects to home).
watch(isLoginPage, loadUser, { immediate: true })

// Close the mobile navigation drawer after navigating.
watch(
  () => route.fullPath,
  () => {
    mobileOpen.value = false
  }
)

function closeMobileNav() {
  mobileOpen.value = false
}

function onWindowKeydown(event) {
  if (event.key === 'Escape' && mobileOpen.value) {
    mobileOpen.value = false
  }
}

onMounted(() => window.addEventListener('keydown', onWindowKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', onWindowKeydown))

async function onLogout() {
  try {
    await logout()
  } finally {
    user.value = null
    router.replace('/login')
  }
}
</script>

<template>
  <RouterView v-if="isLoginPage" />

  <div v-else class="layout" :class="{ collapsed, 'mobile-open': mobileOpen }">
    <button
      v-if="mobileOpen"
      type="button"
      class="sidebar-scrim"
      aria-label="关闭导航"
      @click="closeMobileNav"
    ></button>

    <aside id="app-sidebar" class="sidebar" aria-label="主导航">
      <div class="brand">
        <span class="brand-mark serif" aria-hidden="true">U8</span>
        <span class="brand-text">
          <span class="brand-name">UCT8086·AI</span>
          <span class="brand-sub mono">HARNESS / CONSOLE</span>
        </span>
      </div>

      <nav class="nav" aria-label="页面导航">
        <p class="nav-kicker mono">INDEX / NAVIGATION</p>
        <RouterLink
          v-for="item in navItems"
          :key="item.path"
          :to="item.path"
          class="nav-item"
          :class="{ active: isActive(item) }"
          :title="item.title"
          :aria-current="isActive(item) ? 'page' : undefined"
        >
          <span class="nav-index mono">{{ item.index }}</span>
          <span class="nav-text">
            <span class="nav-label">{{ item.title }}</span>
            <span class="nav-code mono">{{ item.code }}</span>
          </span>
        </RouterLink>
      </nav>

      <div class="sidebar-foot">
        <div v-if="user" class="user-block">
          <span class="user-mark mono" aria-hidden="true">{{ userInitial }}</span>
          <span class="user-meta">
            <span class="user-name">{{ user.displayName || user.username }}</span>
            <span class="user-role mono">{{ user.canEvaluate === true ? 'EVAL USER' : 'SIGNED IN' }}</span>
          </span>
          <button
            type="button"
            class="logout-btn"
            :title="collapsed ? '退出登录' : undefined"
            :aria-label="collapsed ? '退出登录' : undefined"
            @click="onLogout"
          >
            <span class="logout-text">退出</span>
            <span class="logout-icon" aria-hidden="true">⏻</span>
          </button>
        </div>

        <button
          type="button"
          class="collapse-btn"
          :aria-expanded="!collapsed"
          :aria-label="collapsed ? '展开侧栏' : '收起侧栏'"
          @click="collapsed = !collapsed"
        >
          <span class="collapse-chevron" aria-hidden="true">{{ collapsed ? '›' : '‹' }}</span>
          <span class="collapse-label">收起侧栏</span>
        </button>
      </div>
    </aside>

    <main class="main">
      <div class="mobile-bar">
        <button
          type="button"
          class="mobile-nav-btn"
          aria-controls="app-sidebar"
          :aria-expanded="mobileOpen"
          @click="mobileOpen = true"
        >
          <span aria-hidden="true">☰</span>
          导航
        </button>
        <span class="mobile-brand mono">UCT8086·AI / CONSOLE</span>
      </div>

      <div class="main-scroll">
        <RouterView v-slot="{ Component }">
          <Transition name="page" mode="out-in">
            <component :is="Component" :key="route.path" />
          </Transition>
        </RouterView>
      </div>
    </main>
  </div>

  <ToastHost />
  <TooltipHost />
</template>

<style scoped>
.layout {
  display: flex;
  height: 100vh;
  overflow: hidden;
  background: var(--paper);
}

/* ---------- Deep ink sidebar ---------- */

.sidebar {
  position: relative;
  z-index: var(--z-sidebar);
  width: var(--sidebar-w);
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  color: var(--ink-text);
  background:
    radial-gradient(rgba(255, 255, 255, .055) 0.6px, transparent 0.6px) 0 0 / 16px 16px,
    linear-gradient(180deg, #161d36 0%, #0f1528 100%);
  border-right: 1px solid rgba(0, 0, 0, .35);
  transition: width var(--dur) var(--ease), transform var(--dur) var(--ease);
}

.layout.collapsed .sidebar {
  width: var(--sidebar-w-collapsed);
}

.brand {
  display: flex;
  align-items: center;
  gap: 10px;
  min-height: 68px;
  padding: 16px 14px;
  border-bottom: 1px solid var(--ink-line);
}

.brand-mark {
  flex-shrink: 0;
  display: inline-grid;
  place-items: center;
  width: 34px;
  height: 34px;
  border: 1px solid rgba(245, 194, 123, .55);
  border-radius: 6px;
  background: rgba(180, 83, 9, .16);
  color: #f5c27b;
  font-size: 15px;
  font-weight: 600;
  letter-spacing: -.02em;
  box-shadow: inset 0 0 0 2px rgba(18, 24, 43, .5);
}

.brand-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.brand-name {
  font-family: var(--font-serif);
  font-size: 16px;
  font-weight: 600;
  letter-spacing: .01em;
  color: #f8f4e8;
  white-space: nowrap;
}

.brand-sub {
  font-size: 8px;
  letter-spacing: .16em;
  color: rgba(236, 231, 217, .48);
  white-space: nowrap;
}

.nav {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 3px;
  padding: 12px 10px;
}

.nav-kicker {
  padding: 2px 6px 6px;
  font-size: 8.5px;
  letter-spacing: .18em;
  color: rgba(236, 231, 217, .38);
}

.nav-item {
  position: relative;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 10px 9px 13px;
  border: 1px solid transparent;
  border-radius: 8px;
  color: #c3c9dc;
  transition: background var(--dur-fast) ease, color var(--dur-fast) ease,
    border-color var(--dur-fast) ease, transform var(--dur-fast) ease;
}

.nav-item::before {
  content: "";
  position: absolute;
  left: 0;
  top: 22%;
  bottom: 22%;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: transparent;
  transition: background var(--dur-fast) ease;
}

.nav-item:hover {
  background: rgba(255, 255, 255, .06);
  color: #fff;
  transform: translateX(1px);
}

.nav-item:hover::before {
  background: rgba(236, 231, 217, .35);
}

.nav-item.active {
  background: linear-gradient(90deg, rgba(14, 106, 99, .42), rgba(14, 106, 99, .18));
  border-color: rgba(88, 200, 185, .26);
  color: #fbf8ef;
}

.nav-item.active::before {
  background: #f0b46a;
}

.nav-index {
  flex-shrink: 0;
  width: 22px;
  text-align: center;
  font-size: 10px;
  letter-spacing: .02em;
  color: rgba(236, 231, 217, .55);
}

.nav-item.active .nav-index {
  color: #f5c27b;
}

.nav-text {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}

.nav-label {
  font-size: 13.5px;
  font-weight: 500;
  white-space: nowrap;
}

.nav-code {
  font-size: 8px;
  letter-spacing: .14em;
  color: rgba(236, 231, 217, .42);
  white-space: nowrap;
}

.nav-item.active .nav-code {
  color: rgba(236, 231, 217, .68);
}

.sidebar-foot {
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px;
  border-top: 1px solid var(--ink-line);
}

.user-block {
  display: flex;
  align-items: center;
  gap: 9px;
  min-width: 0;
  padding: 2px 2px 6px;
}

.user-mark {
  flex-shrink: 0;
  display: inline-grid;
  place-items: center;
  width: 28px;
  height: 28px;
  border: 1px solid rgba(245, 194, 123, .45);
  border-radius: 50%;
  background: rgba(255, 255, 255, .06);
  color: #f5c27b;
  font-size: 11px;
}

.user-meta {
  display: flex;
  flex-direction: column;
  min-width: 0;
  flex: 1;
}

.user-name {
  font-size: 12.5px;
  color: #ece7d9;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.user-role {
  font-size: 7.5px;
  letter-spacing: .14em;
  color: rgba(236, 231, 217, .4);
}

.logout-btn {
  flex-shrink: 0;
  padding: 5px 9px;
  border: 1px solid rgba(255, 255, 255, .12);
  border-radius: 6px;
  background: rgba(255, 255, 255, .05);
  color: #c3c9dc;
  font-size: 11.5px;
  transition: background var(--dur-fast) ease, color var(--dur-fast) ease,
    border-color var(--dur-fast) ease;
}

.logout-btn:hover {
  background: rgba(163, 43, 32, .22);
  border-color: rgba(240, 166, 160, .35);
  color: #f3b5ae;
}

.logout-icon {
  display: none;
}

.collapse-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  width: 100%;
  padding: 7px;
  border: 1px solid rgba(255, 255, 255, .08);
  border-radius: 7px;
  background: rgba(255, 255, 255, .05);
  color: #9aa3ba;
  font-size: 11.5px;
  transition: background var(--dur-fast) ease, color var(--dur-fast) ease;
}

.collapse-btn:hover {
  background: rgba(255, 255, 255, .1);
  color: #fff;
}

.collapse-chevron {
  font-size: 14px;
  line-height: 1;
}

/* Collapsed state (desktop) */
.layout.collapsed .brand {
  justify-content: center;
  padding-inline: 0;
}

.layout.collapsed .brand-text,
.layout.collapsed .nav-text,
.layout.collapsed .nav-kicker,
.layout.collapsed .user-meta,
.layout.collapsed .collapse-label {
  display: none;
}

.layout.collapsed .nav {
  padding-inline: 8px;
}

.layout.collapsed .nav-item {
  justify-content: center;
  padding: 9px 0;
}

.layout.collapsed .nav-index {
  width: 30px;
  height: 30px;
  display: inline-grid;
  place-items: center;
  border: 1px solid rgba(255, 255, 255, .16);
  border-radius: 50%;
  font-size: 10.5px;
}

.layout.collapsed .nav-item.active .nav-index {
  border-color: rgba(245, 194, 123, .55);
}

.layout.collapsed .user-block {
  justify-content: center;
  padding-inline: 0;
}

.layout.collapsed .logout-btn {
  padding: 5px;
}

.layout.collapsed .logout-text {
  display: none;
}

.layout.collapsed .logout-icon {
  display: inline;
}

.layout.collapsed .collapse-btn {
  padding: 8px 0;
}

/* ---------- Main paper canvas ---------- */

.main {
  position: relative;
  flex: 1;
  min-width: 0;
  height: 100vh;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background-color: var(--paper);
  background-image:
    radial-gradient(rgba(20, 26, 46, .075) 0.7px, transparent 0.7px),
    radial-gradient(circle at 100% 0%, rgba(180, 83, 9, .08), transparent 34rem),
    linear-gradient(180deg, rgba(255, 253, 248, .72), rgba(243, 237, 224, 0) 38%);
  background-size: 18px 18px, 100% 100%, 100% 100%;
}

.mobile-bar {
  display: none;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-shrink: 0;
  padding: 9px 14px;
  color: var(--ink-text);
  background: var(--ink);
  border-bottom: 1px solid rgba(0, 0, 0, .35);
}

.mobile-nav-btn {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 5px 10px;
  border: 1px solid rgba(255, 255, 255, .16);
  border-radius: 6px;
  background: rgba(255, 255, 255, .06);
  color: #f8f4e8;
  font-size: 12px;
}

.mobile-brand {
  font-size: 9px;
  letter-spacing: .12em;
  color: rgba(236, 231, 217, .6);
}

.main-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
  display: flex;
  flex-direction: column;
  padding: var(--page-pad-y) var(--page-pad-x);
}

.sidebar-scrim {
  display: none;
}

/* ---------- Responsive: off-canvas sidebar ---------- */

@media (max-width: 900px) {
  .mobile-bar {
    display: flex;
  }

  .sidebar {
    position: fixed;
    top: 0;
    left: 0;
    bottom: 0;
    z-index: var(--z-sidebar);
    width: min(284px, 84vw);
    height: 100vh;
    transform: translateX(-104%);
    box-shadow: 18px 0 48px rgba(10, 14, 26, .35);
  }

  .layout.mobile-open .sidebar {
    transform: translateX(0);
  }

  .layout.collapsed .sidebar {
    width: min(284px, 84vw);
  }

  .layout.collapsed .brand {
    justify-content: flex-start;
    padding-inline: 14px;
  }

  .layout.collapsed .brand-text,
  .layout.collapsed .user-meta,
  .layout.collapsed .nav-text {
    display: flex;
  }

  .layout.collapsed .nav-kicker {
    display: block;
  }

  .layout.collapsed .nav {
    padding-inline: 10px;
  }

  .layout.collapsed .nav-item {
    justify-content: flex-start;
    padding: 9px 10px 9px 13px;
  }

  .layout.collapsed .nav-index {
    width: 22px;
    height: auto;
    border: none;
    border-radius: 0;
    font-size: 10px;
  }

  .layout.collapsed .user-block {
    justify-content: flex-start;
  }

  .layout.collapsed .logout-btn {
    padding: 5px 9px;
  }

  .layout.collapsed .logout-text {
    display: inline;
  }

  .layout.collapsed .logout-icon {
    display: none;
  }

  .collapse-btn {
    display: none;
  }

  .sidebar-scrim {
    display: block;
    position: fixed;
    inset: 0;
    z-index: 1000;
    border: none;
    background: rgba(8, 12, 22, .5);
    backdrop-filter: blur(1px);
  }
}
</style>
