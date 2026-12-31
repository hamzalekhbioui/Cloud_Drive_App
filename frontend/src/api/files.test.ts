import axios, { AxiosError, CanceledError } from 'axios'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { uploadFile } from './files'

const client = vi.hoisted(() => ({ post: vi.fn(), delete: vi.fn() }))
vi.mock('./client', () => ({ default: client }))

const file = new File(['hello'], 'hello.txt', { type: 'text/plain' })
const target = { uploadId: 42, writeUrl: 'https://storage.example/file?sig=secret' }
const active = { id: 42, status: 'ACTIVE' }
const begin = '/files/upload/begin'
const commit = '/files/upload/42/commit'
const networkError = new AxiosError('Network Error', 'ERR_NETWORK', undefined, {})
const httpError = (status: number) => ({ isAxiosError: true, response: { status } })
const postPaths = () => client.post.mock.calls.map(([url]) => url)

describe('uploadFile', () => {
  beforeEach(() => {
    client.post.mockReset()
    client.delete.mockReset()
    vi.spyOn(axios, 'put').mockResolvedValue({ status: 201 })
  })

  afterEach(() => vi.restoreAllMocks())

  it('commits once after a successful direct transfer', async () => {
    client.post.mockResolvedValueOnce({ data: target }).mockResolvedValueOnce({ data: active })
    await expect(uploadFile(file)).resolves.toBe(active)
    expect(postPaths()).toEqual([begin, commit])
    expect(axios.put).toHaveBeenCalledTimes(1)
    expect(client.delete).not.toHaveBeenCalled()
  })

  it.each([networkError, httpError(413)])('never starts a second upload when begin fails (%#)', async error => {
    client.post.mockRejectedValueOnce(error)
    await expect(uploadFile(file)).rejects.toBe(error)
    expect(postPaths()).toEqual([begin])
    expect(axios.put).not.toHaveBeenCalled()
    expect(client.delete).not.toHaveBeenCalled()
  })

  it.each([networkError, httpError(403)])('waits for cancellation before multipart fallback (%#)', async error => {
    const replacement = { ...active, id: 43 }
    client.post.mockResolvedValueOnce({ data: target }).mockResolvedValueOnce({ data: replacement })
    vi.mocked(axios.put).mockRejectedValueOnce(error)
    let confirm!: (response: { status: number }) => void
    client.delete.mockReturnValueOnce(new Promise(resolve => { confirm = resolve }))
    const progress = vi.fn()
    const result = uploadFile(file, progress, 7)

    await vi.waitFor(() => expect(client.delete).toHaveBeenCalledWith('/files/upload/42'))
    expect(postPaths()).toEqual([begin])
    confirm({ status: 204 })
    await expect(result).resolves.toBe(replacement)
    expect(postPaths()).toEqual([begin, '/files/upload'])
    const [, form, config] = client.post.mock.calls[1]
    expect(form.get('file')).toBe(file)
    expect(form.get('teamId')).toBe('7')
    config.onUploadProgress({ loaded: 2, total: 5 })
    expect(progress).toHaveBeenCalledWith(40)
  })

  it('never retries a multipart upload with an unknown outcome', async () => {
    client.post.mockResolvedValueOnce({ data: target }).mockRejectedValueOnce(networkError)
    vi.mocked(axios.put).mockRejectedValueOnce(networkError)
    client.delete.mockResolvedValueOnce({ status: 204 })
    await expect(uploadFile(file)).rejects.toBe(networkError)
    expect(postPaths()).toEqual([begin, '/files/upload'])
    expect(client.delete).toHaveBeenCalledTimes(1)
  })

  it.each([networkError, httpError(409)])('stops if the reservation cannot be released (%#)', async error => {
    client.post.mockResolvedValueOnce({ data: target })
    vi.mocked(axios.put).mockRejectedValueOnce(networkError)
    client.delete.mockRejectedValueOnce(error)
    await expect(uploadFile(file)).rejects.toBe(error)
    expect(postPaths()).toEqual([begin])
  })

  it('does not treat accepted cancellation as completed', async () => {
    client.post.mockResolvedValueOnce({ data: target })
    vi.mocked(axios.put).mockRejectedValueOnce(networkError)
    client.delete.mockResolvedValueOnce({ status: 202 })
    await expect(uploadFile(file)).rejects.toBe(networkError)
    expect(postPaths()).toEqual([begin])
  })

  it('releases the reservation without restarting a cancelled transfer', async () => {
    const cancelled = new CanceledError('cancelled')
    client.post.mockResolvedValueOnce({ data: target })
    vi.mocked(axios.put).mockRejectedValueOnce(cancelled)
    client.delete.mockResolvedValueOnce({ status: 204 })
    await expect(uploadFile(file)).rejects.toBe(cancelled)
    expect(client.delete).toHaveBeenCalledWith('/files/upload/42')
    expect(postPaths()).toEqual([begin])
  })

  it.each([networkError, httpError(504)])('recovers a lost commit response using the original ID (%#)', async error => {
    client.post.mockResolvedValueOnce({ data: target })
      .mockRejectedValueOnce(error)
      .mockResolvedValueOnce({ data: active })
    await expect(uploadFile(file)).resolves.toBe(active)
    expect(postPaths()).toEqual([begin, commit, commit])
    expect(axios.put).toHaveBeenCalledExactlyOnceWith(target.writeUrl, file, expect.any(Object))
    expect(client.delete).not.toHaveBeenCalled()
  })

  it('stops after one retry if both commit responses are lost', async () => {
    client.post.mockResolvedValueOnce({ data: target }).mockRejectedValue(networkError)
    await expect(uploadFile(file)).rejects.toThrow('Refresh your files before retrying')
    expect(postPaths()).toEqual([begin, commit, commit])
    expect(axios.put).toHaveBeenCalledTimes(1)
    expect(client.delete).not.toHaveBeenCalled()
  })

  it('preserves a definitive commit rejection without retry or fallback', async () => {
    const rejected = httpError(415)
    client.post.mockResolvedValueOnce({ data: target }).mockRejectedValueOnce(rejected)
    await expect(uploadFile(file)).rejects.toBe(rejected)
    expect(postPaths()).toEqual([begin, commit])
    expect(client.delete).not.toHaveBeenCalled()
  })
})
