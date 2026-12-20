import { beforeEach, describe, expect, it, vi } from 'vitest'
import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router-dom'
import SettingsPage from './SettingsPage'
import { AuthProvider } from '../context/AuthContext'
import { ThemeProvider } from '../context/ThemeContext'

vi.mock('../api/settings', () => ({
  getSettings: vi.fn(),
  updatePreferences: vi.fn(),
  updateProfile: vi.fn(),
  updatePassword: vi.fn(),
  regenerateApiToken: vi.fn(),
}))
vi.mock('../api/subscriptions', () => ({
  getSubscription: vi.fn(),
  getUsage: vi.fn(),
}))

import * as settingsApi from '../api/settings'
import * as subscriptionsApi from '../api/subscriptions'

describe('Settings usage', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(settingsApi.getSettings).mockResolvedValue({
      data: {
        name: 'Alice', email: 'alice@example.com', darkMode: false, density: 'comfortable',
        emailNotifications: true, pushNotifications: true, language: 'en',
        autoOrganize: false, showFileExtensions: true, defaultView: 'grid',
        apiToken: null,
      },
    } as never)
    vi.mocked(subscriptionsApi.getSubscription).mockResolvedValue({
      data: {
        plan: 'PRO', status: 'ACTIVE', storageLimitBytes: 50_000, storageUsedBytes: 10_000,
        usagePercent: 20, startDate: '2026-01-01T00:00:00', endDate: null,
        billingInterval: 'MONTH', currentPeriodStart: '2026-09-01T00:00:00',
        currentPeriodEnd: '2026-10-01T00:00:00', cancelAtPeriodEnd: true,
      },
    } as never)
    vi.mocked(subscriptionsApi.getUsage).mockResolvedValue({
      data: {
        storageLimitBytes: 50_000, storageUsedBytes: 10_000, usagePercent: 20,
        aiQueriesUsed: 4, aiQueriesLimit: 200, periodStart: '2026-09-01', periodEnd: '2026-09-30',
      },
    } as never)
  })

  it('shows the plan and its usage without any payment controls', async () => {
    render(
      <MemoryRouter>
        <AuthProvider>
          <ThemeProvider><SettingsPage /></ThemeProvider>
        </AuthProvider>
      </MemoryRouter>,
    )
    expect(await screen.findByRole('button', { name: 'Usage & limits' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Billing' })).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Usage & limits' }))

    expect(await screen.findByText('PRO')).toBeInTheDocument()
    expect(screen.getByText(/10 KB of 49 KB used/i)).toBeInTheDocument()
    expect(screen.getByText('4 of 200 used')).toBeInTheDocument()
    expect(screen.queryByText(/cancel|renew|payment/i)).not.toBeInTheDocument()
  })
})
