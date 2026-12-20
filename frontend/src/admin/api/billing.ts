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

export interface AdminUsage {
  id: number
  userEmail: string
  resourceType: string
  periodStart: string
  periodEnd: string
  usageCount: number
}

export interface BillingFilters {
  status?: string
  plan?: string
  fromDate?: string
  toDate?: string
}

export const getAdminSubscriptions = (page = 0, filters: BillingFilters = {}) => adminClient.get<AdminPage<AdminSubscription>>('/billing/subscriptions', { params: { page, ...filters } })
export const getAdminUsage = (page = 0, filters: BillingFilters = {}) => adminClient.get<AdminPage<AdminUsage>>('/billing/usage', { params: { page, ...filters } })
export const overrideAdminPlan = (userId: string, planId: number) => adminClient.post<AdminSubscription>(`/billing/subscriptions/${encodeURIComponent(userId)}/plan`, { planId })
export const resetAdminUsage = (userEmail: string) => adminClient.post(`/billing/usage/${encodeURIComponent(userEmail)}/reset`)
