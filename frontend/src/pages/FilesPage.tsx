import { useEffect, useRef, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { deleteBatch, deleteFile, getMyFiles, starFile, uploadFile } from '../api/files'
import type { FileItem } from '../api/files'
import Icon from '../components/Icon'
import FileTile from '../components/FileTile'
import FileRow from '../components/FileRow'
import FilePreviewModal from '../components/FilePreviewModal'
import ShareModal from '../components/ShareModal'
import { fileKind, typeLabel } from '../utils/files'

const TYPE_FILTERS = ['all', 'pdf', 'doc', 'sheet', 'deck', 'img', 'video', 'zip'] as const

export default function FilesPage() {
  const [files, setFiles] = useState<FileItem[]>([])
  const [loading, setLoading] = useState(true)
  const [uploading, setUploading] = useState(false)
  const [uploadProgress, setUploadProgress] = useState(0)
  const [view, setView] = useState<'grid' | 'list'>(() => (localStorage.getItem('view') as 'grid' | 'list') || 'grid')
  const [filter, setFilter] = useState<typeof TYPE_FILTERS[number]>('all')
  const [selected, setSelected] = useState<number[]>([])
  const [deleting, setDeleting] = useState(false)
  const [previewFile, setPreviewFile] = useState<FileItem | null>(null)
  const [shareFileId, setShareFileId] = useState<number | null>(null)
  const [error, setError] = useState('')
  const [page, setPage] = useState(0)
  const [hasMore, setHasMore] = useState(false)
  const inputRef = useRef<HTMLInputElement>(null)
  const [searchParams] = useSearchParams()
  const q = searchParams.get('q')?.toLowerCase() ?? ''

  useEffect(() => {
    void getMyFiles({ q: q || undefined }).then(({ data }) => {
      setFiles(data.content); setPage(0); setHasMore(!data.last)
    }).catch(() => setError('Failed to load files.')).finally(() => setLoading(false))
  }, [q])
  useEffect(() => { localStorage.setItem('view', view) }, [view])

  async function handleUpload(e: React.ChangeEvent<HTMLInputElement>) {
    const file = e.target.files?.[0]
    if (!file) return
    setUploading(true); setUploadProgress(0); setError('')
    try {
      const data = await uploadFile(file, (pct) => setUploadProgress(pct))
      setFiles((prev) => [data, ...prev])
    } catch (err: unknown) {
      const axiosErr = err as { response?: { status?: number; data?: { message?: string } }; message?: string }
      if (axiosErr.response?.status === 413) {
        setError('This file exceeds your plan’s maximum upload size.')
        return
      }
      const msg = axiosErr?.response?.data?.message ?? axiosErr?.message ?? 'Upload failed.'
      setError(msg)
    }
    finally { setUploading(false); setUploadProgress(0); if (inputRef.current) inputRef.current.value = '' }
  }

  async function handleDelete(ids: number[]) {
    if (deleting || !confirm(`Move ${ids.length} file${ids.length > 1 ? 's' : ''} to trash?`)) return
    setDeleting(true)
    setError('')
    try {
      const removed = await deleteBatch(ids, deleteFile)
      setFiles(prev => prev.filter(file => !removed.has(file.id)))
      setSelected(prev => prev.filter(id => !removed.has(id)))
      if (removed.size < ids.length) {
        setError(ids.length === 1 ? 'Could not move the file to trash.'
          : `Could not move ${ids.length - removed.size} of ${ids.length} files to trash.`)
      }
    } finally {
      setDeleting(false)
    }
  }

  async function handleStar(id: number) {
    try {
      const { data } = await starFile(id)
      setFiles((prev) => prev.map((f) => f.id === id ? data : f))
    } catch { setError('Failed to update star.') }
  }

  const toggleSelect = (id: number) =>
    setSelected((prev) => (prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]))

  const byType = filter === 'all' ? files : files.filter((f) => fileKind(f.type) === filter)
  const filtered = byType

  async function loadMore() {
    const next = page + 1
    try {
      const { data } = await getMyFiles({ page: next, q: q || undefined })
      setFiles((prev) => [...prev, ...data.content])
      setPage(next); setHasMore(!data.last)
    } catch { setError('Failed to load more files.') }
  }

  return (
    <div className="page-inner">
      <div className="page-header">
        <div>
          <div className="eyebrow">Workspace</div>
          <h1 className="title">{q ? `Results for "${q}"` : 'All files'}</h1>
        </div>
        <div style={{ display: 'flex', gap: 8 }}>
          <div className="view-toggle">
            <button className={view === 'grid' ? 'active' : ''} onClick={() => setView('grid')} aria-label="Grid view"><Icon name="grid" size={15} /></button>
            <button className={view === 'list' ? 'active' : ''} onClick={() => setView('list')} aria-label="List view"><Icon name="list" size={15} /></button>
          </div>
          <button type="button" className="btn btn-accent" onClick={() => inputRef.current?.click()} disabled={uploading}>
            <Icon name="upload" size={14} /> {uploading ? `Uploading${uploadProgress > 0 ? ` ${uploadProgress}%` : '…'}` : 'Upload'}
          </button>
          <input ref={inputRef} type="file" style={{ display: 'none' }} onChange={handleUpload} />
        </div>
      </div>

      {!q && (
        <div className="browser-toolbar">
          <div className="filters">
            {TYPE_FILTERS.map((t) => (
              <button
                key={t}
                className={`chip ${filter === t ? 'active' : ''}`}
                onClick={() => setFilter(t)}
              >
                {t === 'all' ? 'All types' : typeLabel(t as ReturnType<typeof fileKind>) + 's'}
              </button>
            ))}
          </div>
        </div>
      )}

      {error && <div role="alert" style={{ padding: 12, background: 'color-mix(in oklab, var(--danger) 10%, var(--surface))', color: 'var(--danger)', borderRadius: 10, marginBottom: 16, fontSize: 13 }}>{error}</div>}

      {selected.length > 0 && (
        <div className="batch-bar">
          <span className="count">{selected.length} selected</span>
          <span className="divider" />
          <button className="bbtn" disabled={deleting} onClick={() => handleDelete(selected)}><Icon name="trash" size={14} /> Delete</button>
          <button className="bbtn close" onClick={() => setSelected([])}><Icon name="close" size={14} /></button>
        </div>
      )}

      {loading ? (
        <div style={{ textAlign: 'center', padding: 40, color: 'var(--ink-3)' }}>Loading…</div>
      ) : filtered.length === 0 ? (
        <div style={{ textAlign: 'center', padding: 80, color: 'var(--ink-3)' }}>
          <div style={{ fontFamily: 'var(--serif)', fontSize: 32, marginBottom: 8 }}>
            {q ? 'No files match your search.' : 'Nothing here yet.'}
          </div>
          <div>{q ? 'Try a different search term.' : 'Upload your first file to get started.'}</div>
        </div>
      ) : view === 'grid' ? (
        <div className="file-grid">
          {filtered.map((f) => (
            <FileTile
              key={f.id}
              file={f}
              selected={selected.includes(f.id)}
              onSelect={toggleSelect}
              onOpen={setPreviewFile}
              onStar={handleStar}
              onShare={setShareFileId}
            />
          ))}
        </div>
      ) : (
        <div className="file-list">
          <div className="file-list-head">
            <div /><div>Name</div><div>Size</div><div>Modified</div><div>Starred</div><div />
          </div>
          {filtered.map((f) => (
            <FileRow
              key={f.id}
              file={f}
              selected={selected.includes(f.id)}
              onSelect={toggleSelect}
              onOpen={setPreviewFile}
              onStar={handleStar}
            />
          ))}
        </div>
      )}

      {hasMore && !loading && (
        <div style={{ display: 'flex', justifyContent: 'center', marginTop: 24 }}>
          <button className="btn" onClick={loadMore}>Load more</button>
        </div>
      )}

      {previewFile && (
        <FilePreviewModal
          file={previewFile}
          onClose={() => setPreviewFile(null)}
          onDelete={async () => { await handleDelete([previewFile.id]); setPreviewFile(null) }}
        />
      )}
      {shareFileId !== null && (
        <ShareModal
          fileId={shareFileId}
          fileName={files.find((f) => f.id === shareFileId)?.originalFileName ?? ''}
          onClose={() => setShareFileId(null)}
        />
      )}
    </div>
  )
}
