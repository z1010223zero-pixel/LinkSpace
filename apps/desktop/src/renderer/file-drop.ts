import { onBeforeUnmount, onMounted, ref } from 'vue'

/** Capture external files before editable fields or the device-layout drag handlers. */
export function useFileDrop(notify: (message: string, level: 'info' | 'danger') => void) {
  const draggingFiles = ref(false)
  let hovered: HTMLElement | null = null
  let leaveTimer: number | undefined

  function highlight(target: HTMLElement | null) {
    if (hovered === target) return
    hovered?.classList.remove('file-drop-over')
    hovered = target
    hovered?.classList.add('file-drop-over')
  }

  function clear() {
    window.clearTimeout(leaveTimer)
    draggingFiles.value = false
    highlight(null)
  }

  function fileEvent(event: DragEvent) {
    if (!event.dataTransfer?.types.includes('Files')) return false
    event.preventDefault()
    event.stopPropagation()
    return true
  }

  function recipient(event: DragEvent) {
    return event.target instanceof Element
      ? event.target.closest<HTMLElement>('[data-file-peer]')
      : null
  }

  function over(event: DragEvent) {
    if (!fileEvent(event)) return
    window.clearTimeout(leaveTimer)
    draggingFiles.value = true
    const target = recipient(event)
    highlight(target)
    event.dataTransfer!.dropEffect = target ? 'copy' : 'none'
  }

  function leave(event: DragEvent) {
    if (!draggingFiles.value || event.relatedTarget) return
    window.clearTimeout(leaveTimer)
    leaveTimer = window.setTimeout(clear, 100)
  }

  async function drop(event: DragEvent) {
    if (!fileEvent(event)) return
    const target = recipient(event)
    const files = Array.from(event.dataTransfer!.files)
    clear()
    const peer = target?.dataset.filePeer
    if (!peer) return
    const name = target.dataset.fileName || peer
    try {
      const res = await window.linkspace.offerDroppedFiles(peer, files)
      if (!res.ok) return notify(res.error.message, 'danger')
      notify(res.value.state === 'waiting'
        ? `已排队，等待「${name}」上线后发送 ${files.length} 个文件`
        : `已向「${name}」发送 ${files.length} 个文件的接收请求`, 'info')
    } catch (error) {
      notify(error instanceof Error ? error.message : '发送失败，请重新拖入文件', 'danger')
    }
  }

  onMounted(() => {
    window.addEventListener('dragenter', over, true)
    window.addEventListener('dragover', over, true)
    window.addEventListener('dragleave', leave, true)
    window.addEventListener('drop', drop, true)
    window.addEventListener('dragend', clear, true)
  })
  onBeforeUnmount(() => {
    clear()
    window.removeEventListener('dragenter', over, true)
    window.removeEventListener('dragover', over, true)
    window.removeEventListener('dragleave', leave, true)
    window.removeEventListener('drop', drop, true)
    window.removeEventListener('dragend', clear, true)
  })
  return draggingFiles
}
