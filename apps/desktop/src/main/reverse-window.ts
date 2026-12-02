// 平板画面窗口（线 2 W7，任务 2.3-2）：嵌入的 LinkSpace 管理窗口，不是
// scrcpy 自建窗口。
//
// 职责边界：
//   - 只管窗口的生死与帧/状态转发；流的启停、解码、输入会话全在 Host。
//   - 窗口随会话结束关闭：Host 的 reverseStreamChanged 在 peerId 变 null
//     时调 close()；用户点窗口 X 时 'closed' 里调 stopReverseScreenStream，
//     流停、键鼠会话随之停（Host 的 stopReverseReceiver），无残留进程——
//     解码用的 ffmpeg 由 ScreenStreamReceiver.stop() 杀掉，不归窗口管。
//   - 同一时刻只看一路反向流（Host 的唯一流规则），因此同一时刻最多一个窗口。
//
// 帧转发说明：RGBA 帧经 webContents.send 发到渲染进程画 canvas。
// 1080p 下每帧约 8MB、30fps，走 Mojo 大负载通道；720p 档位可减半。
// 原型阶段直接转发每帧，不做抽帧（抽帧会让滑动轨迹断点）。

import { BrowserWindow, shell, type WebContents } from 'electron'
import type { Host } from './host'
import type { ReverseStreamFrame } from './screen-stream'
import type { ReverseStreamStatusView } from '../shared/types'
import { log } from './log'

export interface ReverseWindowDeps {
  host: Host
  /** 流在别处结束且有明确原因（平板拒绝/超时/断连）时，通知主窗口提示 */
  onEndedWithReason?: (reason: string) => void
  /** Bug 1：输入暂停/恢复变化时回调，主进程据此刷新全局采集模式 */
  onInputPausedChange?: () => void
  resolvePreload: () => string
  /** 开发模式的渲染服务地址（ELECTRON_RENDERER_URL），未设置时走打包文件 */
  rendererUrl: () => string | undefined
  /** 打包后的渲染入口（out/renderer/index.html） */
  rendererFile: () => string
}

export class ReverseWindowManager {
  private readonly host: Host
  private readonly deps: ReverseWindowDeps
  private win: BrowserWindow | null = null
  private peerId: string | null = null
  private displayName = ''
  private lastFrame: ReverseStreamFrame | null = null
  private pendingFrame: ReverseStreamFrame | null = null
  private frameTimer: NodeJS.Timeout | null = null
  private lastFrameSentAt = 0
  /** Bug 1：窗口失焦/最小化时输入暂停（见 isInputPaused） */
  private inputPaused = false

  constructor(deps: ReverseWindowDeps) {
    this.host = deps.host
    this.deps = deps
    // 帧直通：Host 解出一帧就发窗口；窗口不存在时丢弃（不攒、不重放）
    this.host.on('reverseStreamFrame', (frame) => {
      this.lastFrame = frame
      this.sendFrame(frame)
    })
    this.host.on('reverseStreamChanged', () => {
      const st = this.host.reverseStreamStatus()
      if (!st.peerId) {
        // 会话在别处结束（对端停流/断连/撤销/重连失败）→ 窗口跟随关闭
        const wasOpen = this.isOpen
        this.lastFrame = null
        const reason = this.host.reverseStreamEndReason()
        this.close()
        // 流非用户主动结束且有明确原因（平板拒绝/超时/断连）：让主窗口
        // 提示原因，而不是窗口悄悄消失。用户自己关窗口/点断开时
        // reason 为空，不提示
        if (wasOpen && reason) this.deps.onEndedWithReason?.(reverseEndReasonText(reason))
        return
      }
      this.sendStatus()
    })
    this.host.on('reverseInputError', (err) => {
      // 只认当前窗口的对端；原因译成用户可执行的提示发给画面窗口
      if (err.peerId !== this.peerId) return
      this.sendNotice(inputErrorNoticeText(err.code, err.reason))
    })
  }

  get isOpen(): boolean {
    return this.win !== null && !this.win.isDestroyed()
  }

  isOpenFor(peerId: string, sender?: WebContents): boolean {
    return this.isOpen && this.peerId === peerId && (!sender || this.win?.webContents === sender)
  }

  /**
   * Bug 1 门控：反向窗口失焦或最小化时，输入暂停。
   * 窗口不存在也算暂停——没有画面窗口在前台时，全局采集（Win32 轮询）
   * 不得向平板转发。线 1 会话没有反向窗口，调用方须先确认当前是
   * 反向会话（Host.reverseInputScreen() 非空）再用此值决策，否则
   * 线 1 的全局采集会被误挂起。
   */
  isInputPaused(): boolean {
    return this.inputPaused
  }

  /**
   * 渲染层主动发起点击/按键/输入时调用：说明用户正在与本窗口交互，
   * 立即解除暂停（消除 Windows 焦点事件与指针/IME 候选框之间的竞态）。
   */
  markActive(): void {
    const win = this.win
    if (!win || win.isDestroyed() || win.isMinimized()) return
    this.setInputPaused(false)
  }

  private setInputPaused(paused: boolean): void {
    if (paused === this.inputPaused) return
    this.inputPaused = paused
    log.info(`[reverse-window] 输入${paused ? '已暂停（窗口失焦/最小化）' : '已恢复（窗口获得焦点）'}`)
    this.sendStatus()
    this.deps.onInputPausedChange?.()
  }

  /** 打开（或聚焦已打开的）平板画面窗口。调用前须已请求反向流成功 */
  open(peerId: string, displayName: string): BrowserWindow {
    if (this.win && !this.win.isDestroyed()) {
      if (this.peerId === peerId) {
        if (this.win.isMinimized()) this.win.restore()
        this.win.focus()
        this.setInputPaused(false)
        return this.win
      }
      // 不应发生：Host 只允许一路反向流。防御性关掉旧窗口再开新的
      this.close()
    }
    this.peerId = peerId
    this.displayName = displayName
    const win = new BrowserWindow({
      width: 1080,
      height: 740,
      minWidth: 640,
      minHeight: 480,
      title: `LinkSpace - ${displayName}`,
      backgroundColor: '#111417',
      show: false,
      webPreferences: {
        preload: this.deps.resolvePreload(),
        sandbox: false,
        contextIsolation: true,
        nodeIntegration: false
      }
    })
    // 移除默认应用菜单（含 editMenu 的 Ctrl+V/Ctrl+C/Ctrl+Z 原生快捷键拦截），
    // 确保画面窗口内的组合键直接落到渲染层 keydown 转发给平板。
    win.removeMenu()
    win.on('ready-to-show', () => {
      if (win.isDestroyed()) return
      win.show()
      win.focus()
      this.setInputPaused(false)
    })
    // 与主窗口同款防护：渲染层被注入后导航到攻击者页面是一律拦下的逃逸路径
    win.webContents.on('will-navigate', (event, url) => {
      event.preventDefault()
      if (/^https?:/i.test(url)) void shell.openExternal(url)
    })
    win.webContents.setWindowOpenHandler(({ url }) => {
      if (/^https?:/i.test(url)) void shell.openExternal(url)
      return { action: 'deny' }
    })
    const hash = `#/reverse-stream?peer=${encodeURIComponent(peerId)}&name=${encodeURIComponent(displayName)}`
    const devUrl = this.deps.rendererUrl()
    if (devUrl) {
      // hash 自带 `#/` 前缀，直接拼；再补 `#/` 会拼出 `#/#/...`，渲染入口
      // 两个前缀都匹配不上，开发模式下画面窗口会挂成主界面。
      void win.loadURL(`${devUrl}${hash}`)
    } else {
      void win.loadFile(this.deps.rendererFile(), { hash })
    }
    win.webContents.on('did-finish-load', () => {
      // 静态画面可能不会再推新帧；窗口打开/刷新时立刻补绘最近一帧。
      // 用 on 而不用 once：刷新后也须补绘，否则静态画面一直空白。
      if (this.lastFrame) this.sendFrame(this.lastFrame)
    })
    win.on('closed', () => {
      if (this.frameTimer) {
        clearTimeout(this.frameTimer)
        this.frameTimer = null
      }
      this.pendingFrame = null
      const peer = this.peerId
      this.win = null
      this.peerId = null
      this.displayName = ''
      // 用户关窗口 = 结束控制会话。流若已在别处结束（peerId 已空），
      // 不再补发 screen.stream.stop，避免给对端发重复停流
      if (peer && this.host.reverseStreamStatus().peerId === peer) {
        this.host.stopReverseScreenStream(peer)
      }
      // 窗口没了 = 输入暂停（无窗口可获焦）；通知主进程刷新采集模式，
      // 防止残留的反向会话继续走全局采集向平板转发
      this.setInputPaused(true)
    })
    // Bug 1：输入转发以本窗口获得焦点为门。直接用事件本身设状态，
    // 避免 Windows 上 focus/restore 回调瞬间 win.isFocused() 尚未更新导致卡在暂停态。
    win.on('focus', () => {
      if (!win.isDestroyed() && !win.isMinimized()) this.setInputPaused(false)
    })
    win.webContents.on('focus', () => {
      if (!win.isDestroyed() && !win.isMinimized()) this.setInputPaused(false)
    })
    win.webContents.on('before-input-event', () => {
      if (!win.isDestroyed() && !win.isMinimized()) this.setInputPaused(false)
    })
    win.on('restore', () => {
      if (!win.isDestroyed()) this.setInputPaused(false)
    })
    win.on('minimize', () => this.setInputPaused(true))
    win.on('blur', () => {
      // 延迟 60ms 复核：Windows 中文输入法候选框弹出或内部焦点切换时可能瞬时触发 blur
      setTimeout(() => {
        if (!this.win || this.win.isDestroyed()) {
          this.setInputPaused(true)
          return
        }
        if (this.win.isMinimized() || !this.win.isFocused()) {
          this.setInputPaused(true)
        }
      }, 60)
    })
    this.win = win
    this.setInputPaused(false)
    log.info(`[reverse-window] 平板画面窗口已打开（${displayName}）`)
    return win
  }

  /** 关窗口（不断流：'closed' 里按需停流）。幂等 */
  close(): void {
    if (this.frameTimer) {
      clearTimeout(this.frameTimer)
      this.frameTimer = null
    }
    this.pendingFrame = null
    const win = this.win
    if (!win || win.isDestroyed()) {
      this.win = null
      return
    }
    win.close()
  }

  /** 渲染进程轮询/推送共用的状态快照 */
  statusSnapshot(): ReverseStreamStatusView {
    const st = this.host.reverseStreamStatus()
    return {
      peerId: st.peerId,
      displayName: st.peerId ? this.displayName || st.peerId : '',
      scaleWidth: st.scaleWidth,
      receiver: st.receiver,
      input: this.host.reverseInputStatus(),
      inputPaused: this.isInputPaused(),
      clipboardEnabled: this.host.isClipboardEnabled()
    }
  }

  private sendFrame(frame: ReverseStreamFrame): void {
    const win = this.win
    if (!win || win.isDestroyed()) return
    this.pendingFrame = frame
    if (this.frameTimer) return
    const now = Date.now()
    const elapsed = now - this.lastFrameSentAt
    // 16ms 节流合并（最高 ~60fps）：避免多帧 9MB~16MB RGBA 同时堆积在 Electron IPC 管道
    if (elapsed >= 14) {
      this.flushPendingFrame()
    } else {
      this.frameTimer = setTimeout(() => {
        this.frameTimer = null
        this.flushPendingFrame()
      }, 14 - elapsed)
    }
  }

  private flushPendingFrame(): void {
    const frame = this.pendingFrame
    this.pendingFrame = null
    const win = this.win
    if (!frame || !win || win.isDestroyed()) return
    this.lastFrameSentAt = Date.now()
    win.webContents.send('reverse-stream:frame', {
      width: frame.width,
      height: frame.height,
      data: frame.data
    })
  }

  private sendStatus(): void {
    const win = this.win
    if (!win || win.isDestroyed()) return
    win.webContents.send('reverse-stream:changed', this.statusSnapshot())
  }

  private sendNotice(message: string): void {
    const win = this.win
    if (!win || win.isDestroyed()) return
    win.webContents.send('reverse-stream:notice', message)
  }
}

/**
 * 平板回的输入失败 code → 画面窗口提示文案（协议 4.9 input.error）。
 * 无焦点时只提示手动点输入框，不自动点按聚焦（D-4）。
 */
export function inputErrorNoticeText(code: string, reason: string): string {
  switch (code) {
    case 'no-focus':
      return '平板上没有获得焦点的输入框：请先点一下平板画面里的输入框，再打字'
    case 'accessibility-disabled':
      return '平板无障碍服务未开启，远程输入已停'
    case 'unsupported-version':
      return '平板 Android 版本低于 13，文本输入不可用，可改用粘贴'
    case 'too-large':
      return `文本过长，已被平板拒绝：${reason}`
    default:
      return `远程输入失败：${reason}`
  }
}

/**
 * 平板侧回的结束原因 → 主窗口提示文案（只做已知原因的翻译，未知原因原文透传）。
 * 原因来自 screen.stream.error 的 message 或本机流结束理由。
 */
export function reverseEndReasonText(reason: string): string {
  switch (reason) {
    case 'denied by user':
      return '平板拒绝了录屏请求：对方在确认框点了拒绝'
    case 'expired':
      return '平板 90 秒内未确认录屏请求，请求已过期'
    case 'not trusted':
      return '平板拒绝了录屏请求：设备未配对'
    case 'resource busy':
      return '平板正向另一台电脑推流，忙'
    case '确认 UI 未接':
      return '平板暂不支持录屏确认（旧版本）'
    case 'failed to start screen capture':
      return '平板启动录屏失败'
    case '信任已被撤销':
      return '信任已被撤销，反向投屏已停止'
    case '自动重连 4 次未成功':
      return '平板断开后自动重连 4 次未成功，请确认平板在线后重试'
    case '解码器意外退出':
      return '本机解码器意外退出，请重试'
    default:
      return `反向投屏已结束：${reason}`
  }
}
