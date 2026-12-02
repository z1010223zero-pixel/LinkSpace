import { createHash } from 'node:crypto'
import { createReadStream, existsSync } from 'node:fs'
import { copyFile, mkdir } from 'node:fs/promises'
import { homedir } from 'node:os'
import { join } from 'node:path'

// Gyan 8.1 essentials is a static build. Copy the actual distribution binary
// and its notices, even when the developer's PATH points at a Scoop shim.
const scoopRoots = [process.env.SCOOP, join(homedir(), 'scoop')].filter(Boolean)
const candidates = scoopRoots.map(dir => join(dir, 'apps', 'ffmpeg-essentials', 'current'))
const root = process.env.LINKSPACE_FFMPEG_DIR ||
  candidates.find(dir => existsSync(join(dir, 'bin', 'ffmpeg.exe'))) || candidates[0]
const binary = join(root, 'bin', 'ffmpeg.exe')
const expected = '1a65d5b0b10d8d9a81d2824a3538046a40ed3607c906b335a166add87613f705'
const dest = join(process.cwd(), 'vendor', 'ffmpeg')

try {
  const hash = createHash('sha256')
  for await (const chunk of createReadStream(binary)) hash.update(chunk)
  if (hash.digest('hex') !== expected) throw new Error('ffmpeg.exe SHA-256 不匹配')
  await mkdir(dest, { recursive: true })
  await copyFile(binary, join(dest, 'ffmpeg.exe'))
  for (const name of ['LICENSE', 'README.txt']) await copyFile(join(root, name), join(dest, name))
  console.log('[stage:ffmpeg] 已校验并暂存 FFmpeg 8.1 essentials 和上游许可文件')
} catch (error) {
  console.error('[stage:ffmpeg] 请将 LINKSPACE_FFMPEG_DIR 指向解压后的 Gyan FFmpeg 8.1 essentials 目录。', error.message)
  process.exitCode = 1
}
