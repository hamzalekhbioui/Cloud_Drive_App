import client from './client'
import axios from 'axios'

export interface FileItem {
  id: number
  originalFileName: string
  url: string
  size: number
  type: string
  createdAt: string
  starred: boolean
  deletedAt: string | null
  status: 'ACTIVE' | 'PENDING'
  userId: string
  folderId?: number | null
}

export interface UploadTarget {
  uploadId: number
  writeUrl: string
  blobKey: string
  ttlSec: number
}

export interface PageResponse<T> {
  content: T[]
  number: number
  size: number
  totalElements: number
  totalPages: number
  first: boolean
  last: boolean
}

export interface FilePageOptions {
  page?: number
  size?: number
  q?: string
  sort?: string
}

const pageParams = (options: FilePageOptions = {}) => ({ size: 50, ...options })

export const getMyFiles = (options?: FilePageOptions) =>
  client.get<PageResponse<FileItem>>('/files/me', { params: pageParams(options) })
export const getStarredFiles = (options?: FilePageOptions) =>
  client.get<PageResponse<FileItem>>('/files/starred', { params: pageParams(options) })
export const getTrashFiles = (options?: FilePageOptions) =>
  client.get<PageResponse<FileItem>>('/files/trash', { params: pageParams(options) })
export const getTeamFiles = (teamId: number, options?: FilePageOptions) =>
  client.get<PageResponse<FileItem>>(`/files/team/${teamId}`, { params: pageParams(options) })
export const renameFile = (fileId: number, name: string) =>
  client.patch<FileItem>(`/files/${fileId}/name`, { name })
export const moveFile = (fileId: number, folderId: number | null) =>
  client.patch<FileItem>(`/files/${fileId}/folder`, null, { params: { folderId } })

export const deleteFile = (fileId: number) => client.delete(`/files/${fileId}`)
export const restoreFile = (fileId: number) => client.post(`/files/${fileId}/restore`)
export const permanentlyDeleteFile = (fileId: number) => client.delete(`/files/${fileId}/permanent`)

/** Wait for the whole batch so a late success is never retried as a failure. */
export async function deleteBatch(ids: number[], remove: (id: number) => Promise<unknown>) {
  const results = await Promise.allSettled(ids.map(id => remove(id)))
  return new Set(ids.filter((_, index) => results[index].status === 'fulfilled'))
}

export const starFile = (fileId: number) => client.patch<FileItem>(`/files/${fileId}/star`)

// ── two-phase direct-to-Azure upload ──────────────────────────────────────

/** Phase 1: ask the backend to mint a short-lived write SAS URL. */
const requestUploadTarget = (file: File, teamId?: number) =>
  client.post<UploadTarget>('/files/upload/begin', {
    size: file.size,
    rawFileName: file.name,
    teamId
  })

/** Legacy upload via backend proxy (multipart). */
export const uploadMultipart = async (
  file: File,
  onProgress?: (pct: number) => void,
  teamId?: number
): Promise<FileItem> => {
  const formData = new FormData()
  formData.append('file', file)
  if (teamId) formData.append('teamId', teamId.toString())
  const { data } = await client.post<FileItem>('/files/upload', formData, {
    onUploadProgress: (e) => {
      if (onProgress && e.total) onProgress(Math.round((e.loaded * 100) / e.total))
    },
  })
  return data
}

/** A lost response may mean the file is already active. Retry only the same commit. */
const commitUpload = async (uploadId: number): Promise<FileItem> => {
  const url = `/files/upload/${uploadId}/commit`
  for (let attempt = 0; ; attempt++) {
    try {
      const { data } = await client.post<FileItem>(url)
      return data
    } catch (error) {
      if (!axios.isAxiosError(error) || axios.isCancel(error)) throw error
      const uncertain = error.response
        ? [408, 502, 503, 504].includes(error.response.status)
        : !!error.request
      if (!uncertain) throw error
      if (attempt > 0) {
        throw new Error('Could not confirm the upload. Refresh your files before retrying.', { cause: error })
      }
    }
  }
}

export const uploadFile = async (
  file: File,
  onProgress?: (pct: number) => void,
  teamId?: number
): Promise<FileItem> => {
  // A lost begin response may leave a reservation whose ID we don't know.
  const { data: target } = await requestUploadTarget(file, teamId)
  try {
    await axios.put(target.writeUrl, file, {
      headers: {
        'x-ms-blob-type': 'BlockBlob',
        'Content-Type': file.type,
        'x-ms-blob-content-disposition': 'inline',
      },
      onUploadProgress: (e) => {
        if (onProgress && e.total) onProgress(Math.round((e.loaded * 100) / e.total))
      },
    })
  } catch (error) {
    // Multipart reserves quota again, so wait for confirmed release of this reservation.
    const cancellation = await client.delete<void>(`/files/upload/${target.uploadId}`)
    if (cancellation.status !== 204 || axios.isCancel(error) || !axios.isAxiosError(error)) throw error
    return uploadMultipart(file, onProgress, teamId)
  }
  return commitUpload(target.uploadId)
}
