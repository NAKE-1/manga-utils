// Typed client for the Ktor backend. IDs are strings (the server serializes Longs as strings).

export interface Source { id: string; name: string; lang: string; nsfw: boolean; cfState: 'green' | 'red' | 'orange'; down: boolean; imagesDown: boolean; usesWebView: boolean }
export interface SourcePref { index: number; key: string | null; title: string; summary: string | null; type: string; value: string; entries: string[] | null; entryValues: string[] | null; enabled: boolean }

export interface Manga {
  sourceId: string
  url: string
  title: string
  thumbnailUrl?: string | null
  author?: string | null
  artist?: string | null
  description?: string | null
  genre?: string | null
  status: number
}

export interface PageResult { mangas: Manga[]; hasNextPage: boolean }

export interface BackupResult { imported: number; skipped: number; total: number; settingsRestored?: boolean; reposAdded?: number; extensionsInstalled?: number; extensionsFailed?: number; historyRestored?: number; clientPrefsJson?: string | null }
export interface ImportJob { state: string; phase: string; done: number; total: number; current: string; error?: string; result?: BackupResult | null }
export interface LocalBackup { name: string; savedAt: number; size: number; kind: string }
export interface SeriesBackfillResult { total: number; alreadyHad: number; written: number; unresolved: string[]; dryRun: boolean }
export interface CookieHost { host: string; count: number; hasClearance: boolean }
export interface BackupPreview { total: number; manga: { title: string; source: string; chapters: number; read: number; inLibrary: boolean }[]; hasSettings?: boolean; repos?: number; extensions?: number }

export interface RelocatePreview { sourceBytes: number; sourceFiles: number; targetFreeBytes: number; targetLayout: string; activeDownloads: number; fits: boolean; warning: string }
export interface RelocateProgress { running: boolean; phase: string; finished: boolean; error: string; mode: string; target: string; filesTotal: number; filesDone: number; bytesTotal: number; bytesDone: number; steps: string[] }

export interface Chapter {
  url: string
  name: string
  scanlator?: string | null
  dateUpload: number
  number: number
  downloaded: boolean
  /** Set when the source can't serve this chapter; the text explains why. */
  unavailable?: string | null
  /** Locked/not-yet-free (source lists it with a future release date, e.g. Tapas scheduled/paywalled). */
  locked?: boolean
  /** When a locked chapter unlocks (epoch ms); 0 when not locked. */
  unlockAt?: number
}

export interface Detail { manga: Manga; chapters: Chapter[]; newChapters: string[]; newVersions?: string[] }

export interface ScanChapterPlan { number: number; name: string; have: string[]; missing: string[]; missingUrls: string[]; broken?: string[] }
export interface ScanSeriesPlan {
  sourceId: string; sourceName: string; mangaUrl: string; title: string
  numbers: number; versionsOnDisk: number; versionsAtSource: number
  missing: number; broken?: number; estBytes: number; chapters: ScanChapterPlan[]
}
export interface ScanPlan { series: ScanSeriesPlan[]; totalMissing: number; totalEstBytes: number; scope: string }

export interface MangaState {
  inLibrary: boolean; bookmarked: boolean; read: string[]; bookmarks: string[]
  /** chapterUrl -> how far through you got (0..1). Server-side so devices resume each other's reads. */
  positions?: Record<string, number>
  /** Per-series: skip redundant split parts (X.1.. when a whole X.0 exists) in reader prev/next nav. */
  skipRedundantParts?: boolean
}

const isWholeNum = (n: number) => Math.abs(n - Math.round(n)) < 1e-6
/** A decimal chapter X.n whose whole parent X.0 also exists is a redundant "part" of it (e.g. 5.1 when 5
 *  exists). Decimal chapters with no whole parent are real chapters and are NOT redundant. */
export function isRedundantPart(c: { number: number }, all: { number: number }[]): boolean {
  if (c.number <= 0 || isWholeNum(c.number)) return false
  const parent = Math.floor(c.number)
  return all.some((o) => isWholeNum(o.number) && Math.abs(o.number - parent) < 1e-6)
}

export interface LibraryEntry {
  sourceId: string
  url: string
  title: string
  thumbnailUrl?: string | null
  author?: string | null
  status: number
  newChapters: number
  lastNumber: number
  lastName: string
  lastDate: number
  downloadedChapters: number
  totalChapters: number
}

/** Cover download-status badge: green when all chapters are downloaded, yellow for some, none otherwise. */
export function dlState(e: { downloadedChapters?: number; totalChapters?: number }): 'all' | 'some' | undefined {
  const dl = e.downloadedChapters ?? 0, total = e.totalChapters ?? 0
  if (dl <= 0) return undefined
  return total > 0 && dl >= total ? 'all' : 'some'
}

/** True when a source error is just the in-app WebView (Chromium) still starting on first use —
 *  transient, so the UI can show a "starting…" state and auto-retry instead of a hard error. */
export function isWebViewWarmup(msg: string | null | undefined): boolean {
  if (!msg) return false
  return /downloading\/starting Chromium|in-app WebView/i.test(msg)
}

/** Dev-tunable entries-per-page (localStorage `dev.pageSize`); default 60.
 *  Snapped to a multiple of 12 in [12,192] so a page fills whole rows of the
 *  cover grid (3-wide on phone, 4-wide >=520px; 12 divides both). */
export const pageSize = (): number => {
  const n = parseInt(localStorage.getItem('dev.pageSize') || '', 10)
  if (!Number.isFinite(n) || n <= 0) return 60
  return Math.min(192, Math.max(12, Math.round(n / 12) * 12))
}
export interface HistoryPage { items: HistoryItem[]; total: number }
export interface HistoryItem {
  sourceId: string
  mangaUrl: string
  mangaTitle: string
  thumbnailUrl?: string | null
  chapterUrl: string
  chapterName: string
  readAt: number
}

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms))

// Fetch JSON with a timeout and a couple of retries (transient network / 5xx) for resilience.
async function getJson<T>(url: string, retries = 2, timeoutMs = 15000, signal?: AbortSignal): Promise<T> {
  let lastErr: Error = new Error('Request failed')
  for (let attempt = 0; attempt <= retries; attempt++) {
    if (signal?.aborted) throw new DOMException('Aborted', 'AbortError') // caller navigated away
    const ctrl = new AbortController()
    const t = setTimeout(() => ctrl.abort(), timeoutMs)
    const onExt = () => ctrl.abort() // external cancel (navigation) → abort this fetch, closing the socket
    signal?.addEventListener('abort', onExt)
    try {
      const r = await fetch(url, { signal: ctrl.signal })
      if (r.ok) return (await r.json()) as T
      // Surface the backend's reason (e.g. "Cloudflare protection… (HTTP 403)", "HTTP error 522").
      let msg = ''
      try { const b = await r.json(); if (b && typeof b.error === 'string') msg = b.error } catch { /* non-JSON body */ }
      lastErr = new Error(msg || `Request failed (${r.status})`)
      // 502 = the source itself errored (down / Cloudflare) — retrying won't help and is slow.
      if (r.status >= 500 && r.status !== 502 && attempt < retries) { await sleep(400 * (attempt + 1)); continue }
      throw lastErr
    } catch (e) {
      if (signal?.aborted) throw new DOMException('Aborted', 'AbortError') // intentional cancel — don't retry
      if (e === lastErr) throw e // a definitive HTTP error we already decided not to retry
      lastErr = ctrl.signal.aborted ? new Error('The request timed out.') : (e instanceof Error ? e : new Error('Network error'))
      if (attempt < retries) { await sleep(400 * (attempt + 1)); continue }
      throw lastErr
    } finally {
      clearTimeout(t)
      signal?.removeEventListener('abort', onExt)
    }
  }
  throw lastErr
}

/** Result of probing FlareSolverr. `url` is set when auto-discovery found a working endpoint. */
export interface FlareTest { ok: boolean; version?: string; error?: string; url?: string }

/** Result of the solver self-test: solver health + a real MangaFire popular fetch through the full chain. */
export interface SolverTest {
  solverConfigured: boolean; solverUrl?: string | null; solverHealthy: boolean; solverOrigin?: string | null
  flareReachable: boolean
  sourceId?: string | null; sourceName?: string | null; host?: string | null
  ok: boolean; results: number; ms: number; error?: string | null
}

/** AniList connection status. The token itself is never returned by the API. */
export interface TrackStatus { connected: boolean; username?: string | null; clientId: string; callbackPath: string; progressOnly: boolean; autoLinkOnAdd: boolean; autoLinkThreshold: number; autoSyncAfterScan: boolean }
export interface TrackHit { mediaId: number; title: string; romaji?: string | null; chapters?: number | null; score?: number | null; status?: string | null; format?: string | null; year?: number | null; description?: string | null; cover?: string | null }
export interface TrackMatchHit { mediaId: number; title: string; romaji?: string | null; chapters?: number | null; score?: number | null; status?: string | null; format?: string | null; year?: number | null; description?: string | null; cover?: string | null; similarity: number; tier: 'strong' | 'check' | 'weak'; coverSimilarity?: number | null }
export interface TrackMatch { localTitle: string; currentMediaId?: number | null; candidates: TrackMatchHit[] }
export interface TrackPreview { progress: number; status: string; drift: boolean }
export interface TrackSyncResult { push: boolean; progress: number; status: string; reason: string; error?: string | null }
export interface TrackSyncRow { source: number; manga: string; title: string; push: boolean; progress: number; status: string; reason: string; error?: string | null }
export interface TrackSyncAll { pushed: number; checked: number; rows: TrackSyncRow[] }

export const api = {
  sources: () => getJson<Source[]>('/api/sources'),
  sourcePrefs: (id: string) => getJson<SourcePref[]>(`/api/sources/${id}/preferences`),
  setSourcePref: async (id: string, index: number, value: string) => {
    const r = await fetch(`/api/sources/${id}/preferences`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ index, value }) })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Failed to save')
  },
  languages: () => getJson<string[]>('/api/languages'),
  library: () => getJson<LibraryEntry[]>('/api/library'),
  /** Dry run: which scanlations of chapters you hold are missing. No title = whole-library report. */
  // Whole-library plan can take a few seconds on the first (uncached) call, so allow more than the 15s default.
  scanverPlan: (title?: string) => getJson<ScanPlan>('/api/scanver/plan' + (title ? `?title=${encodeURIComponent(title)}` : ''), 2, 40000),
  /** Queue the missing versions for ONE series. The server refuses library-wide on purpose. */
  scanverStart: async (title: string) => {
    const r = await fetch(`/api/scanver/start?title=${encodeURIComponent(title)}`, { method: 'POST' })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Could not start')
    return r.json() as Promise<{ queued: number }>
  },
  /** Queue the missing versions for EVERY series at once. Big action — the UI confirms before calling this. */
  scanverStartAll: async () => {
    const r = await fetch('/api/scanver/start-all', { method: 'POST' })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Could not start')
    return r.json() as Promise<{ series: number; queued: number }>
  },
  updateProgress: () => getJson<UpdateProgress>('/api/library/update/progress'),
  // Start a library update (or join one already running) and resolve with the summary when it finishes —
  // polling /progress rather than holding a long POST open (which dropped over Tailscale → false "failed").
  runLibraryUpdate: (onPct?: (pct: number, titleDone: number, titleTotal: number) => void): Promise<UpdateSummary | null> =>
    fetch('/api/library/update', { method: 'POST' }).catch(() => null).then(
      () =>
        new Promise<UpdateSummary | null>((resolve) => {
          let fails = 0
          const t = setInterval(async () => {
            const p = await getJson<UpdateProgress>('/api/library/update/progress').catch(() => null)
            if (!p) { if (++fails > 20) { clearInterval(t); resolve(null) } return } // ~10s unreachable → give up
            fails = 0
            if (p.total > 0) onPct?.(Math.round((p.done / p.total) * 100), p.titleDone ?? 0, p.titleTotal ?? 0)
            if (!p.running) { clearInterval(t); resolve(p.summary ?? null) }
          }, 500)
        }),
    ),
  // Resolve a pasted source URL (e.g. https://atsu.moe/manga/-tya) to an installed source's manga.
  resolve: async (url: string) => {
    const r = await fetch(`/api/resolve?url=${encodeURIComponent(url)}`)
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || "Couldn't open that URL")
    return r.json() as Promise<{ sourceId: string; mangaUrl: string; title: string; cover?: string }>
  },
  history: (offset = 0, limit?: number) => getJson<HistoryPage>(`/api/history?offset=${offset}${limit ? `&limit=${limit}` : ''}`),
  popular: (id: string, page = 1, signal?: AbortSignal) => getJson<PageResult>(`/api/sources/${id}/popular?page=${page}`, 2, 15000, signal),
  latest: (id: string, page = 1, signal?: AbortSignal) => getJson<PageResult>(`/api/sources/${id}/latest?page=${page}`, 2, 15000, signal),
  search: (id: string, q: string, page = 1, signal?: AbortSignal) =>
    getJson<PageResult>(`/api/sources/${id}/search?q=${encodeURIComponent(q)}&page=${page}`, 2, 15000, signal),
  detail: (id: string, url: string, refresh = false, signal?: AbortSignal) =>
    getJson<Detail>(`/api/sources/${id}/manga?url=${encodeURIComponent(url)}${refresh ? '&refresh=true' : ''}`, 2, 15000, signal),
  mangaState: (id: string, url: string) =>
    getJson<MangaState>(`/api/manga/state?source=${id}&url=${encodeURIComponent(url)}`),
  addLibrary: (id: string, url: string) =>
    fetch(`/api/library?source=${id}&url=${encodeURIComponent(url)}`, { method: 'POST' }),
  removeLibrary: (id: string, url: string) =>
    fetch(`/api/library?source=${id}&url=${encodeURIComponent(url)}`, { method: 'DELETE' }),
  setMangaBookmark: (id: string, url: string, on: boolean) =>
    fetch(`/api/manga/bookmark?source=${id}&url=${encodeURIComponent(url)}&on=${on}`, { method: 'POST' }),
  setSkipParts: (id: string, url: string, on: boolean) =>
    fetch(`/api/manga/skip-parts?source=${id}&url=${encodeURIComponent(url)}&on=${on}`, { method: 'POST' }),
  downloadCount: (title: string) => getJson<{ count: number }>(`/api/downloads/count?title=${encodeURIComponent(title)}`),
  deleteDownloads: (title: string) => fetch(`/api/downloads?title=${encodeURIComponent(title)}`, { method: 'DELETE' }),
  pages: (id: string, chapter: string, title?: string, name?: string) => {
    let u = `/api/chapter/pages?source=${id}&chapter=${encodeURIComponent(chapter)}`
    if (title) u += `&title=${encodeURIComponent(title)}`
    if (name) u += `&name=${encodeURIComponent(name)}`
    return getJson<{ count: number }>(u)
  },
  recordHistory: (id: string, manga: string, chapter: string, title: string, name: string, thumb?: string | null) =>
    fetch(`/api/history?source=${id}&manga=${encodeURIComponent(manga)}&chapter=${encodeURIComponent(chapter)}&title=${encodeURIComponent(title)}&name=${encodeURIComponent(name)}${thumb ? `&thumb=${encodeURIComponent(thumb)}` : ''}`, { method: 'POST' }),
  /** Where you stopped in a chapter (0..1). Sent on leaving it; the server drops ~0 and ~1. */
  setPosition: (id: string, manga: string, chapter: string, frac: number) =>
    fetch(`/api/position?source=${id}&manga=${encodeURIComponent(manga)}&chapter=${encodeURIComponent(chapter)}&frac=${frac}`, { method: 'POST' }),
  setRead: (id: string, manga: string, chapter: string, read: boolean) =>
    fetch(`/api/read?source=${id}&manga=${encodeURIComponent(manga)}&chapter=${encodeURIComponent(chapter)}&read=${read}`, { method: 'POST' }),
  // Bulk mark read/unread in ONE request (vs one /api/read per chapter) — the mark-all path.
  setReadBulk: (id: string, manga: string, chapters: string[], read: boolean) =>
    fetch(`/api/read/bulk?source=${id}&manga=${encodeURIComponent(manga)}&read=${read}`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ chapters }),
    }),
  setBookmark: (id: string, manga: string, chapter: string, on: boolean) =>
    fetch(`/api/bookmarks?source=${id}&manga=${encodeURIComponent(manga)}&chapter=${encodeURIComponent(chapter)}&on=${on}`, { method: 'POST' }),

  getSettings: () => getJson<SettingsInfo>('/api/settings'),
  flaresolverrTest: (url?: string) => getJson<FlareTest>(`/api/flaresolverr/test${url ? `?url=${encodeURIComponent(url)}` : ''}`),
  // Self-test the MangaFire → solver pipeline (health + a real popular fetch). Slow (a real cold solve).
  solverTest: () => getJson<SolverTest>('/api/dev/solver/test', 0, 120000),
  flaresolverrEvents: (since?: number) => getJson<{ lastId: number; events: { id: number; host: string; phase: string; cookies: number }[] }>(`/api/flaresolverr/events${since != null ? `?since=${since}` : ''}`),
  // MangaFire solver sidecar events — a fresh /@waf captcha solve.
  solverEvents: (since?: number) => getJson<{ lastId: number; events: { id: number; host: string; phase: string }[] }>(`/api/solver/events${since != null ? `?since=${since}` : ''}`),
  backupPreview: async (data: ArrayBuffer) => {
    const r = await fetch('/api/backup/preview', { method: 'POST', body: data })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Preview failed')
    return r.json() as Promise<{ total: number; manga: { title: string; source: string; chapters: number; read: number; inLibrary: boolean }[]; hasSettings?: boolean; repos?: number; extensions?: number }>
  },
  // Restore is a background job (so the UI can show a progress bar): start it, then poll progress.
  importStart: async (data: ArrayBuffer) => {
    const r = await fetch('/api/backup/import', { method: 'POST', body: data })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Import failed')
    return r.json() as Promise<ImportJob>
  },
  importProgress: async (): Promise<ImportJob | null> => {
    const r = await fetch('/api/backup/import/progress')
    if (r.status === 204) return null
    return r.json() as Promise<ImportJob>
  },
  // Scheduled local snapshots on the data disk.
  localBackups: () => getJson<LocalBackup[]>('/api/backup/local'),
  localBackupCreate: async (): Promise<LocalBackup> => {
    const r = await fetch('/api/backup/local/create', { method: 'POST' })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Backup failed')
    return r.json() as Promise<LocalBackup>
  },
  localBackupPreview: async (name: string): Promise<BackupPreview> => {
    const r = await fetch('/api/backup/local/preview', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ name }) })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Preview failed')
    return r.json() as Promise<BackupPreview>
  },
  localBackupRestore: async (name: string): Promise<ImportJob> => {
    const r = await fetch('/api/backup/local/restore', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ name }) })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Restore failed')
    return r.json() as Promise<ImportJob>
  },
  localBackupDelete: async (name: string): Promise<void> => {
    const r = await fetch('/api/backup/local', { method: 'DELETE', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ name }) })
    if (!r.ok && r.status !== 204) throw new Error('Delete failed')
  },
  exportBackup: async (include: string[], clientPrefs: string | null): Promise<Blob> => {
    const r = await fetch('/api/backup/export', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ include, clientPrefs }) })
    if (!r.ok) throw new Error('Export failed')
    return r.blob()
  },
  saveSettings: async (patch: Partial<{ downloadDir: string | null; downloadAsCbz: boolean; downloadConcurrency: number; parallelDownloads: number; perSourceParallel: boolean; perSourceLimit: number; visibleLanguages: string[]; autoUpdate: boolean; autoUpdateHours: number; autoUpdateHour: number; autoDownloadNew: boolean; healthCheckEnabled: boolean; healthCheckHour: number; autoBackupEnabled: boolean; autoBackupHour: number; autoBackupKeep: number; flareSolverrEnabled: boolean; flareSolverrUrl: string; flareSolverrSession: string; flareSolverrSessionTtlMinutes: number; flareSolverrTimeoutMs: number; usbBackupDir: string; discordWebhookUrl: string; notify: NotifyConfig; verboseLogging: boolean; autoSolveCaptcha: boolean; webviewEngine: string; workerDispatch: boolean; workerNode: string; workerUpdateChecking: boolean; parallelUpdateScan: boolean }>): Promise<SettingsInfo> => {
    const r = await fetch('/api/settings', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(patch) })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Save failed')
    return r.json()
  },
  backupToUsb: async (): Promise<BackupJob> => {
    const r = await fetch('/api/dyno/backup-now', { method: 'POST' })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Backup failed to start')
    return r.json()
  },
  usbBackupProgress: () => getJson<BackupJob>('/api/dyno/backup/progress'),
  relocatePlan: async (root: string): Promise<RelocatePreview> => {
    const r = await fetch('/api/relocate/plan', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ root }) })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Could not read that path')
    return r.json()
  },
  relocateStart: async (root: string, mode: 'move' | 'copy' | 'point') => {
    const r = await fetch('/api/relocate/start', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ root, mode }) })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Could not start the relocate')
    return r
  },
  relocateProgress: () => getJson<RelocateProgress>('/api/relocate/progress'),
  diag: (id: string) => getJson<DiagResult>(`/api/diag?source=${id}`, 0, 30000),
  devStats: () => getJson<DevStats>('/api/dev/stats'),
  version: () => getJson<VersionInfo>('/api/version'),
  simulateUpdate: (source: string, manga: string) => fetch(`/api/dev/simulate-update?source=${source}&manga=${encodeURIComponent(manga)}`, { method: 'POST' }).then((r) => r.json() as Promise<{ title: string; newChapters: number; autoDownloaded: boolean }>),
  deleteHistory: (id: string, manga: string) =>
    fetch(`/api/history?source=${id}&manga=${encodeURIComponent(manga)}`, { method: 'DELETE' }),
  clearHistory: () => fetch('/api/history/clear', { method: 'POST' }),
  clearNewChapters: () => fetch('/api/library/clear-new', { method: 'POST' }).then((r) => r.json() as Promise<{ count: number }>),

  // Tracker sync (AniList)
  trackStatus: () => getJson<TrackStatus>('/api/track/status'),
  trackSetClientId: (clientId: string) =>
    fetch('/api/track/config', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ clientId }) }),
  trackSubmitToken: async (token: string): Promise<TrackStatus> => {
    const r = await fetch('/api/track/auth/anilist', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ token }) })
    if (!r.ok) {
      const t = await r.text().catch(() => '')
      let msg = t
      try { const j = JSON.parse(t); if (j?.error) msg = j.error } catch { /* non-JSON body */ }
      throw new Error(msg || 'AniList rejected the token')
    }
    return r.json() as Promise<TrackStatus>
  },
  trackDisconnect: () => fetch('/api/track/disconnect', { method: 'POST' }),
  trackSetOptions: (opts: { progressOnly?: boolean; autoLinkOnAdd?: boolean; autoLinkThreshold?: number; autoSyncAfterScan?: boolean }) =>
    fetch('/api/track/options', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(opts) }),
  trackSearch: (q: string) => getJson<TrackHit[]>(`/api/track/search?q=${encodeURIComponent(q)}`, 1, 20000),
  trackMatch: (id: string, manga: string, covers = false) => getJson<TrackMatch>(`/api/track/match?source=${id}&manga=${encodeURIComponent(manga)}${covers ? '&covers=true' : ''}`, 1, 25000),
  trackPreview: (id: string, manga: string) => getJson<TrackPreview>(`/api/track/preview?source=${id}&manga=${encodeURIComponent(manga)}`),
  trackLinks: () => getJson<Record<string, number>>('/api/track/links'),
  trackLink: (id: string, manga: string) => getJson<{ mediaId: number | null }>(`/api/track/link?source=${id}&manga=${encodeURIComponent(manga)}`),
  trackSetLink: (id: string, manga: string, mediaId: number) =>
    fetch(`/api/track/link?source=${id}&manga=${encodeURIComponent(manga)}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ mediaId }) }),
  trackUnlink: (id: string, manga: string) =>
    fetch(`/api/track/link?source=${id}&manga=${encodeURIComponent(manga)}`, { method: 'DELETE' }),
  trackSync: (id: string, manga: string) =>
    fetch(`/api/track/sync?source=${id}&manga=${encodeURIComponent(manga)}`, { method: 'POST' }).then((r) => r.json() as Promise<TrackSyncResult>),
  trackSyncAll: () => fetch('/api/track/sync-all', { method: 'POST' }).then((r) => r.json() as Promise<TrackSyncAll>),

  // Extensions + repositories
  extensions: () => getJson<ExtInstalled[]>('/api/extensions'),
  extCheckUpdates: () => fetch('/api/extensions/check-updates', { method: 'POST' }).then((r) => r.json() as Promise<string[]>),
  extChangelog: (pkg: string) => getJson<Changelog>(`/api/extensions/changelog?pkg=${encodeURIComponent(pkg)}`),
  extAvailable: (q: string) => getJson<ExtAvailable[]>(`/api/extensions/available?q=${encodeURIComponent(q)}`, 0, 60000),
  extInstall: async (pkg: string) => {
    const r = await fetch('/api/extensions/install', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ pkg }) })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Install failed')
    return r.json()
  },
  extInstallLocal: async (file: File) => {
    const r = await fetch('/api/extensions/install-local', { method: 'POST', body: file })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Sideload failed')
    return r.json() as Promise<{ pkg: string; name: string; sources: number }>
  },
  extUninstall: (pkg: string) => fetch(`/api/extensions?pkg=${encodeURIComponent(pkg)}`, { method: 'DELETE' }),
  /** Forget that a chapter is unavailable, so it can be downloaded again. */
  clearUnavailable: (url: string) => fetch(`/api/downloads/unavailable?url=${encodeURIComponent(url)}`, { method: 'DELETE' }),
  repos: () => getJson<string[]>('/api/repos'),
  repoStats: () => getJson<{ url: string; extensions: number; sources: number }[]>('/api/repos/stats'),
  addRepo: async (url: string): Promise<string[]> => {
    const r = await fetch('/api/repos', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ url }) })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Failed to add repo')
    return r.json()
  },
  removeRepo: (url: string) => fetch(`/api/repos?url=${encodeURIComponent(url)}`, { method: 'DELETE' }).then((r) => r.json() as Promise<string[]>),
  betaRepos: () => getJson<string[]>('/api/repos/beta'),
  setBetaRepo: (url: string, beta: boolean): Promise<string[]> =>
    fetch('/api/repos/beta', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ url, beta }) }).then((r) => r.json() as Promise<string[]>),
  vrfStatus: () => getJson<VrfStatus>('/api/extensions/mangafire-vrf'),
  vrfUpload: async (jsonText: string): Promise<VrfStatus> => {
    const r = await fetch('/api/extensions/mangafire-vrf', { method: 'POST', body: jsonText })
    if (!r.ok) throw new Error((await r.json().catch(() => ({})))?.error || 'Upload failed')
    return r.json()
  },
  vrfRevert: () => fetch('/api/extensions/mangafire-vrf', { method: 'DELETE' }),
  vrfTest: () => fetch('/api/extensions/mangafire-vrf/test', { method: 'POST' }).then((r) => r.json() as Promise<VrfTest>),
  devStorage: () => getJson<DevStorage>('/api/dev/storage', 0, 120000),
  devState: () => getJson<DevBucket[]>('/api/dev/state'),
  devStateContent: (name: string) => getJson<{ name: string; content: string }>(`/api/dev/state/content?name=${encodeURIComponent(name)}`),
  devRequests: () => getJson<ReqLog[]>('/api/dev/requests'),
  devRequestsClear: () => fetch('/api/dev/requests/clear', { method: 'POST' }),
  devRestart: () => fetch('/api/dev/restart', { method: 'POST' }),
  seriesBackfillPreview: () => getJson<SeriesBackfillResult>('/api/dev/series-backfill/preview', 0, 120000),
  seriesBackfillRun: async (): Promise<SeriesBackfillResult> => {
    const r = await fetch('/api/dev/series-backfill', { method: 'POST' })
    if (!r.ok) throw new Error('Backfill failed')
    return r.json() as Promise<SeriesBackfillResult>
  },
  clearWebviewCookies: (host?: string) => fetch(`/api/dev/webview/clear-cookies${host ? `?host=${encodeURIComponent(host)}` : ''}`, { method: 'POST' }).then((r) => r.json() as Promise<{ cleared: number }>),
  cookieHosts: () => getJson<CookieHost[]>('/api/dev/webview/cookie-hosts'),
  jcefPool: () => getJson<JcefPool[]>('/api/dev/jcef/pool', 0, 8000),
  jcefReset: () => fetch('/api/dev/jcef/reset', { method: 'POST' }).then((r) => r.json() as Promise<{ disposed: number }>),
  devShutdown: () => fetch('/api/dev/shutdown', { method: 'POST' }),
  devCaptcha: () => getJson<DevCaptcha>('/api/dev/captcha/generate', 0, 60000),
  autosolveEvents: (since?: number) => getJson<{ lastId: number; events: { id: number; phase: string; detail: string }[] }>(`/api/webview/autosolve/events${since != null ? `?since=${since}` : ''}`),
  captchaStats: () => getJson<CapStats>('/api/dev/captcha/stats'),
  mullvad: () => getJson<Mullvad>('/api/mullvad', 0, 10000),
  // Server-side internet reachability (the phone reaches the LAN server even when the server has no egress).
  netStatus: () => getJson<NetStatus>('/api/net/status', 0, 6000),
  netCheck: async (): Promise<NetStatus> => {
    const r = await fetch('/api/net/check', { method: 'POST' })
    if (!r.ok) throw new Error(`check HTTP ${r.status}`)
    return r.json()
  },
  // Clears IP-bound network state (cf_clearance cookies, stale sockets, stuck sources) so a VPN / exit-node
  // switch takes effect without restarting the server. Caches only — never touches library/downloads.
  resetEgress: async (): Promise<{ jcefCookies: number }> => {
    const r = await fetch('/api/egress/reset', { method: 'POST' })
    if (!r.ok) throw new Error(`reset HTTP ${r.status}`)
    return r.json()
  },
  devCaptchaSolve: (imageA: string, imageB: string) =>
    fetch('/api/dev/captcha/solve', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ imageA, imageB }) })
      .then((r) => { if (!r.ok) throw new Error(`solve HTTP ${r.status}`); return r.json() as Promise<CapSolve> }),
  devSourceDiag: (id: string) => getJson<SourceDiag>(`/api/dev/source/${id}/diag`),
  devSourceRaw: (id: string, url: string) =>
    fetch(`/api/dev/source/${id}/raw`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ url }) }).then((r) => r.json() as Promise<RawResult>),

  downloads: () => getJson<Downloads>('/api/downloads'),
  enqueueDownload: (source: string, manga: string, title: string, chapters: { url: string; name: string }[]) =>
    fetch('/api/downloads', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ source, manga, title, chapters }) }),
  stopDownload: (id: string) => fetch(`/api/downloads/stop?id=${encodeURIComponent(id)}`, { method: 'POST' }),
  stopAllDownloads: () => fetch('/api/downloads/stop-all', { method: 'POST' }),
  clearDownloads: () => fetch('/api/downloads/clear', { method: 'POST' }),
  removeDownload: (id: string) => fetch(`/api/downloads/remove?id=${encodeURIComponent(id)}`, { method: 'POST' }),
  moveDownload: (id: string, dir: 'up' | 'down') => fetch(`/api/downloads/move?id=${encodeURIComponent(id)}&dir=${dir}`, { method: 'POST' }),
  resumeDownload: (id: string) => fetch(`/api/downloads/resume?id=${encodeURIComponent(id)}`, { method: 'POST' }),
  resumeAllDownloads: () => fetch('/api/downloads/resume-all', { method: 'POST' }),
  forceRetryDownload: (id: string) => fetch(`/api/downloads/force-retry?id=${encodeURIComponent(id)}`, { method: 'POST' }),
  // Whole-instance data migration (dev). manifest = what an export from here contains; preview = what a
  // package would restore (read-only); import applies it (restart after).
  dataMigrateManifest: () => getJson<MigManifest>('/api/dev/migrate/manifest'),
  dataMigratePreview: (file: File) => fetch('/api/dev/migrate/preview', { method: 'POST', body: file }).then(async (r) => { if (!r.ok) throw await r.json().catch(() => ({ error: 'unreadable package' })); return r.json() as Promise<MigManifest> }),
  dataMigrateImport: (file: File) => fetch('/api/dev/migrate/import', { method: 'POST', body: file }).then(async (r) => { if (!r.ok) throw await r.json().catch(() => ({ error: 'import failed' })); return r.json() as Promise<{ files: number }> }),

  stats: () => getJson<Stats>('/api/stats'),

  // Mass download (whole-library)
  massPlan: () => getJson<MassPlan>('/api/downloads/mass/plan'),
  massStart: (items: { sourceId: string; mangaUrl: string }[]) =>
    fetch('/api/downloads/mass/start', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ items }) }).then((r) => r.json() as Promise<{ count: number }>),

  // Download manager (on-disk content)
  manageDownloads: () => getJson<ManageResult>('/api/downloads/manage'),
  manageChapters: (title: string) => getJson<ManagedChapter[]>(`/api/downloads/manage/chapters?title=${encodeURIComponent(title)}`),
  deleteDownloadChapter: (title: string, chapter: string) => fetch(`/api/downloads/chapter?title=${encodeURIComponent(title)}&chapter=${encodeURIComponent(chapter)}`, { method: 'DELETE' }),
  markSeriesUnread: (title: string) => fetch(`/api/downloads/manage/mark-unread?title=${encodeURIComponent(title)}`, { method: 'POST' }).then((r) => r.json() as Promise<{ count: number }>),
  deleteIncomplete: (title: string) => fetch(`/api/downloads/manage/delete-incomplete?title=${encodeURIComponent(title)}`, { method: 'POST' }).then((r) => r.json() as Promise<{ count: number }>),
  repairDownloads: (title: string) => fetch(`/api/downloads/manage/repair?title=${encodeURIComponent(title)}`, { method: 'POST' }).then((r) => r.json() as Promise<{ count: number }>),
  brokenDownloads: () => getJson<BrokenReport>('/api/downloads/broken'),
  // Background scan + poll (not a long-held request that drops on phone/Tailscale → false "scan failed").
  scanCorrupt: (onProgress?: (done: number, total: number) => void): Promise<CorruptReport | null> =>
    fetch('/api/downloads/scan/corrupt/start', { method: 'POST' }).catch(() => null).then(
      () => new Promise<CorruptReport | null>((resolve) => {
        let fails = 0
        const t = setInterval(async () => {
          const p = await getJson<{ running: boolean; done: number; total: number; report: CorruptReport | null }>('/api/downloads/scan/corrupt/progress').catch(() => null)
          if (!p) { if (++fails > 30) { clearInterval(t); resolve(null) } return } // ~24s unreachable → give up
          fails = 0
          onProgress?.(p.done, p.total)
          if (!p.running) { clearInterval(t); resolve(p.report ?? null) }
        }, 800)
      }),
    ),
  repairCorrupt: (title: string) => fetch(`/api/downloads/scan/repair?title=${encodeURIComponent(title)}`, { method: 'POST' }).then((r) => r.json() as Promise<{ count: number }>),
  manifestInfo: () => getJson<ManifestInfo>('/api/downloads/manifest'),
  manifestProgress: () => getJson<ManifestProgress>('/api/downloads/manifest/progress'),
  manifestGenerate: (deep: boolean) => fetch(`/api/downloads/manifest/generate?deep=${deep}`, { method: 'POST' }),
  manifestVerify: () => fetch('/api/downloads/manifest/verify', { method: 'POST' }),
  logs: (level = 'warn', limit = 200) => getJson<LogEntry[]>(`/api/logs?level=${level}&limit=${limit}`),
  healthSources: () => getJson<HealthReport>('/api/health/sources'),
  runHealthSweep: () => fetch('/api/health/sweep', { method: 'POST' }).then((r) => r.json() as Promise<SweepProgress>),
  sweepProgress: () => getJson<SweepProgress>('/api/health/sweep/progress'),
  healthServices: () => getJson<ServicesHealth>('/api/health/services'),
  webhookPing: () => fetch('/api/webhooks/test/ping', { method: 'POST' }).then((r) => r.json() as Promise<WebhookResult>),
  webhookSample: (source: string, mangaUrl: string, kind: string) =>
    fetch('/api/webhooks/test/sample', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ source, mangaUrl, kind }) }).then((r) => r.json() as Promise<WebhookResult>),
  notifyStatus: () => getJson<{ rateLimitedAtMs: number; retryAfter: number }>('/api/notify/status'),
  migratePreview: (fromSource: string, fromUrl: string, toSource: string, toUrl: string) =>
    getJson<MigratePreview>(`/api/migrate/preview?fromSource=${fromSource}&fromUrl=${encodeURIComponent(fromUrl)}&toSource=${toSource}&toUrl=${encodeURIComponent(toUrl)}`, 1, 25000),
  migrateStart: (body: { fromSource: string; fromUrl: string; toSource: string; toUrl: string; deleteOldDownloads: boolean; reDownload: boolean }) =>
    fetch('/api/migrate', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }).then((r) => r.json() as Promise<MigrateProgress>),
  migrateProgress: () => getJson<MigrateProgress>('/api/migrate/progress'),
  // ---- Worker pool (distributed IP-pool fetch nodes) ----
  workers: () => getJson<WorkerStatus[]>('/api/workers', 1, 12000),
  addWorker: async (name: string, url: string, token: string) => {
    const r = await fetch('/api/workers', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ name, url, token }) })
    if (!r.ok) throw new Error((await r.json().catch(() => ({}))).error || 'Could not add worker')
    return r.json() as Promise<WorkerStatus>
  },
  removeWorker: (name: string) => fetch(`/api/workers?name=${encodeURIComponent(name)}`, { method: 'DELETE' }),
  enableWorker: (name: string, on: boolean) => fetch(`/api/workers/enable?name=${encodeURIComponent(name)}&on=${on}`, { method: 'POST' }),
  spreadExits: async (): Promise<SpreadResult> => {
    const r = await fetch('/api/workers/spread-exits', { method: 'POST' })
    if (!r.ok) throw new Error('spread failed')
    return r.json() as Promise<SpreadResult>
  },
  workersAlert: (): Promise<string | null> =>
    getJson<{ alert: string | null }>('/api/workers/alert').then((r) => r.alert).catch(() => null),
  updates: () => getJson<UpdatesInfo>('/api/updates'),
  testWorker: async (url: string, token: string) => {
    const r = await fetch('/api/workers/test', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ url, token }) })
    return r.json() as Promise<WorkerStatus>
  },
  syncWorkerExtensions: async (name: string) => {
    const r = await fetch(`/api/workers/sync-extensions?name=${encodeURIComponent(name)}`, { method: 'POST' })
    return r.json() as Promise<{ synced: number; failed: number; total: number; changed: number; errors: string[] }>
  },
  workerExtensions: (name: string) => getJson<WorkerExt[]>(`/api/workers/extensions?name=${encodeURIComponent(name)}`, 1, 20000),
  workerUsage: (name: string) => getJson<WorkerUsage>(`/api/workers/usage?name=${encodeURIComponent(name)}`, 1, 15000),
  workerExitNodes: (name: string) => getJson<ExitNodesDto>(`/api/workers/exit-nodes?name=${encodeURIComponent(name)}`, 1, 20000),
  workerSetExit: async (name: string, node: string) => {
    const r = await fetch(`/api/workers/exit-node?name=${encodeURIComponent(name)}&node=${encodeURIComponent(node)}`, { method: 'POST' })
    return r.json() as Promise<{ ok: boolean; error?: string }>
  },
  fleetFlows: () => getJson<FleetDto>('/api/fleet/flows', 1, 15000),
}

export interface FleetSource { id: number; name: string }
export interface FleetShip { seq: number; source: string }
export interface FleetWorker { name: string; online: boolean; egressIp?: string | null; exitCity: string; lat?: number | null; lon?: number | null; inflight: number; sources: FleetSource[]; ships: FleetShip[] }
export interface NodeUpdate { name: string; commit: string; behind: number }
export interface UpdatesInfo { latest: string; nodes: NodeUpdate[]; newCommits: string[] }
export interface SpreadAssign { worker: string; city?: string | null; label?: string | null; ping?: number | null; applied: boolean; note?: string | null }
export interface SpreadResult { assignments: SpreadAssign[]; message: string }
export interface FleetDto { mainLat: number; mainLon: number; workers: FleetWorker[] }

export interface WorkerExt { pkg: string; name: string; version: string; beta: boolean; sources: number }
export interface ExitNode { name: string; ip: string; online: boolean; current: boolean }
export interface ExitCity { code: string; label: string; online: number; total: number; current: boolean; ping?: number | null }
export interface ExitNodesDto { available: boolean; current: string; nodes: ExitNode[]; error?: string; auto?: boolean; cities?: ExitCity[]; currentCity?: string }

export interface WorkerMetrics { cpuPct: number | null; memPct: number | null; memUsedGb: number | null; memTotalGb: number | null; tempC: number | null; diskFreeGb: number | null; diskTotalGb: number | null; diskPct: number | null; netRxBytes: number | null; netTxBytes: number | null; load1: number | null }
export interface ScanCur { source: string; title: string; manga?: string; ms?: number }
export interface DlCur { source: string; title: string; chapter: string; pagesDone: number; pagesTotal: number; manga?: string; ms?: number }
export interface WorkerStatus { name: string; url: string; enabled: boolean; online: boolean; egressIp?: string | null; inflight?: number | null; metrics?: WorkerMetrics | null; version?: string | null; uptimeS?: number | null; error?: string | null; checking?: boolean; exitCity?: string | null; scanDone?: number; scanTotal?: number; scanCur?: ScanCur[]; dlCur?: DlCur[] }
export interface UsageStat { min: number; max: number; avg: number }
export interface UsageWindow { samples: number; ram: UsageStat; cpu: UsageStat; temp: UsageStat; disk: UsageStat }
export interface WorkerUsage { ramTotalGb: number; diskTotalGb: number; h1: UsageWindow; h24: UsageWindow; boot: UsageWindow; ramSpark: number[] }

export interface MigrateSide { sourceName: string; title: string; cover?: string | null; total: number; readCount: number; readUpTo: string; bookmarks: number; downloaded: number }
export interface MigratePreview { from: MigrateSide; to: MigrateSide; willCarryRead: number; unmatchedRead: number; willCarryBookmarks: number; unmatchedBookmarks: number; chapterDiff: number; unnumbered: number }
export interface MigrateProgress { running: boolean; finished: boolean; phase: string; error: string; steps: string[] }

export interface WebhookResult { ok: boolean; status: number; rateLimited: boolean; retryAfter?: number; error?: string }
export interface NotifyConfig { enabled: boolean; libraryCheck: boolean; newChapters: boolean; downloadStart: boolean; downloadComplete: boolean; downloadFailed: boolean; sourceHealth: boolean; serviceHealth: boolean; workerHealth: boolean; needsVerify: boolean; coverStyle: string }

export interface HealthSource {
  id: string; name: string; lang: string; cfState: 'green' | 'orange' | 'red'
  down: boolean; imagesDown: boolean; usesWebView: boolean
  circuitApiOpen: boolean; circuitImagesOpen: boolean
  lastOkMs: number; lastFailMs: number; lastPingMs: number
}
export interface HealthReport { sources: HealthSource[]; healthy: number; degraded: number; down: number }
export interface SweepProgress { done: number; total: number; running: boolean }
export interface ServiceStatus { configured: boolean; reachable: boolean; url?: string | null; detail?: string | null; error?: string | null }
export interface ServicesHealth { flareSolverr: ServiceStatus; solver: ServiceStatus }

export interface BrokenSeries { title: string; broken: string[]; total: number }
export interface BrokenReport { series: BrokenSeries[]; totalBroken: number }
export interface CorruptChapter { name: string; badPages: number; pages: number }
export interface CorruptSeries { title: string; chapters: CorruptChapter[] }
export interface CorruptReport { series: CorruptSeries[]; totalChapters: number; totalBadPages: number }
export interface ManifestInfo { exists: boolean; deep?: boolean; generatedAt?: number; totalFiles?: number; totalBytes?: number; series?: number }
export interface VerifyChanged { series: string; savedFiles: number; curFiles: number; savedBytes: number; curBytes: number; chapters: string[] }
export interface VerifyReport { ok: boolean; deep: boolean; seriesTotal: number; seriesMatched: number; missing: string[]; extra: string[]; changed: VerifyChanged[] }
export interface ManifestProgress { running: boolean; done: number; total: number; phase: string; saved: ManifestInfo; report?: VerifyReport | null }
export interface LogEntry { ts: number; level: string; logger: string; msg: string }

export interface StatSeries { title: string; count: number; sourceId: string; mangaUrl: string; thumbnailUrl?: string | null }
export interface StatRecent { title: string; chapter: string; readAt: number; sourceId: string; mangaUrl: string; thumbnailUrl?: string | null }
export interface Stats { chaptersRead: number; seriesInLibrary: number; readThisWeek: number; topSeries: StatSeries[]; recent: StatRecent[] }

export interface MassPlanItem { sourceId: string; mangaUrl: string; title: string; source: string; total: number; downloaded: number; missing: number }
export interface MassPlan { items: MassPlanItem[]; totalMissing: number; seriesWithMissing: number }

export interface ManagedSeries { title: string; chapters: number; incomplete: number; bytes: number; hasCover: boolean; sourceName: string }
/** Manage-downloads response. `warming` is true only while the on-disk cache is being built the first time. */
export interface ManageResult { series: ManagedSeries[]; warming: boolean }
export interface ManagedChapter { name: string; pages: number; bytes: number; cbz: boolean; complete: boolean }

export interface MigItem { key: string; label: string; files: number; bytes: number; detail: string }
export interface MigManifest { files: number; bytes: number; items: MigItem[] }
export interface DlChapterRef { url: string; name: string; cls?: string } // cls: "" | "gone" | "alternative" | "transient"
export interface DlTask {
  id: string; mangaKey: string; mangaTitle: string; state: string
  total: number; done: number; failed: number
  currentChapter: string; currentChapterUrl: string; pagesDone: number; pagesTotal: number
  kbps: number; error: string; failedChapters: DlChapterRef[]; tag: string
  failClass?: string; autoRetries?: number // "" | "transient" | "alternative" | "gone"
  retryAt?: number; reArms?: number // parked-for-retry: epoch ms it re-runs, and re-arm count
  sourceId?: string; sourceName?: string // for the per-source download tabs
  sourceRestUntil?: number // queued behind a rate-limited source: epoch ms it resumes (0 = not resting)
  vfHost?: string // state==="waitvf": host whose human-check must be solved to resume
  worker?: string // "W-0001" when running on a worker node; "" = local
}
export interface Downloads { tasks: DlTask[]; active: number; queued: number; totalKbps: number }
export interface UpdateSummary { newChapters: number; updatedManga: number; titles: { title: string; count: number }[]; checked?: number; failed?: number; failedTitles?: { source: string; title: string }[] }
export interface UpdateProgress { done: number; total: number; running: boolean; titleDone?: number; titleTotal?: number; summary?: UpdateSummary | null }
// Dev captcha tester: A = order strip, B = clickable grid. Both are data-URI images. count = shapes to click.
export interface DevCaptcha { captchaId: string; count: number; imageA: string; imageB: string }
export interface CapAttempt { at: number; result: string; clicks: number; tries: number; ms: number }
export interface CapStats { solved: number; failed: number; reloads: number; avgMs: number; recent: CapAttempt[] }
export interface Mullvad { ip: string; country: string; city: string; mullvad_exit_ip: boolean; mullvad_exit_ip_hostname: string; organization: string }
export interface JcefPool { host: string; size: number; busy: number; free: number; max: number }
export interface NetStatus { online: boolean; lastChecked: number; since: number }
export interface CapDet { name: string; conf: number; x0: number; y0: number; x1: number; y1: number }
export interface CapSolve { aDets: CapDet[]; bDets: CapDet[]; clicks: CapDet[]; missing: string[]; solved: boolean }

export interface ExtInstalled { pkg: string; name: string; version: string; lang: string; nsfw: boolean; sources: number; repo: string; usesWebView: boolean; beta?: boolean }
export interface ChangelogCommit { title: string; body: string; url: string; date: string }
export interface Changelog { commits: ChangelogCommit[]; githubUrl: string }
export interface VrfStatus { present: boolean; valid: boolean; build: string; mtime: number }
export interface VrfTest { ok: boolean; count: number; sample?: string | null; error?: string | null }
export interface DevBucket { label: string; bytes: number; path?: string }
export interface DevStorage { buckets: DevBucket[]; downloadsTop: DevBucket[]; downloadsDir: string; dataDir: string }
export interface ReqLog { t: number; method: string; host: string; path: string; code: number; ms: number }
export interface SourceDiag { id: string; name: string; baseUrl: string; host: string; cfBlocked: boolean; cooldownMs: number; flareUa?: string | null }
export interface RawResult { status: number; ms: number; contentType?: string | null; snippet: string; error?: string | null }
export interface ExtAvailable { pkg: string; name: string; version: string; lang: string; nsfw: boolean; installed: boolean; hasUpdate: boolean; repo: string }

export interface SettingsInfo { downloadDir: string | null; effectiveDownloadDir: string; dataDir: string; downloadAsCbz: boolean; downloadConcurrency: number; parallelDownloads: number; perSourceParallel: boolean; perSourceLimit: number; visibleLanguages: string[]; cloudflareBypass: boolean; autoUpdate: boolean; autoUpdateHours: number; autoUpdateHour: number; autoDownloadNew: boolean; healthCheckEnabled: boolean; healthCheckHour: number; autoBackupEnabled: boolean; autoBackupHour: number; autoBackupKeep: number; flareSolverrEnabled: boolean; flareSolverrUrl: string; flareSolverrSession: string; flareSolverrSessionTtlMinutes: number; flareSolverrTimeoutMs: number; usbBackupDir: string; discordWebhookUrl: string; notify: NotifyConfig; verboseLogging: boolean; autoSolveCaptcha: boolean; webviewEngine: string; workerDispatch: boolean; workerNode: string; workerUpdateChecking: boolean; parallelUpdateScan: boolean }
export interface BackupJob { running: boolean; state: string; phase: string; filesDone: number; filesTotal: number; bytesCopied: number; blobName: string; filesSkipped: number; error: string; target: string }
export interface DiagResult { source: string; baseUrl: string; pingMs: number; speedMbps: number; sampleBytes: number; ok: boolean; error?: string | null }
export interface DevStats {
  pid: number; uptimeMs: number; processRssMb: number
  heapUsedMb: number; heapCommittedMb: number; heapMaxMb: number; nonHeapUsedMb: number
  systemRamUsedMb: number; systemRamTotalMb: number
  processCpuPct: number
  threads: number; activeDownloads: number; queuedDownloads: number; installedSources: number
  jvm: string; os: string
}

export interface VersionInfo {
  version: string; commit: string; buildTime: string
  tech: { role: string; tech: string }[]
  changelog: { sha: string; date: string; subject: string }[]
}

export const STATUS_LABELS: Record<number, string> = {
  0: '', 1: 'Ongoing', 2: 'Completed', 3: 'Licensed', 4: 'Publishing finished', 5: 'Cancelled', 6: 'Hiatus',
}

// Image URLs (streamed by the backend).
export const coverUrl = (sourceId: string, url?: string | null, title?: string) =>
  url ? `/img/cover?source=${sourceId}&url=${encodeURIComponent(url)}${title ? `&title=${encodeURIComponent(title)}` : ''}` : ''

export const pageUrl = (sourceId: string, chapter: string, index: number, title?: string, name?: string) => {
  let u = `/img/page?source=${sourceId}&chapter=${encodeURIComponent(chapter)}&index=${index}`
  if (title) u += `&title=${encodeURIComponent(title)}`
  if (name) u += `&name=${encodeURIComponent(name)}`
  return u
}

/** Best-effort media-type from genres (Atsumaru-style badge). */
export function mediaType(genre?: string | null): 'manga' | 'manhwa' | 'manhua' | null {
  const g = (genre || '').toLowerCase()
  if (g.includes('manhwa') || g.includes('webtoon')) return 'manhwa'
  if (g.includes('manhua')) return 'manhua'
  if (g.includes('manga')) return 'manga'
  return null
}
