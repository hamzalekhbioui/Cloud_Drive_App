import { beforeEach, describe, expect, it, vi } from 'vitest'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import ShareModal from './ShareModal'

const client = vi.hoisted(() => ({ get: vi.fn(), delete: vi.fn() }))
vi.mock('../api/client', () => ({ default: client }))

describe('ShareModal revocation', () => {
  beforeEach(() => {
    vi.resetAllMocks()
    client.get.mockResolvedValue({
      data: [
        { id: 12, sharedWithEmail: 'newer@example.com', permission: 'VIEW' },
        { id: 11, sharedWithEmail: 'older@example.com', permission: 'VIEW' },
        { id: 10, sharedWithEmail: null, token: 'public-link', permission: 'VIEW' },
      ],
    })
  })

  it('removes only the selected recipient and keeps the public link', async () => {
    const user = userEvent.setup()
    client.delete.mockResolvedValue({ status: 204 })
    render(<ShareModal fileId={42} fileName="photo.png" onClose={vi.fn()} />)

    await user.click((await screen.findAllByTitle('Revoke'))[1])

    expect(client.delete).toHaveBeenCalledExactlyOnceWith('/shares/11')
    await waitFor(() => expect(screen.queryByText('older@example.com')).not.toBeInTheDocument())
    expect(screen.getByText('newer@example.com')).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Public link' }))
    expect(screen.getByText(/public-link/)).toBeInTheDocument()
  })

  it('keeps all shares on failure and retries only the requested public link', async () => {
    const user = userEvent.setup()
    client.delete.mockRejectedValueOnce(new Error('Network error')).mockResolvedValue({ status: 204 })
    render(<ShareModal fileId={42} fileName="photo.png" onClose={vi.fn()} />)
    await user.click(screen.getByRole('button', { name: 'Public link' }))
    await user.click(await screen.findByTitle('Revoke'))

    expect(await screen.findByText('Failed to revoke share.')).toBeInTheDocument()
    expect(client.delete).toHaveBeenCalledExactlyOnceWith('/shares/10')
    expect(screen.getByText(/public-link/)).toBeInTheDocument()

    await user.click(screen.getByTitle('Revoke'))
    expect(client.delete).toHaveBeenNthCalledWith(2, '/shares/10')
    expect(screen.queryByText(/public-link/)).not.toBeInTheDocument()
    expect(screen.queryByText('Failed to revoke share.')).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Share with user' }))
    expect(screen.getByText('older@example.com')).toBeInTheDocument()
    expect(screen.getByText('newer@example.com')).toBeInTheDocument()
  })
})
