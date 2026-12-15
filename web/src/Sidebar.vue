<script setup lang="ts">
import { computed, ref, watch, nextTick } from 'vue'
import { modules, sections, keywords, type Page } from './navigation'

const props = defineProps<{ current: Page; visible: Record<Page, boolean> }>()
const emit = defineEmits<{ navigate: [key: Page] }>()
const pinKey = 'analytics.shortcuts'
const shortcuts: Page[] = ['sources', 'operations']
function readPins(): Page[] {
  try {
    const saved = localStorage.getItem(pinKey)?.split(',') ?? []
    return shortcuts.filter((key) => saved.includes(key)).sort((a, b) => saved.indexOf(a) - saved.indexOf(b))
  } catch {
    return []
  }
}
const pins = ref(readPins())
const pinned = computed(() => pins.value.filter((p) => props.visible[p]))
const active = computed(() => modules.find((group) => group.pages.includes(props.current)))
const opened = ref('')
const mobile = ref(false)
const toggle = ref<HTMLButtonElement>()
const term = ref('')
const search = computed(() => term.value.trim().toLowerCase())
const groups = computed(() =>
  modules
    .map((g) => ({
      ...g,
      pages: g.pages.filter(
        (p) =>
          props.visible[p] &&
          (search.value
            ? [g.title, sections[p], keywords[p]].join(' ').toLowerCase().includes(search.value)
            : !pinned.value.includes(p)),
      ),
    }))
    .filter((g) => g.pages.length),
)
const matches = computed(() => groups.value.flatMap((g) => g.pages))
function reset() {
  term.value = ''
  opened.value = pinned.value.includes(props.current) ? '' : (active.value?.id ?? '')
  mobile.value = false
}
watch(() => props.current, reset, { immediate: true })
function pin(key: Page) {
  const removing = pins.value.includes(key)
  pins.value = removing ? pins.value.filter((p) => p !== key) : [key, ...pins.value]
  try {
    localStorage.setItem(pinKey, pins.value.join(','))
  } catch {
    /* 浏览器禁用存储时仅本页生效。 */
  }
  if (removing) opened.value = modules.find((g) => g.pages.includes(key))?.id ?? ''
  else if (!groups.value.some((g) => g.id === opened.value)) opened.value = active.value?.id ?? ''
}
function select(key: Page) {
  const compact = mobile.value
  reset()
  if (key !== props.current) emit('navigate', key)
  if (compact) nextTick(() => toggle.value?.focus({ preventScroll: true }))
}
function escape() {
  if (term.value) term.value = ''
  else if (mobile.value) {
    mobile.value = false
    toggle.value?.focus()
  }
}
</script>
<template>
  <nav class="side" aria-label="分析工作台" @keydown.esc.prevent="escape">
    <button
      ref="toggle"
      class="mobile-nav"
      aria-label="切换功能菜单"
      aria-controls="module-list"
      :aria-expanded="mobile"
      @click="mobile = !mobile"
    >
      <svg viewBox="0 0 24 24"><path d="M3 6h18M3 12h18M3 18h18" /></svg>
      {{ active?.title }} <span aria-hidden="true">/</span><b>{{ sections[current] }}</b>
      <svg class="arrow" viewBox="0 0 24 24"><path d="m9 6 6 6-6 6" /></svg>
    </button>
    <div class="brand">DataAgent <small>分析工作台</small></div>
    <div id="module-list" :class="{ mobile }">
      <label class="find">
        <svg viewBox="0 0 24 24">
          <circle cx="10" cy="10" r="6.5" />
          <path d="m15 15 6 6" />
        </svg>
        <input
          type="search"
          v-model="term"
          aria-label="查找功能"
          placeholder="查找功能"
          maxlength="40"
          @keydown.enter.prevent="matches.length === 1 && select(matches[0])"
        />
      </label>
      <div v-if="!search && pinned.length" class="shortcuts">
        <small>已置顶</small>
        <div class="item" v-for="key in pinned" :key="key">
          <button class="destination" :aria-current="current === key ? 'page' : undefined" @click="select(key)">
            {{ sections[key] }}
          </button>
          <button class="pin" :aria-label="'取消置顶' + sections[key]" title="取消置顶" @click="pin(key)">
            ★
          </button>
        </div>
      </div>
      <div class="module" v-for="g in groups" :key="g.id" :data-module="g.id">
        <button
          v-if="!search"
          class="group"
          :class="{ here: g.pages.includes(current) }"
          :aria-expanded="opened === g.id"
          :aria-controls="'pages-' + g.id"
          @click="opened = opened === g.id ? '' : g.id"
        >
          <svg viewBox="0 0 24 24" aria-hidden="true"><path :d="g.icon" /></svg>
          {{ g.title }}
          <svg class="arrow" viewBox="0 0 24 24" aria-hidden="true"><path d="m9 6 6 6-6 6" /></svg>
        </button>
        <small v-else>{{ g.title }}</small>
        <div class="children" :id="'pages-' + g.id" v-show="search || opened === g.id">
          <div class="item" v-for="key in g.pages" :key="key">
            <button class="destination" :aria-current="current === key ? 'page' : undefined" @click="select(key)">
              {{ sections[key] }}
            </button>
            <button
              v-if="shortcuts.includes(key) && !search"
              class="pin"
              :aria-label="'置顶' + sections[key]"
              title="置顶"
              @click="pin(key)"
            >
              ☆
            </button>
          </div>
        </div>
      </div>
      <p v-if="search && !matches.length" role="status">没有匹配的功能</p>
    </div>
  </nav>
</template>
<style scoped>
.side {
  width: 212px;
  flex: none;
  position: sticky;
  top: 0;
  height: 100dvh;
  align-self: flex-start;
  padding: 24px 12px;
  overflow: auto;
  background: var(--paper);
  border-right: 1px solid var(--border);
}
.brand {
  font-size: 19px;
  font-weight: 650;
  letter-spacing: -0.5px;
  padding: 0 10px 18px;
}
small,
p {
  display: block;
  font-size: 12px;
  font-weight: 400;
  color: var(--muted);
  margin: 0;
  letter-spacing: normal;
}
#module-list small,
p {
  padding: 8px 12px;
}
.side button,
.find {
  width: 100%;
  min-height: 40px;
  padding: 8px 10px;
  display: flex;
  align-items: center;
  gap: 10px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text);
  font-size: 14px;
  text-align: left;
}
.side button:hover:not(:disabled) {
  background: var(--wash);
  color: var(--accent);
}
.side button:focus-visible,
.find:focus-within {
  outline: 2px solid var(--accent);
  outline-offset: 1px;
}
svg {
  width: 18px;
  height: 18px;
  stroke: currentColor;
  stroke-width: 1.7;
  stroke-linejoin: round;
  stroke-linecap: round;
  fill: none;
  flex: none;
}
.find {
  background: var(--canvas);
  color: var(--muted);
  margin: 0 0 14px;
  min-height: 36px;
}
.find input {
  width: 100%;
  min-width: 0;
  font-size: 13px;
  padding: 0;
  outline: 0;
  background: none;
  border: none;
  color: var(--text);
  height: auto;
}
.find input::placeholder {
  color: var(--muted);
}
.module {
  margin: 4px 0;
}
.side .group {
  font-weight: 550;
}
.side .here,
.side .shortcuts .pin {
  color: var(--accent);
}
.arrow {
  margin-left: auto;
  width: 15px;
  height: 15px;
  color: var(--muted);
}
[aria-expanded='true'] .arrow {
  transform: rotate(90deg);
}
.children {
  border-left: 1px solid var(--border);
  margin: 2px 0 8px 19px;
  padding-left: 8px;
}
.item {
  display: flex;
  align-items: center;
  gap: 2px;
  margin: 2px 0;
}
.side .destination {
  min-height: 36px;
  color: var(--muted);
  padding: 7px 10px;
}
.side .destination[aria-current],
.side .destination[aria-current]:hover {
  background: var(--active);
  color: var(--accent);
  font-weight: 600;
}
.side .pin {
  color: var(--muted);
  width: 32px;
  flex: none;
  padding: 0;
  justify-content: center;
  font-size: 18px;
}
.shortcuts {
  padding-bottom: 8px;
  border-bottom: 1px solid var(--border);
  margin-bottom: 10px;
}
.side .mobile-nav {
  display: none;
}
@media (max-width: 900px) {
  .side {
    position: relative;
    width: 100%;
    height: auto;
    border: 0;
    border-bottom: 1px solid var(--border);
    padding: 4px 3%;
    overflow: visible;
  }
  .brand,
  #module-list:not(.mobile) {
    display: none;
  }
  #module-list {
    max-height: 68dvh;
    overflow: auto;
    padding: 8px 4px;
  }
  .side .mobile-nav {
    display: flex;
    color: var(--muted);
    padding-inline: 4px;
  }
  .mobile-nav b {
    color: var(--accent);
  }
  .side .destination,
  .side .group,
  .side .pin {
    min-height: 44px;
  }
  .side .pin {
    width: 44px;
  }
}
</style>
