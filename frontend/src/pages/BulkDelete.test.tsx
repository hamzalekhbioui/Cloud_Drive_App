import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router-dom'
import FilesPage from './FilesPage'
import TrashPage from './TrashPage'

const client = vi.hoisted(() => ({ get: vi.fn(), delete: vi.fn() }))
vi.mock('../api/client', () => ({ default: client }))

function page(ids: number[], last = true) {
  const content = ids.map(id => ({
    id, originalFileName: `file-${id}.txt`, type: 'text/plain', size: 12, createdAt: '2026-01-01',
  }))
  return { data: { content, last } }
}

describe('bulk deletion', () => {
  beforeEach(() => {
    vi.resetAllMocks()
    vi.spyOn(window, 'confirm').mockReturnValue(true)
    localStorage.setItem('view', 'grid')
  })

  afterEach(() => {
    vi.restoreAllMocks()
    localStorage.removeItem('view')
  })

  it('waits for late successes and retries only failed selections', async () => {
    const user = userEvent.setup()
    client.get.mockResolvedValue(page([1, 2, 3]))
    let finish!: () => void
    client.delete.mockRejectedValueOnce(new Error('Forbidden'))
      .mockReturnValueOnce(new Promise<void>(resolve => { finish = resolve }))
      .mockResolvedValue({ status: 204 })
    render(<MemoryRouter><FilesPage /></MemoryRouter>)
    const [first, second] = await screen.findAllByRole('button', { name: 'Select' })
    await user.click(first)
    await user.click(second)
    const remove = screen.getByRole('button', { name: 'Delete' })
    await user.click(remove)
    expect(remove).toBeDisabled()
    finish()

    expect(await screen.findByRole('alert')).toHaveTextContent('1 of 2')
    expect(screen.getByText('1 selected')).toBeInTheDocument()
    expect(screen.getByText('file-1.txt')).toBeInTheDocument()
    expect(screen.queryByText('file-2.txt')).not.toBeInTheDocument()
    expect(screen.getByText('file-3.txt')).toBeInTheDocument()
    await user.click(remove)
    await waitFor(() => expect(screen.queryByText('file-1.txt')).not.toBeInTheDocument())
    expect(client.delete.mock.calls).toEqual([['/files/1'], ['/files/2'], ['/files/1']])
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('stops emptying trash after a partial failure on a later page', async () => {
    const user = userEvent.setup()
    client.get.mockResolvedValueOnce(page([1], false)).mockResolvedValueOnce(page([2, 3]))
    client.delete.mockResolvedValueOnce({ status: 204 })
      .mockResolvedValueOnce({ status: 204 })
      .mockRejectedValueOnce(new Error('Unavailable'))
      .mockResolvedValue({ status: 204 })
    render(<TrashPage />)
    await user.click(await screen.findByRole('button', { name: 'Empty trash' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('1 of 3')
    expect(screen.queryByText('file-1.txt')).not.toBeInTheDocument()
    expect(screen.queryByText('file-2.txt')).not.toBeInTheDocument()
    expect(screen.getByText('file-3.txt')).toBeInTheDocument()
    expect(client.get).toHaveBeenLastCalledWith('/files/trash', { params: { page: 0, size: 50 } })
    expect(client.delete).toHaveBeenCalledTimes(3)

    await user.click(screen.getByRole('button', { name: 'Empty trash' }))
    expect(await screen.findByText('Trash is empty.')).toBeInTheDocument()
    expect(client.delete).toHaveBeenCalledTimes(4)
    expect(client.delete).toHaveBeenLastCalledWith('/files/3/permanent')
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('refreshes shifted pages after a partial failure without deleting more files', async () => {
    const user = userEvent.setup()
    client.get.mockResolvedValueOnce(page([1, 2], false))
      .mockResolvedValueOnce(page([2, 3], false))
      .mockResolvedValueOnce(page([4]))
    client.delete.mockResolvedValueOnce({ status: 204 }).mockRejectedValueOnce(new Error('Unavailable'))
    render(<TrashPage />)
    await user.click(await screen.findByRole('button', { name: 'Empty trash' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('1 of 2')
    expect(await screen.findByText('file-3.txt')).toBeInTheDocument()
    expect(screen.getByText('file-2.txt')).toBeInTheDocument()
    expect(screen.queryByText('file-1.txt')).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Load more' }))
    expect(await screen.findByText('file-4.txt')).toBeInTheDocument()
    expect(client.get).toHaveBeenLastCalledWith('/files/trash', { params: { page: 1, size: 50 } })
    expect(client.delete.mock.calls).toEqual([['/files/1/permanent'], ['/files/2/permanent']])
  })

  it('does not claim trash is empty if the next batch could not be fetched', async () => {
    const user = userEvent.setup()
    client.get.mockResolvedValueOnce(page([1], false))
      .mockRejectedValueOnce(new Error('Offline'))
      .mockResolvedValueOnce(page([2]))
    client.delete.mockResolvedValue({ status: 204 })
    render(<TrashPage />)
    await user.click(await screen.findByRole('button', { name: 'Empty trash' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('Reload trash')
    expect(screen.queryByText('Trash is empty.')).not.toBeInTheDocument()
    expect(screen.queryByText('file-1.txt')).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Reload trash' }))
    expect(await screen.findByText('file-2.txt')).toBeInTheDocument()
    expect(client.get).toHaveBeenLastCalledWith('/files/trash', { params: { page: 0, size: 50 } })
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(client.delete).toHaveBeenCalledTimes(1)
  })

  it('keeps trash intact when the user declines confirmation', async () => {
    const user = userEvent.setup()
    vi.mocked(window.confirm).mockReturnValue(false)
    client.get.mockResolvedValue(page([1, 2]))
    render(<TrashPage />)
    await user.click(await screen.findByRole('button', { name: 'Empty trash' }))
    expect(client.delete).not.toHaveBeenCalled()
    expect(screen.getByText('file-1.txt')).toBeInTheDocument()
    expect(screen.getByText('file-2.txt')).toBeInTheDocument()
  })
})
