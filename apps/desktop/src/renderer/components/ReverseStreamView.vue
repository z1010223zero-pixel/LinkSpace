<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useFileDrop } from '../file-drop'
import type {
  ReverseStreamFrameView,
  ReverseStreamStatusView,
  ReverseWindowInput
} from '../../shared/types'

// 平板画面窗口（线 2 W7，任务 2.3-2）：展示反向流解出的 RGBA 帧，
// 输入经 IPC 走 input.event 落到平板。
//
// B 线 UI 重设计（docs/ui-redesign.md §3.2）：标题栏常驻 + 工具栏默认折叠，
// 深色走 §5 token：全局 .theme-dark（style.css）提供，组件内不再重复定义。
// 状态行只留分辨率与控制状态，调试信息（帧数/MB/关键帧重同步）进“详情”展开项。
// 只改表现层：画布指针/滚轮/键盘转发逻辑、IPC 调用一律不动。
//
// 坐标链（两段比例映射，与线 1 被控端同口径）：
//   画布像素 →（本组件，扣掉 object-fit 黑边）→ 流画面像素
//   流画面像素 →（主进程 decodeReverseWindowInput，mapPoint）→ 会话声明的流尺寸
//   会话声明尺寸 →（平板 ControlledInputSession，mapPoint）→ 平板本屏像素
// 中间尺寸（窗口大小、换档前后的流尺寸）只影响比例，不影响落点。

const QUALITY_OPTIONS = [
  { width: 1280, label: '720p' },
  { width: 1920, label: '1080p' },
  { width: 2560, label: '1440p' },
  { width: 3840, label: '2160p' }
]

function peerFromHash(): { peerId: string; name: string } {
  const q = window.location.hash.split('?')[1] ?? ''
  const params = new URLSearchParams(q)
  return {
    peerId: params.get('peer') ?? '',
    name: params.get('name') ?? ''
  }
}

const { peerId } = peerFromHash()
useFileDrop((message) => setNotice(message))
const status = ref<ReverseStreamStatusView | null>(null)
const notice = ref('')
const canvasRef = ref<HTMLCanvasElement | null>(null)
const stageRef = ref<HTMLDivElement | null>(null)
const imeProxyRef = ref<HTMLTextAreaElement | null>(null)
const qualityWidth = ref(1920)
let ctx: CanvasRenderingContext2D | null = null
let unsubFrame: (() => void) | null = null
let unsubChanged: (() => void) | null = null
let unsubNotice: (() => void) | null = null
let pollTimer: number | null = null
let noticeTimer: number | null = null

// 工具栏默认折叠（ToDesk 式），点标题栏 chevron 展开；全屏时自动隐藏。
const toolbarExpanded = ref(false)
const detailsExpanded = ref(false)
const isFullscreen = ref(false)
const toolbarVisible = computed(() => toolbarExpanded.value && !isFullscreen.value)
const showUnlockModal = ref(false)
const unlockTab = ref<'pin' | 'pattern'>('pin')

// 输入模式：
// - direct（默认，中英直输）：隐藏代理输入框跟随画布点击位置，直接唤起电脑本地中/英文输入法，
//   选词或打字后即刻通过 input.text 提交到平板焦点输入框，功能键/方向键/退格/回车自动走按键事件；
// - pinyin（按键直通）：键盘原始 VK 按键发给平板，由平板软键盘处理；
// - finished（文本面板）：展开多行文本框或执行剪贴板粘贴回退。
const inputMode = ref<'direct' | 'pinyin' | 'finished'>('direct')
const finishedText = ref('')
const pasteArmed = ref(false)
const imePos = ref({ x: 40, y: 40 })
let isComposing = false

function setNotice(msg: string, autoClearMs = 4000): void {
  if (noticeTimer !== null) {
    window.clearTimeout(noticeTimer)
    noticeTimer = null
  }
  notice.value = msg
  if (msg && autoClearMs > 0) {
    noticeTimer = window.setTimeout(() => {
      notice.value = ''
      noticeTimer = null
    }, autoClearMs)
  }
}

function dismissNotice(): void {
  setNotice('', 0)
}

function focusImeProxy(): void {
  if (inputMode.value === 'finished') return
  const el = imeProxyRef.value
  if (!el) return
  el.focus({ preventScroll: true })
}

// 控制请求倒计时：状态里没有请求发起时间戳，自首次观测到 pending 起本地计时。
// 服务端 TTL 30 秒（main/input/session.ts DEFAULT_REQUEST_TTL_MS），显示为约数。
const CONTROL_REQUEST_TTL_S = 30
const pendingSince = ref<number | null>(null)
const now = ref(Date.now())
const pendingRemaining = computed(() => {
  if (pendingSince.value === null) return null
  return Math.max(0, CONTROL_REQUEST_TTL_S - Math.floor((now.value - pendingSince.value) / 1000))
})
watch(
  () => status.value?.input.state,
  (state, prev) => {
    if (state === 'pending' && prev !== 'pending') pendingSince.value = Date.now()
    else if (state !== 'pending') pendingSince.value = null
  }
)

const peerName = computed(() => status.value?.displayName || peerId)
const streamRunning = computed(() => status.value?.receiver.running ?? false)
const streamSize = computed(() => {
  const r = status.value?.receiver
  return r && r.width > 0 ? `${r.width}×${r.height}` : '—'
})
const qualityLabel = computed(
  () => QUALITY_OPTIONS.find((q) => q.width === qualityWidth.value)?.label ?? ''
)
const inputLabel = computed(() => {
  const s = status.value?.input
  if (!s) return ''
  switch (s.state) {
    case 'active':
      return '键鼠控制中'
    case 'pending': {
      const remain = pendingRemaining.value
      return remain !== null && remain > 0
        ? `等待平板确认控制…（约 ${remain} 秒后自动取消）`
        : '等待平板确认控制…（即将自动取消）'
    }
    case 'failed':
      return `控制未建立：${s.error ?? '未知原因'}`
    default:
      // none：与 pending/failed 的文案区分开——控制会话不存在。
      // 流已在跑时说明控制始终没建立起来（可点“重试控制”）；
      // 流没跑时状态行另有录屏等待文案，这里不展示。
      return streamRunning.value ? '控制未建立，仅查看画面' : '仅查看画面'
  }
})
const showRetry = computed(() => {
  const s = status.value?.input
  return streamRunning.value && (s?.state === 'failed' || s?.state === 'none')
})
const stats = computed(() => {
  const r = status.value?.receiver
  if (!r) return ''
  const mb = (r.bytesReceived / 1024 / 1024).toFixed(1)
  return `${r.framesDecoded} 帧 · ${mb} MB${r.keyframeResyncs > 0 ? ` · 关键帧重同步 ${r.keyframeResyncs} 次` : ''}`
})

async function loadStatus(): Promise<void> {
  const s = await window.linkspace.reverseStreamStatus().catch(() => null)
  if (!s) return
  status.value = s
  if (s.scaleWidth) qualityWidth.value = s.scaleWidth
}

function drawFrame(frame: ReverseStreamFrameView): void {
  const canvas = canvasRef.value
  if (!canvas) return
  if (!ctx) ctx = canvas.getContext('2d', { alpha: false, desynchronized: true })
  if (!ctx) return
  if (canvas.width !== frame.width || canvas.height !== frame.height) {
    canvas.width = frame.width
    canvas.height = frame.height
  }
  const expected = frame.width * frame.height * 4
  if (frame.data.length !== expected) return
  const clamped = new Uint8ClampedArray(
    frame.data.buffer as ArrayBuffer,
    frame.data.byteOffset,
    frame.data.byteLength
  )
  ctx.putImageData(new ImageData(clamped, frame.width, frame.height), 0, 0)
}

async function changeQuality(): Promise<void> {
  dismissNotice()
  const res = await window.linkspace.setReverseStreamQuality(peerId, qualityWidth.value)
  if (!res.ok) {
    setNotice(res.error.message)
    await loadStatus()
  }
}

async function disconnect(): Promise<void> {
  await window.linkspace.stopReverseControl(peerId)
  // 主进程随流结束关窗口；此处不主动 window.close()，避免竞态
}

async function toggleClipboard(): Promise<void> {
  const next = !(status.value?.clipboardEnabled ?? false)
  const res = await window.linkspace.setClipboardEnabled(next)
  if (!res.ok) setNotice(res.error.message)
  await loadStatus()
}

async function retryInput(): Promise<void> {
  dismissNotice()
  const res = await window.linkspace.retryReverseInput(peerId)
  if (!res.ok) setNotice(res.error.message)
  await loadStatus()
}

async function wakeAndUnlockTablet(): Promise<void> {
  dismissNotice()
  const canvas = canvasRef.value
  const w = canvas && canvas.width > 0 ? canvas.width : 1920
  const h = canvas && canvas.height > 0 ? canvas.height : 1080
  const cx = Math.round(w * 0.5)
  const startY = Math.round(h * 0.85)
  const endY = Math.round(h * 0.15)
  await sendInput({ kind: 'down', b: 'left', x: cx, y: startY, canvasW: w, canvasH: h })
  const steps = 8
  for (let i = 1; i <= steps; i++) {
    const curY = Math.round(startY + ((endY - startY) * i) / steps)
    await sendInput({ kind: 'move', x: cx, y: curY, canvasW: w, canvasH: h })
  }
  await sendInput({ kind: 'up', b: 'left', x: cx, y: endY, canvasW: w, canvasH: h })
  setNotice('已向平板发送唤醒与上滑解锁手势。若平板设有密码，请打开「锁屏辅助」输入 PIN 或图案。', 5000)
}

async function tapPinKey(digit: string): Promise<void> {
  const canvas = canvasRef.value
  const w = canvas && canvas.width > 0 ? canvas.width : 1920
  const h = canvas && canvas.height > 0 ? canvas.height : 1080
  const cx = w * 0.5
  const isLandscape = w >= h
  // 自适应横屏平板与竖屏手机/平板的标准 PIN 键盘相对坐标
  const colOffset = isLandscape ? w * 0.095 : w * 0.22
  const rowY = isLandscape
    ? [0.44 * h, 0.54 * h, 0.64 * h, 0.74 * h]
    : [0.52 * h, 0.61 * h, 0.70 * h, 0.79 * h]
  const colX = [cx - colOffset, cx, cx + colOffset]

  let targetX = cx
  let targetY = rowY[1]
  switch (digit) {
    case '1': targetX = colX[0]; targetY = rowY[0]; break
    case '2': targetX = colX[1]; targetY = rowY[0]; break
    case '3': targetX = colX[2]; targetY = rowY[0]; break
    case '4': targetX = colX[0]; targetY = rowY[1]; break
    case '5': targetX = colX[1]; targetY = rowY[1]; break
    case '6': targetX = colX[2]; targetY = rowY[1]; break
    case '7': targetX = colX[0]; targetY = rowY[2]; break
    case '8': targetX = colX[1]; targetY = rowY[2]; break
    case '9': targetX = colX[2]; targetY = rowY[2]; break
    case '0': targetX = colX[1]; targetY = rowY[3]; break
    case 'backspace': targetX = colX[0]; targetY = rowY[3]; break
    case 'enter': targetX = colX[2]; targetY = rowY[3]; break
  }
  const tx = Math.round(targetX)
  const ty = Math.round(targetY)
  await sendInput({ kind: 'down', b: 'left', x: tx, y: ty, canvasW: w, canvasH: h })
  await sendInput({ kind: 'up', b: 'left', x: tx, y: ty, canvasW: w, canvasH: h })
}

let isPatternDragging = false
let patternLastIdx = -1

function patternDotPos(idx: number, w: number, h: number): { x: number; y: number } {
  const col = (idx % 3) - 1
  const row = Math.floor(idx / 3) - 1
  const isLandscape = w >= h
  const cx = w * 0.5
  const cy = isLandscape ? h * 0.56 : h * 0.62
  const dx = isLandscape ? w * 0.08 : w * 0.18
  const dy = isLandscape ? h * 0.12 : h * 0.09
  return {
    x: Math.round(cx + col * dx),
    y: Math.round(cy + row * dy)
  }
}

async function startPattern(idx: number): Promise<void> {
  isPatternDragging = true
  patternLastIdx = idx
  const canvas = canvasRef.value
  const w = canvas && canvas.width > 0 ? canvas.width : 1920
  const h = canvas && canvas.height > 0 ? canvas.height : 1080
  const p = patternDotPos(idx, w, h)
  await sendInput({ kind: 'down', b: 'left', x: p.x, y: p.y, canvasW: w, canvasH: h })
}

async function hoverPattern(idx: number): Promise<void> {
  if (!isPatternDragging || idx === patternLastIdx) return
  patternLastIdx = idx
  const canvas = canvasRef.value
  const w = canvas && canvas.width > 0 ? canvas.width : 1920
  const h = canvas && canvas.height > 0 ? canvas.height : 1080
  const p = patternDotPos(idx, w, h)
  await sendInput({ kind: 'move', x: p.x, y: p.y, canvasW: w, canvasH: h })
}

async function endPattern(): Promise<void> {
  if (!isPatternDragging) return
  isPatternDragging = false
  const canvas = canvasRef.value
  const w = canvas && canvas.width > 0 ? canvas.width : 1920
  const h = canvas && canvas.height > 0 ? canvas.height : 1080
  const p = patternDotPos(patternLastIdx >= 0 ? patternLastIdx : 4, w, h)
  await sendInput({ kind: 'up', b: 'left', x: p.x, y: p.y, canvasW: w, canvasH: h })
  patternLastIdx = -1
}

function setInputMode(mode: 'direct' | 'pinyin' | 'finished'): void {
  if (inputMode.value === mode) return
  pasteArmed.value = false
  inputMode.value = mode
  dismissNotice()
  if (mode !== 'finished') {
    window.setTimeout(() => focusImeProxy(), 0)
  }
}

async function sendDirectText(text: string): Promise<void> {
  if (!text) return
  const res = await window.linkspace.sendReverseText(peerId, text).catch(() => null)
  if (!res) {
    setNotice('发送失败：主进程无响应')
    return
  }
  if (!res.ok) {
    setNotice(res.error.message)
  } else if (notice.value) {
    dismissNotice()
  }
}

async function sendFinishedText(): Promise<void> {
  const text = finishedText.value
  if (!text) return
  const res = await window.linkspace.sendReverseText(peerId, text).catch(() => null)
  if (!res) {
    setNotice('发送失败：主进程无响应')
    return
  }
  if (!res.ok) {
    setNotice(res.error.message)
    return
  }
  finishedText.value = ''
  dismissNotice()
}

async function sendPasteToTablet(): Promise<void> {
  const text = finishedText.value
  if (!text) return
  // 两步确认：粘贴会覆盖平板剪贴板（协议 §4.8），第一下只进入待确认态
  if (!pasteArmed.value) {
    pasteArmed.value = true
    return
  }
  pasteArmed.value = false
  const res = await window.linkspace.sendReversePaste(peerId, text).catch(() => null)
  if (!res) {
    setNotice('发送失败：主进程无响应')
    return
  }
  if (!res.ok) setNotice(res.error.message)
  else dismissNotice()
}

function onFullscreenChange(): void {
  isFullscreen.value = document.fullscreenElement !== null
}

async function toggleFullscreen(): Promise<void> {
  try {
    if (document.fullscreenElement) await document.exitFullscreen()
    else await document.documentElement.requestFullscreen()
  } catch {
    setNotice('无法切换全屏：当前环境不支持全屏')
  }
}

async function sendInput(input: ReverseWindowInput): Promise<void> {
  const res = await window.linkspace.sendReverseInput(input).catch(() => null)
  if (res && !res.ok && res.error.message !== '键鼠控制尚未建立：请等平板确认控制后再操作') {
    setNotice(res.error.message)
  } else if (res?.ok && input.kind !== 'move' && notice.value) {
    dismissNotice()
  }
}

// ---------- 指针：画布像素 → 流画面像素（扣 object-fit 黑边） ----------
function toStreamPoint(e: PointerEvent): { x: number; y: number } | null {
  const canvas = canvasRef.value
  if (!canvas || canvas.width === 0 || canvas.height === 0) return null
  const rect = canvas.getBoundingClientRect()
  if (rect.width === 0 || rect.height === 0) return null
  // canvas 用 object-fit: contain：画面等比居中，左右/上下可能有黑边
  const scale = Math.min(rect.width / canvas.width, rect.height / canvas.height)
  const imgW = canvas.width * scale
  const imgH = canvas.height * scale
  const offsetX = (rect.width - imgW) / 2
  const offsetY = (rect.height - imgH) / 2
  const x = (e.clientX - rect.left - offsetX) / scale
  const y = (e.clientY - rect.top - offsetY) / scale
  if (x < 0 || y < 0 || x > canvas.width || y > canvas.height) return null
  return { x, y }
}

function updateImePosition(e: PointerEvent): void {
  const stage = stageRef.value
  if (!stage) return
  const r = stage.getBoundingClientRect()
  const x = Math.min(Math.max(16, e.clientX - r.left), Math.max(16, r.width - 24))
  const y = Math.min(Math.max(16, e.clientY - r.top), Math.max(16, r.height - 24))
  imePos.value = { x: Math.round(x), y: Math.round(y) }
}

function buttonOf(e: PointerEvent): 'left' | 'right' | 'middle' {
  return e.button === 2 ? 'right' : e.button === 1 ? 'middle' : 'left'
}

// 移动节流：rAF 合并为一帧一个 move，滑动不断点、IPC 不刷屏
let pendingMove: { x: number; y: number } | null = null
let moveRaf = 0

function flushMove(): void {
  moveRaf = 0
  const pt = pendingMove
  pendingMove = null
  if (!pt) return
  const canvas = canvasRef.value
  if (!canvas) return
  void sendInput({ kind: 'move', x: pt.x, y: pt.y, canvasW: canvas.width, canvasH: canvas.height })
}

function onPointerMove(e: PointerEvent): void {
  const pt = toStreamPoint(e)
  if (!pt) return
  pendingMove = pt
  if (!moveRaf) moveRaf = requestAnimationFrame(flushMove)
}

function onPointerDown(e: PointerEvent): void {
  e.preventDefault()
  dismissNotice()
  updateImePosition(e)
  focusImeProxy()
  ;(e.target as Element).setPointerCapture?.(e.pointerId)
  const pt = toStreamPoint(e)
  if (!pt) return
  const canvas = canvasRef.value
  if (!canvas) return
  // 主进程的 down 收敛里自带一个同位置 move 前缀（落点与按键同一批），
  // 这里不再另发 move，避免同一位置发两遍
  void sendInput({
    kind: 'down',
    b: buttonOf(e),
    x: pt.x,
    y: pt.y,
    canvasW: canvas.width,
    canvasH: canvas.height
  })
}

function onPointerUp(e: PointerEvent): void {
  focusImeProxy()
  const pt = toStreamPoint(e)
  if (!pt) return
  const canvas = canvasRef.value
  if (!canvas) return
  void sendInput({
    kind: 'up',
    b: buttonOf(e),
    x: pt.x,
    y: pt.y,
    canvasW: canvas.width,
    canvasH: canvas.height
  })
}

function onWheel(e: WheelEvent): void {
  // 滚轮刻度：协议里 dy 以刻度计（Win32 侧 ×120），正 = 向上滚
  void sendInput({ kind: 'wheel', dx: -Math.sign(e.deltaX), dy: -Math.sign(e.deltaY) })
}

// ---------- 本地输入法代理（中英直输模式） ----------
function onImeCompositionStart(): void {
  isComposing = true
}

function onImeCompositionEnd(e: CompositionEvent): void {
  isComposing = false
  const el = imeProxyRef.value
  const text = (el ? el.value : '') || e.data || ''
  if (el) el.value = ''
  if (text && inputMode.value === 'direct') {
    void sendDirectText(text)
  }
}

function onImeInput(): void {
  if (isComposing) return
  const el = imeProxyRef.value
  if (!el) return
  const text = el.value
  el.value = ''
  if (text && inputMode.value === 'direct') {
    void sendDirectText(text)
  }
}

function onImePaste(e: ClipboardEvent): void {
  if (inputMode.value === 'finished') return
  const text = e.clipboardData?.getData('text/plain') ?? ''
  if (!text) return
  e.preventDefault()
  if (imeProxyRef.value) imeProxyRef.value.value = ''
  void sendDirectText(text)
}

// ---------- 键盘：支持中英直输（direct）与按键直通（pinyin） ----------
function onKey(e: KeyboardEvent, down: boolean): void {
  if (inputMode.value === 'finished') return
  const target = e.target as HTMLElement | null
  const isProxy = target === imeProxyRef.value
  const tag = target?.tagName
  if (!isProxy && (tag === 'SELECT' || tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'BUTTON')) return

  // IME 正在组字（如中文拼音候选阶段，VK_PROCESSKEY=229）时交给浏览器输入法处理
  if (e.isComposing || isComposing || e.keyCode === 229) return

  const vk = e.keyCode
  if (vk < 0 || vk > 255) return

  if (inputMode.value === 'pinyin') {
    if (down && e.repeat) return
    e.preventDefault()
    void sendInput({ kind: 'key', vk, down })
    return
  }

  // direct（默认中英直输）：
  // 1. Ctrl+V / Cmd+V 放行给 paste 事件直接发文本
  if ((e.ctrlKey || e.metaKey) && !e.altKey && (e.key === 'v' || e.key === 'V')) {
    if (!isProxy) focusImeProxy()
    return
  }
  // 2. 其他带 Ctrl/Alt/Meta 的组合键走原始按键（如 Ctrl+A/C/X/Z）
  if (e.ctrlKey || e.altKey || e.metaKey) {
    if (down && e.repeat) return
    e.preventDefault()
    void sendInput({ kind: 'key', vk, down })
    return
  }
  // 3. 普通可打印单字符（英文字母、数字、空格、标点）：交给隐藏 imeProxy 的 input 事件走 input.text，
  //    保证大小写和符号与电脑端完全一致
  if (e.key.length === 1) {
    if (!isProxy && down) {
      focusImeProxy()
      // 若焦点刚切过去导致本次按键未落入 textarea，直接补发该字符
      void sendDirectText(e.key)
      e.preventDefault()
    }
    return
  }
  // 4. 单独按 Shift / CapsLock 用于切换电脑本地中英输入法，不向平板误发修饰键
  if (vk === 16 || vk === 17 || vk === 18 || vk === 20) return

  // 5. 控制键与导航键（Backspace、Enter、Tab、Esc、方向键、Delete、Home/End 等）走按键事件
  e.preventDefault()
  void sendInput({ kind: 'key', vk, down })
}

function onKeyDown(e: KeyboardEvent): void {
  onKey(e, true)
}

function onKeyUp(e: KeyboardEvent): void {
  onKey(e, false)
}

function onWindowFocus(): void {
  dismissNotice()
  focusImeProxy()
}

onMounted(() => {
  void loadStatus()
  unsubFrame = window.linkspace.onReverseStreamFrame(drawFrame)
  unsubChanged = window.linkspace.onReverseStreamChanged((s) => {
    status.value = s
    if (s.scaleWidth) qualityWidth.value = s.scaleWidth
  })
  // 平板回的输入失败（协议 4.9 input.error，主进程已译成可执行提示）
  unsubNotice = window.linkspace.onReverseStreamNotice((msg) => {
    setNotice(msg)
  })
  pollTimer = window.setInterval(() => {
    now.value = Date.now()
    void loadStatus()
  }, 1000)
  document.addEventListener('fullscreenchange', onFullscreenChange)
  window.addEventListener('keydown', onKeyDown)
  window.addEventListener('keyup', onKeyUp)
  window.addEventListener('focus', onWindowFocus)
  window.setTimeout(() => focusImeProxy(), 50)
})

onBeforeUnmount(() => {
  unsubFrame?.()
  unsubChanged?.()
  unsubNotice?.()
  if (pollTimer !== null) window.clearInterval(pollTimer)
  if (noticeTimer !== null) window.clearTimeout(noticeTimer)
  if (moveRaf) cancelAnimationFrame(moveRaf)
  document.removeEventListener('fullscreenchange', onFullscreenChange)
  window.removeEventListener('keydown', onKeyDown)
  window.removeEventListener('keyup', onKeyUp)
  window.removeEventListener('focus', onWindowFocus)
})
</script>

<template>
  <div class="rs-view theme-dark">
    <header class="rs-titlebar">
      <span class="rs-title">{{ peerName }}</span>
      <span class="rs-status-inline">
        <template v-if="!streamRunning">等待平板确认录屏…</template>
        <template v-else>{{ streamSize }} · {{ inputLabel }}</template>
      </span>
      <button v-if="showRetry" class="btn btn--sm rs-inline-btn" @click="retryInput">重试控制</button>
      <button
        v-if="stats"
        class="rs-details-toggle"
        :aria-expanded="detailsExpanded"
        @click="detailsExpanded = !detailsExpanded"
      >
        {{ detailsExpanded ? stats : '详情' }}
      </button>
      <span class="topbar__spacer" />
      <button
        v-if="streamRunning"
        class="btn btn--sm rs-inline-btn"
        title="唤醒平板屏幕并上滑解锁（无密码锁屏可直接进桌面）"
        @click="wakeAndUnlockTablet"
      >
        亮屏解锁
      </button>
      <button
        v-if="streamRunning"
        class="btn btn--sm rs-inline-btn"
        :class="{ 'btn--active': showUnlockModal }"
        title="锁屏密码/图案解锁辅助（当屏幕呈黑屏保护时盲输密码）"
        @click="showUnlockModal = !showUnlockModal"
      >
        锁屏辅助
      </button>
      <span class="rs-mode-pill" @click="toolbarExpanded = !toolbarExpanded" title="点击展开工具栏切换输入模式">
        {{ inputMode === 'direct' ? '中英直输' : inputMode === 'pinyin' ? '按键直通' : '文本面板' }}
      </span>
      <span v-if="qualityLabel" class="rs-quality-badge">{{ qualityLabel }}</span>
      <button
        v-if="!isFullscreen"
        class="rs-chevron"
        :aria-expanded="toolbarExpanded"
        :title="toolbarExpanded ? '收起工具栏' : '展开工具栏'"
        @click="toolbarExpanded = !toolbarExpanded"
      >
        {{ toolbarExpanded ? '⌃' : '⌄' }}
      </button>
      <button class="rs-close" title="关闭窗口并结束控制会话" @click="disconnect">×</button>
    </header>

    <div v-if="toolbarVisible" class="rs-toolbar">
      <div class="rs-toolbar__group">
        <span class="rs-toolbar__group-label">显示</span>
        <label class="rs-quality">
          画面分辨率
          <select v-model.number="qualityWidth" class="edge-select" @change="changeQuality">
            <option v-for="q in QUALITY_OPTIONS" :key="q.width" :value="q.width">
              {{ q.label }}
            </option>
          </select>
        </label>
        <button class="btn btn--sm" @click="toggleFullscreen">全屏</button>
      </div>
      <div class="rs-toolbar__group">
        <span class="rs-toolbar__group-label">输入</span>
        <button
          class="btn btn--sm"
          :class="{ 'btn--active': inputMode === 'direct' }"
          title="中英直输（推荐）：直接在画面上用电脑输入法打中文/英文，选词即上屏"
          @click="setInputMode('direct')"
        >
          中英直输
        </button>
        <button
          class="btn btn--sm"
          :class="{ 'btn--active': inputMode === 'pinyin' }"
          title="按键直通：将键盘原始按键发到平板，由平板自带输入法组字"
          @click="setInputMode('pinyin')"
        >
          按键直通
        </button>
        <button
          class="btn btn--sm"
          :class="{ 'btn--active': inputMode === 'finished' }"
          title="文本面板：展开长文本编辑框或使用剪贴板粘贴回退"
          @click="setInputMode('finished')"
        >
          文本面板
        </button>
      </div>
      <div class="rs-toolbar__group">
        <span class="rs-toolbar__group-label">控制</span>
        <button
          class="badge badge-btn"
          :class="status?.clipboardEnabled ? 'badge--ok' : 'badge--off'"
          :title="'与平板双向同步剪贴板文本（与主界面开关同一处）'"
          @click="toggleClipboard"
        >
          <span class="badge__dot" />剪贴板：{{ status?.clipboardEnabled ? '开' : '关' }}
        </button>
      </div>
      <div class="rs-toolbar__group rs-toolbar__group--danger">
        <button class="btn btn--sm btn--danger" @click="disconnect">断开</button>
      </div>
    </div>

    <div v-if="inputMode === 'finished'" class="rs-finished">
      <textarea
        v-model="finishedText"
        class="rs-finished__input"
        rows="2"
        placeholder="输入或粘贴多行文本后点发送上屏（走 input.text，超长自动分段）"
      />
      <div class="rs-finished__actions">
        <button class="btn btn--sm" :disabled="!finishedText" @click="sendFinishedText">发送到平板</button>
        <button class="btn btn--sm" :disabled="!finishedText" @click="sendPasteToTablet">
          {{ pasteArmed ? '确认覆盖平板剪贴板并发送' : '粘贴到平板（回退）' }}
        </button>
        <button class="btn btn--sm" @click="setInputMode('direct')">收起面板</button>
      </div>
    </div>

    <div ref="stageRef" class="rs-stage" :data-file-peer="peerId || undefined" :data-file-name="peerName">
      <textarea
        ref="imeProxyRef"
        class="rs-ime-proxy"
        :style="{ left: `${imePos.x}px`, top: `${imePos.y}px` }"
        autocomplete="off"
        autocorrect="off"
        autocapitalize="off"
        spellcheck="false"
        @compositionstart="onImeCompositionStart"
        @compositionend="onImeCompositionEnd"
        @input="onImeInput"
        @paste="onImePaste"
      />
      <canvas
        ref="canvasRef"
        class="rs-canvas"
        tabindex="0"
        @pointerdown="onPointerDown"
        @pointermove="onPointerMove"
        @pointerup="onPointerUp"
        @pointercancel="onPointerUp"
        @wheel.prevent="onWheel"
        @contextmenu.prevent
      />
      <div v-if="notice" class="rs-toast" role="status">
        <span class="rs-toast__text">{{ notice }}</span>
        <button class="rs-toast__close" title="关闭提示" @click="dismissNotice">×</button>
      </div>

      <!-- 锁屏解锁辅助面板（针对 Android 隐私保护黑屏下的盲输需求） -->
      <div v-if="showUnlockModal" class="rs-unlock-helper">
        <div class="rs-unlock-helper__header">
          <span class="rs-unlock-helper__title">锁屏辅助解锁</span>
          <button class="rs-toast__close" @click="showUnlockModal = false">×</button>
        </div>
        <div class="rs-unlock-helper__tip">
          受 Android 系统隐私保护机制（FLAG_SECURE）限制，锁屏与密码界面无法录屏捕获（黑屏）。若设有锁屏密码，请在下方辅助输入，解锁后画面将自动恢复：
        </div>
        <div class="rs-unlock-helper__tabs">
          <button
            class="btn btn--sm"
            :class="{ 'btn--active': unlockTab === 'pin' }"
            @click="unlockTab = 'pin'"
          >
            数字 PIN 键盘
          </button>
          <button
            class="btn btn--sm"
            :class="{ 'btn--active': unlockTab === 'pattern' }"
            @click="unlockTab = 'pattern'"
          >
            九宫格图案
          </button>
          <button class="btn btn--sm" title="再次发送上滑解锁手势" @click="wakeAndUnlockTablet">再次上滑</button>
        </div>

        <div v-if="unlockTab === 'pin'" class="rs-pin-pad">
          <div class="rs-pin-pad__grid">
            <button
              v-for="d in ['1', '2', '3', '4', '5', '6', '7', '8', '9', 'backspace', '0', 'enter']"
              :key="d"
              class="rs-pin-btn"
              :class="{ 'rs-pin-btn--act': d === 'backspace' || d === 'enter' }"
              @click="tapPinKey(d)"
            >
              {{ d === 'backspace' ? '⌫' : d === 'enter' ? '↵' : d }}
            </button>
          </div>
        </div>

        <div v-if="unlockTab === 'pattern'" class="rs-pattern-pad">
          <div class="rs-pattern-hint">在下方按住鼠标划动连线：</div>
          <div
            class="rs-pattern-grid"
            @pointerup.prevent="endPattern"
            @pointerleave.prevent="endPattern"
            @pointercancel.prevent="endPattern"
          >
            <div
              v-for="idx in [0, 1, 2, 3, 4, 5, 6, 7, 8]"
              :key="idx"
              class="rs-pattern-dot-wrapper"
              @pointerdown.prevent="startPattern(idx)"
              @pointerenter.prevent="hoverPattern(idx)"
              @pointerup.prevent="endPattern"
            >
              <div class="rs-pattern-dot" />
            </div>
          </div>
        </div>
      </div>
      <div v-if="!streamRunning" class="rs-empty">
        <div class="empty__title">暂无画面</div>
        <div class="empty__hint">
          已向平板发起录屏请求。请在平板上点「同意」并在系统录屏授权框里点「允许」。
          90 秒内无人确认会自动取消。
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.rs-view {
  display: flex;
  flex-direction: column;
  height: 100vh;
  background: var(--bg);
  color: var(--text);
}
.rs-titlebar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  background: var(--surface);
  border-bottom: 1px solid var(--border);
}
.rs-title {
  font-weight: 600;
  font-size: 13px;
  white-space: nowrap;
}
.rs-status-inline {
  font-size: 12px;
  color: var(--text-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.rs-inline-btn {
  padding: 2px 8px;
  font-size: 12px;
}
.rs-mode-pill,
.rs-quality-badge {
  padding: 2px 8px;
  border: 1px solid var(--border);
  border-radius: 999px;
  background: var(--surface-2);
  color: var(--text-secondary);
  font-size: 12px;
  white-space: nowrap;
}
.rs-mode-pill {
  cursor: pointer;
}
.rs-mode-pill:hover {
  color: var(--text);
  border-color: var(--accent);
}
.rs-chevron,
.rs-close {
  padding: 2px 8px;
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-family: inherit;
  font-size: 14px;
  line-height: 1.4;
  cursor: pointer;
}
.rs-chevron:hover,
.rs-close:hover,
.rs-details-toggle:hover {
  color: var(--text);
}
.rs-chevron:focus-visible,
.rs-close:focus-visible,
.rs-details-toggle:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 1px;
}
.rs-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 16px;
  padding: 8px 12px;
  background: var(--surface);
  border-bottom: 1px solid var(--border);
}
.rs-toolbar__group {
  display: flex;
  align-items: center;
  gap: 10px;
  padding-left: 16px;
  border-left: 1px solid var(--border);
}
.rs-toolbar__group:first-child {
  padding-left: 0;
  border-left: none;
}
.rs-toolbar__group-label {
  font-size: 12px;
  color: var(--text-secondary);
  white-space: nowrap;
}
.rs-quality {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  white-space: nowrap;
}
.rs-details-toggle {
  padding: 0 4px;
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-family: inherit;
  font-size: 12px;
  cursor: pointer;
  white-space: nowrap;
}
.rs-stage {
  position: relative;
  flex: 1;
  min-height: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  overflow: hidden;
  background: #000;
}
.rs-ime-proxy {
  position: absolute;
  width: 2px;
  height: 2px;
  padding: 0;
  margin: 0;
  border: none;
  outline: none;
  resize: none;
  overflow: hidden;
  opacity: 0;
  color: transparent;
  background: transparent;
  pointer-events: none;
  z-index: 2;
}
.rs-canvas {
  max-width: 100%;
  max-height: 100%;
  object-fit: contain;
  touch-action: none;
  outline: none;
  cursor: crosshair;
  /* 画面黑边保持纯黑（视频区，非主题色） */
  background: #000;
}
.rs-toast {
  position: absolute;
  top: 12px;
  left: 50%;
  transform: translateX(-50%);
  z-index: 10;
  display: flex;
  align-items: center;
  gap: 8px;
  max-width: min(90%, 640px);
  padding: 6px 12px;
  border-radius: 8px;
  background: rgba(24, 28, 34, 0.92);
  border: 1px solid var(--border);
  color: var(--text);
  font-size: 12px;
  box-shadow: 0 4px 16px rgba(0, 0, 0, 0.45);
}
.rs-toast__text {
  overflow: hidden;
  text-overflow: ellipsis;
}
.rs-toast__close {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-size: 14px;
  line-height: 1;
  padding: 0 2px;
  cursor: pointer;
}
.rs-toast__close:hover {
  color: var(--text);
}
.rs-empty {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  pointer-events: none;
  text-align: center;
  padding: 0 24px;
}
.rs-finished {
  padding: 8px 12px;
  background: var(--surface);
  border-bottom: 1px solid var(--border);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.rs-finished__input {
  width: 100%;
  box-sizing: border-box;
  padding: 6px 8px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--surface-2);
  color: var(--text);
  font-family: inherit;
  font-size: 13px;
  resize: vertical;
}
.rs-finished__actions {
  display: flex;
  gap: 8px;
}
.btn--active {
  border-color: var(--accent);
  color: var(--accent);
}
.rs-footer {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  padding: 6px 12px;
  font-size: 12px;
  color: var(--text-secondary);
  background: var(--surface);
  border-top: 1px solid var(--border);
}
.rs-unlock-helper {
  position: absolute;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -50%);
  width: 330px;
  max-width: 90%;
  background: rgba(22, 26, 32, 0.95);
  border: 1px solid var(--border);
  border-radius: 12px;
  padding: 16px;
  box-shadow: 0 12px 36px rgba(0, 0, 0, 0.65);
  z-index: 20;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.rs-unlock-helper__header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.rs-unlock-helper__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--text);
}
.rs-unlock-helper__tip {
  font-size: 12px;
  color: var(--text-secondary);
  line-height: 1.4;
}
.rs-unlock-helper__tabs {
  display: flex;
  gap: 6px;
}
.rs-pin-pad__grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
  margin-top: 4px;
}
.rs-pin-btn {
  height: 44px;
  border-radius: 8px;
  background: var(--surface-2);
  border: 1px solid var(--border);
  color: var(--text);
  font-size: 18px;
  font-weight: 500;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
  user-select: none;
  transition: all 0.15s ease;
}
.rs-pin-btn:hover {
  background: var(--accent);
  color: #fff;
  border-color: var(--accent);
}
.rs-pin-btn:active {
  transform: scale(0.95);
}
.rs-pin-btn--act {
  font-size: 15px;
  background: rgba(255, 255, 255, 0.05);
}
.rs-pattern-pad {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
}
.rs-pattern-hint {
  font-size: 12px;
  color: var(--text-secondary);
}
.rs-pattern-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 16px;
  padding: 16px;
  background: rgba(0, 0, 0, 0.3);
  border-radius: 8px;
  touch-action: none;
}
.rs-pattern-dot-wrapper {
  width: 44px;
  height: 44px;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}
.rs-pattern-dot {
  width: 14px;
  height: 14px;
  border-radius: 50%;
  background: var(--text-secondary);
  transition: background 0.15s ease;
}
.rs-pattern-dot-wrapper:hover .rs-pattern-dot {
  background: var(--accent);
  transform: scale(1.3);
}
</style>
