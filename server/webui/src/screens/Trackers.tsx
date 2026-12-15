import { useEffect, useRef, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { api, coverUrl, LibraryEntry, TrackStatus, TrackSyncRow } from '../api'
import { TrackMatchModal } from '../components/TrackMatchModal'

const keyOf = (e: { sourceId: string; url: string }) => `${e.sourceId}|${e.url}`

export default function Trackers() {
  const nav = useNavigate()
  const [status, setStatus] = useState<TrackStatus | null>(null)
  const [lib, setLib] = useState<LibraryEntry[]>([])
  const [links, setLinks] = useState<Record<string, number>>({})
  const [loading, setLoading] = useState(true)
  const [target, setTarget] = useState<LibraryEntry | null>(null)
  const [queue, setQueue] = useState<LibraryEntry[] | null>(null) // review-queue snapshot
  const [qi, setQi] = useState(0)
  const [matchAll, setMatchAll] = useState<{ scanned: number; linked: number; total: number } | null>(null)
  const [syncing, setSyncing] = useState(false)
  const [attention, setAttention] = useState<TrackSyncRow[] | null>(null)
  const [msg, setMsg] = useState('')
  const cancelAll = useRef(false)

  function load() {
    setLoading(true)
    Promise.all([api.trackStatus(), api.library(), api.trackLinks().catch(() => ({}))])
      .then(([s, l, k]) => { setStatus(s); setLib(l); setLinks(k) })
      .catch(() => {})
      .finally(() => setLoading(false))
  }
  useEffect(load, [])

  const unmatched = lib.filter((e) => !(keyOf(e) in links))
  const matched = lib.filter((e) => keyOf(e) in links)
  const refreshLinks = () => api.trackLinks().then(setLinks).catch(() => {})

  function openReview() {
    if (!unmatched.length) return
    setQueue(unmatched); setQi(0); setTarget(unmatched[0])
  }
  // Closing the modal: in review-queue mode, step to the next series; otherwise just close.
  function closeModal() {
    if (queue) {
      const ni = qi + 1
      if (ni < queue.length) { setQi(ni); setTarget(queue[ni]); return }
      setQueue(null)
    }
    setTarget(null)
  }

  async function runMatchAll() {
    cancelAll.current = false
    const todo = unmatched
    setMatchAll({ scanned: 0, linked: 0, total: todo.length })
    let scanned = 0, linked = 0, fails = 0
    for (const e of todo) {
      if (cancelAll.current) break
      try {
        const m = await api.trackMatch(e.sourceId, e.url)
        fails = 0
        const top = m.candidates[0]
        if (top && top.tier === 'strong') {
          const r = await api.trackSetLink(e.sourceId, e.url, top.mediaId)
          if (r.ok) { await api.trackSync(e.sourceId, e.url).catch(() => {}); linked++ }
        }
      } catch {
        // Repeated failures = AniList rate limit; stop instead of hammering it.
        if (++fails >= 4) { setMsg(`AniList rate-limited — stopped after ${linked} linked. Try again in a minute.`); break }
      }
      scanned++
      setMatchAll({ scanned, linked, total: todo.length })
      await new Promise((r) => setTimeout(r, 800)) // pace to respect AniList's rate limit
    }
    refreshLinks()
  }

  async function syncAll() {
    setSyncing(true); setMsg(''); setAttention(null)
    try {
      const r = await api.trackSyncAll()
      setMsg(`Pushed ${r.pushed} of ${r.checked} linked series`)
      setAttention(r.rows.filter((row) => !row.push && (row.error || row.reason.includes('drift'))))
    } catch (e) { setMsg(e instanceof Error ? e.message : 'Sync failed') }
    finally { setSyncing(false) }
  }

  if (loading) return <div className="settings"><h2 className="set-h">Trackers</h2><div className="set-hint">Loading…</div></div>

  if (!status?.connected) {
    return (
      <div className="settings">
        <h2 className="set-h">Trackers</h2>
        <section className="set-section"><div className="set-card">
          <div className="set-row-label">Not connected</div>
          <div className="set-hint">Connect your AniList account first to match and sync series.</div>
          <div className="set-actions"><button className="btn primary" onClick={() => nav('/settings')}>Go to Settings → Trackers</button></div>
        </div></section>
      </div>
    )
  }

  return (
    <div className="settings">
      <h2 className="set-h">Trackers</h2>

      <section className="set-section">
        <div className="set-section-h">AniList · {status.username}</div>
        <div className="set-card">
          <div className="set-kv"><span>Matched</span><code>{matched.length}</code></div>
          <div className="set-kv"><span>Unmatched</span><code>{unmatched.length}</code></div>
          <div className="set-actions">
            <button className="btn primary" disabled={!unmatched.length} onClick={openReview}>Review unmatched ({unmatched.length})</button>
            <button className="btn" disabled={!unmatched.length || !!matchAll} onClick={runMatchAll}>Match all high-confidence</button>
            <button className="btn" disabled={syncing} onClick={syncAll}>{syncing ? 'Syncing…' : 'Sync all now'}</button>
          </div>
          {matchAll && (
            <div className="set-hint" style={{ marginTop: 8 }}>
              Scanned {matchAll.scanned}/{matchAll.total} · linked {matchAll.linked} strong matches.
              {matchAll.scanned < matchAll.total && <> <button className="dl-link" onClick={() => { cancelAll.current = true }}>Stop</button></>}
            </div>
          )}
          {msg && <div className="set-msg" style={{ marginTop: 8 }}>{msg}</div>}
        </div>

        {attention && attention.length > 0 && (
          <div className="set-card">
            <div className="set-row-label">Needs attention ({attention.length})</div>
            <div className="set-hint">These linked series couldn’t sync. Open one to re-scan its chapters or re-link.</div>
            {attention.map((row) => (
              <div key={row.manga} className="set-kv" style={{ alignItems: 'start' }}>
                <span style={{ flex: 1 }}>{row.title}<br /><span className="set-hint">{row.error || row.reason}</span></span>
                <button className="btn" onClick={() => nav(`/manga/${row.source}?url=${encodeURIComponent(row.manga)}`)}>Open</button>
              </div>
            ))}
          </div>
        )}
      </section>

      {unmatched.length > 0 && (
        <section className="set-section">
          <div className="set-section-h">Unmatched ({unmatched.length})</div>
          <div className="trk-grid">
            {unmatched.slice(0, 120).map((e) => (
              <button key={keyOf(e)} className="trk-cell" onClick={() => { setQueue(null); setTarget(e) }}>
                <img src={coverUrl(e.sourceId, e.thumbnailUrl, e.title)} alt="" loading="lazy" />
                <span>{e.title}</span>
              </button>
            ))}
          </div>
        </section>
      )}

      {target && (
        <TrackMatchModal
          key={keyOf(target)}
          sourceId={target.sourceId}
          mangaUrl={target.url}
          localTitle={target.title}
          localThumb={target.thumbnailUrl}
          localHave={target.totalChapters}
          onClose={closeModal}
          onDone={() => refreshLinks()}
        />
      )}
    </div>
  )
}
