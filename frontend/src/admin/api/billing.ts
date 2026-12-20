import adminClient from './adminClient'

export interface AdminPage<T> {
  content: T[]
  totalPages: number
  number: number
}

export interface AdminSubscription {
  id: number
  userEmail: string
  planId: number | null
  plan: string
  status: string
  usedBytes: number
  startDate: string | null
  currentPeriodEnd: string | null
  cancelAtPeriodEnd: boolean
}

export interface BillingFilters {
  status?: string
  plan?: string
  fromDate?: string
  toDate?: string
}

export const getAdminSubscriptions = (page = 0, filters: BillingFilters = {}) => adminClient.get<AdminPage<AdminSubscription>>('/billing/subscriptions', { params: { page, ...filters } })
export const overrideAdminPlan = (userId: string, planId: number) => adminClient.post<AdminSubscription>(`/billing/subscriptions/${encodeURIComponent(userId)}/plan`, { planId })
