import { useEffect, useRef, useState } from 'react'
import { api, coverUrl, TrackMatch, TrackMatchHit, TrackPreview, TrackSyncResult } from '../api'

type Cand = Partial<TrackMatchHit> & { mediaId: number; title: string }

export function TrackMatchModal({ sourceId, mangaUrl, localTitle, localThumb, localHave, localRead, onClose, onDone }: {
  sourceId: string; mangaUrl: string; localTitle: string; localThumb?: string | null
  localHave?: number; localRead?: number
  onClose: () => void; onDone?: (linked: boolean) => void
}) {
  const [match, setMatch] = useState<TrackMatch | null>(null)
  const [cands, setCands] = useState<Cand[]>([])
  const [sel, setSel] = useState(0)
  const [preview, setPreview] = useState<TrackPreview | null>(null)
  const [err, setErr] = useState('')
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState<TrackSyncResult | null>(null)
  const [showSearch, setShowSearch] = useState(false)
  const [q, setQ] = useState('')
  const [searching, setSearching] = useState(false)
  const [paste, setPaste] = useState('')
  const loadedOnce = useRef(false)

  useEffect(() => {
    if (loadedOnce.current) return
    loadedOnce.current = true
    api.trackMatch(sourceId, mangaUrl, true).then((m) => {
      setMatch(m); setCands(m.candidates)
      const i = m.currentMediaId ? m.candidates.findIndex((c) => c.mediaId === m.currentMediaId) : 0
      setSel(i >= 0 ? i : 0)
    }).catch((e) => setErr(e instanceof Error ? e.message : 'Auto-match failed'))
    api.trackPreview(sourceId, mangaUrl).then(setPreview).catch(() => {})
  }, [sourceId, mangaUrl])

  const c: Cand | undefined = cands[sel]

  async function doSearch() {
    if (!q.trim()) return
    setSearching(true)
    try {
      const hits = await api.trackSearch(q.trim())
      // Prepend searched hits (no similarity — manual picks), keep them selectable.
      setCands((prev) => {
        const seen = new Set(prev.map((x) => x.mediaId))
        const add = hits.filter((h) => !seen.has(h.mediaId)) as Cand[]
        return [...add, ...prev]
      })
      setSel(0)
    } catch (e) { setErr(e instanceof Error ? e.message : 'Search failed') }
    finally { setSearching(false) }
  }
  function usePasted() {
    const m = paste.match(/(\d{2,})/)
    if (!m) { setErr('Paste an AniList URL or numeric ID'); return }
    const id = Number(m[1])
    setCands((prev) => prev.some((x) => x.mediaId === id) ? prev : [{ mediaId: id, title: `AniList #${id} (pasted)` }, ...prev])
    setSel(0); setErr('')
  }
  async function confirm() {
    if (!c) return
    setBusy(true); setErr('')
    try {
      const r = await api.trackSetLink(sourceId, mangaUrl, c.mediaId)
      if (!r.ok) throw new Error('Link failed')
      const sync = await api.trackSync(sourceId, mangaUrl)
      setResult(sync); onDone?.(true)
    } catch (e) { setErr(e instanceof Error ? e.message : 'Link failed') }
    finally { setBusy(false) }
  }
  async function unlink() {
    setBusy(true)
    try { await api.trackUnlink(sourceId, mangaUrl); onDone?.(false); onClose() }
    finally { setBusy(false) }
  }

  const tierColor = (t?: string) => t === 'strong' ? 'var(--ok, #2f6f4e)' : t === 'check' ? 'var(--warn, #9a5b00)' : 'var(--danger, #b23b3b)'
  const isNovel = (c?.format || '').toUpperCase() === 'NOVEL'
  const linked = !!match?.currentMediaId

  return (
    <div className="tmm-scrim" onClick={onClose}>
      <div className="tmm" onClick={(e) => e.stopPropagation()}>
        <div className="tmm-head">
          <span className="tmm-badge">TRACKER</span>
          <span className="tmm-title">Match to AniList</span>
          <button className="tmm-x" onClick={onClose} aria-label="Close">✕</button>
        </div>

        {result ? (
          <div className="tmm-body">
            <div className={'tmm-result ' + (result.push ? 'ok' : 'skip')}>
              {result.push
                ? `✓ Linked — pushed progress ${result.progress}, status ${result.status} to AniList`
                : `Linked. Nothing to push right now (${result.reason}).`}
            </div>
            {result.error && <div className="tmm-err">{result.error}</div>}
            <div className="tmm-acts"><button className="btn primary" onClick={onClose}>Done</button></div>
          </div>
        ) : (
          <div className="tmm-body">
            {err && <div className="tmm-err">{err}</div>}
            <div className="tmm-cmp">
              <div className="tmm-side local">
                <div className="tmm-lbl">Your library</div>
                <div className="tmm-row">
                  <img className="tmm-cover" src={coverUrl(sourceId, localThumb, localTitle)} alt="" loading="lazy" />
                  <div className="tmm-info">
                    <div className="tmm-ttl">{localTitle}</div>
                    <div className="tmm-meta">{localHave != null && <span><b>{localHave}</b> ch have</span>} {localRead != null && <span>read <b>{localRead}</b></span>}</div>
                  </div>
                </div>
              </div>
              <div className="tmm-arrow">↔</div>
              <div className="tmm-side ani">
                <div className="tmm-lbl">
                  AniList
                  {c && sel === 0 && !showSearch && typeof c.similarity === 'number' && <span className="tmm-auto">Auto-matched</span>}
                  {c && typeof c.similarity === 'number' && <><span className="tmm-sim">title {c.similarity}%</span><span className="tmm-dot" style={{ background: tierColor(c.tier) }} /></>}
                  {c && typeof c.coverSimilarity === 'number' && <span className="tmm-sim" title="perceptual cover match">cover {c.coverSimilarity}%</span>}
                </div>
                {!match ? <div className="tmm-hint">Searching AniList…</div> : !c ? <div className="tmm-hint">No match found — search or paste an ID below.</div> : (
                  <div className="tmm-row">
                    {c.cover && <img className="tmm-cover" src={c.cover} alt="" loading="lazy" />}
                    <div className="tmm-info">
                      <div className="tmm-ttl">{c.title}</div>
                      {c.romaji && <div className="tmm-alt">{c.romaji}{c.format ? ` · ${c.format}` : ''}{c.year ? ` · ${c.year}` : ''}</div>}
                      <div className="tmm-meta">{c.chapters != null && <span><b>{c.chapters}</b> ch</span>} {c.score != null && <span className="tmm-score">★ {c.score}%</span>} {c.status && <span>{c.status}</span>}</div>
                      {c.description && <div className="tmm-desc">{c.description}</div>}
                    </div>
                  </div>
                )}
              </div>
            </div>

            {cands.length > 1 && (
              <div className="tmm-cands">
                {cands.map((cc, i) => (
                  <button key={cc.mediaId} className={'tmm-cand' + (i === sel ? ' on' : '')} onClick={() => setSel(i)}>
                    <span className="tmm-cand-t">{cc.title}</span>
                    <span className="tmm-cand-m">{typeof cc.similarity === 'number' ? <><span className="tmm-dot" style={{ background: tierColor(cc.tier) }} />{cc.similarity}%</> : 'manual'} · {(cc.format || '').toUpperCase() === 'NOVEL' ? 'novel' : (cc.chapters != null ? `${cc.chapters}ch` : '?')}</span>
                  </button>
                ))}
              </div>
            )}

            <div className="tmm-fix">
              <button className="btn" onClick={() => setShowSearch((v) => !v)}>Not a match? Search</button>
            </div>
            {showSearch && (
              <div className="tmm-fixbox">
                <div className="tmm-fixrow">
                  <input value={q} onChange={(e) => setQ(e.target.value)} onKeyDown={(e) => e.key === 'Enter' && doSearch()} placeholder="Search AniList title…" />
                  <button className="btn" disabled={searching} onClick={doSearch}>{searching ? '…' : 'Search'}</button>
                </div>
                <div className="tmm-fixrow">
                  <input value={paste} onChange={(e) => setPaste(e.target.value)} placeholder="…or paste anilist.co link / ID" spellCheck={false} />
                  <button className="btn" onClick={usePasted}>Use</button>
                </div>
              </div>
            )}

            <div className="tmm-apply">
              {preview && (
                <div className="tmm-will">
                  On confirm: set <b>progress {preview.progress}</b>, status <b>{preview.status}</b>.
                  {preview.drift && <div className="tmm-warn">⚠ Your reads don’t map to the chapter list (URL drift) — progress won’t be pushed until that’s fixed.</div>}
                </div>
              )}
              {isNovel && <div className="tmm-warn">⚠ This is a NOVEL entry — likely the wrong record for a comic.</div>}
              <div className="tmm-acts">
                <button className="btn primary" disabled={!c || busy} onClick={confirm}>{busy ? 'Linking…' : linked ? 'Re-link & sync' : 'Confirm & link'}</button>
                {linked && <button className="btn" disabled={busy} onClick={unlink}>Unlink</button>}
                <button className="btn" onClick={onClose}>Cancel</button>
              </div>
            </div>
          </div>
        )}
      </div>
    </div>
  )
}
