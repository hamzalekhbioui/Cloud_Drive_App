import client from './client'

export type Plan = 'FREE' | 'PRO' | 'BUSINESS'
export type SubscriptionStatus =
  | 'ACTIVE'
  | 'PAST_DUE'
  | 'CANCELLED'
  | 'INCOMPLETE'
  | 'INCOMPLETE_EXPIRED'
  | 'TRIALING'
  | 'UNPAID'
  | 'PAUSED'

export interface Subscription {
  plan: Plan
  status: SubscriptionStatus
  storageLimitBytes: number
  storageUsedBytes: number
  usagePercent: number
  startDate: string
  endDate: string | null
  billingInterval: 'MONTH' | 'YEAR'
  currentPeriodStart: string | null
  currentPeriodEnd: string | null
  cancelAtPeriodEnd: boolean
}

export interface Usage {
  storageLimitBytes: number
  storageUsedBytes: number
  usagePercent: number
  aiQueriesUsed: number
  aiQueriesLimit: number
  periodStart: string
  periodEnd: string
}

export const getSubscription = () =>
  client.get<Subscription>('/subscriptions')

export const getUsage = () =>
  client.get<Usage>('/billing/usage')