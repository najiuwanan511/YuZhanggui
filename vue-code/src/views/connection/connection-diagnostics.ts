import type { WebSocketStatus } from '../../api/websocket'

// A selection epoch also invalidates A's request after switching A → B → A.
export function createConnectionContext(readAccountId: () => number | null) {
  let epoch = 0
  let sequence = 0
  const capture = () => {
    const accountId = readAccountId()
    const selection = epoch
    return { accountId, current: () => selection === epoch && accountId === readAccountId() }
  }
  return {
    reset() { epoch++ },
    capture,
    request() {
      const context = capture()
      const requestId = ++sequence
      return { accountId: context.accountId, current: () => context.current() && requestId === sequence }
    },
  }
}

export const renewalLabels = {
  IDLE: '等待自动续期',
  REFRESH_PENDING: '准备续期',
  RETRY_WAIT: '等待重试',
  REFRESHING_COOKIE: '正在刷新 Cookie',
  REFRESHING_TOKEN: '正在刷新 Token',
  RECONNECTING: '正在重新连接',
  SUCCESS: '最近续期成功',
  VERIFICATION_REQUIRED: '待人工验证',
  REAUTH_REQUIRED: '待重新授权',
  REFRESH_FAILED: '续期失败',
  RECONNECT_FAILED: '重连失败',
} as const

export function renewalCode(state?: string) {
  return state && Object.prototype.hasOwnProperty.call(renewalLabels, state) ? state as keyof typeof renewalLabels : 'UNKNOWN'
}

export function requiresVerification(status?: WebSocketStatus | null) {
  return status?.captchaRequired === true || status?.tokenRenewalState === 'VERIFICATION_REQUIRED'
}

export const failureStages = {
  COOKIE_CHECK: 'Cookie 登录检查',
  COOKIE_RENEWAL: 'Cookie 续期',
  TOKEN_REFRESH: '消息 Token 获取',
  RECONNECT: '消息连接',
  ITEM_DETAIL: '商品详情同步',
  PLATFORM_API: '平台业务接口',
} as const

export const failureReasons = {
  COOKIE_MISSING: '未找到 Cookie',
  COOKIE_EXPIRED: 'Cookie 已过期或不可用',
  VERIFICATION_REQUIRED: '平台要求人工安全验证',
  NETWORK_TIMEOUT: '网络请求超时',
  NETWORK_FAILURE: '网络请求失败',
  PLATFORM_HTTP_ERROR: '平台 HTTP 请求失败',
  LOGIN_NOT_CONFIRMED: '平台未确认登录状态',
  TOKEN_UNAVAILABLE: '未取得消息 Token',
  RECONNECT_FAILED: '消息连接建立失败',
  UNKNOWN: '原因未分类',
} as const

function allowlisted<T extends Record<string, string>>(labels: T, value?: string) {
  return value && Object.prototype.hasOwnProperty.call(labels, value) ? value as keyof T : null
}

function accountKey(value: unknown): string | null {
  const key = typeof value === 'number' && Number.isSafeInteger(value) ? String(value) : value
  return typeof key === 'string' && /^[1-9]\d{0,18}$/.test(key) ? key : null
}

export function sameAccount(left: unknown, right: unknown) {
  const key = accountKey(left)
  return key !== null && key === accountKey(right)
}

function timestamp(value?: number | string) {
  const epoch = typeof value === 'string' && /^\d{1,16}$/.test(value) ? Number(value) : value
  if (typeof epoch !== 'number' || !Number.isFinite(epoch)) return null
  const date = new Date(epoch)
  return Number.isNaN(date.getTime()) ? null : date.toISOString()
}

export function lastConnectionFailure(status?: WebSocketStatus | null) {
  const stage = allowlisted(failureStages, status?.lastFailureStage)
  const reason = allowlisted(failureReasons, status?.lastFailureReason)
  const at = timestamp(status?.lastFailureAt)
  return stage && reason && at ? { stage, reason, at } : null
}

export const orderLookupLabels = {
  AVAILABLE: '可读取订单',
  CREDENTIAL_MISSING: '缺少登录凭证',
  TOKEN_EXPIRED: '订单接口令牌已过期',
  VERIFICATION_REQUIRED: '平台要求人工验证',
  CREDENTIAL_CHANGED: '凭证刚更新，等待重新读取',
  NETWORK_TIMEOUT: '订单接口请求超时',
  NETWORK_FAILURE: '订单接口网络异常',
  HTTP_ERROR: '订单接口 HTTP 请求失败',
  PLATFORM_ERROR: '平台未返回可用订单详情',
  INCOMPLETE_RESPONSE: '订单详情返回不完整',
  ORDER_MISMATCH: '返回的订单编号不一致',
  ITEM_MISMATCH: '订单商品与原任务不一致',
  BUYER_MISSING: '缺少可核对的买家身份',
  BUYER_MISMATCH: '订单买家与原任务不一致',
  UNKNOWN: '订单详情暂时无法核验',
} as const

export function lastOrderLookup(status?: WebSocketStatus | null) {
  const outcome = allowlisted(orderLookupLabels, status?.orderLookupOutcome)
  const checkedAt = timestamp(status?.orderLookupCheckedAt)
  return outcome && checkedAt ? { outcome, checkedAt } : null
}

export function connectionDiagnostic(status: WebSocketStatus, checkedAt: number, stale: boolean) {
  const code = renewalCode(status.tokenRenewalState)
  return {
    schemaVersion: 3,
    accountId: accountKey(status.xianyuAccountId),
    checkedAt: timestamp(checkedAt),
    stale,
    messageConnection: status.connected ? 'CONNECTED' : 'DISCONNECTED',
    cookieStatus: [1, 2, 3].includes(status.cookieStatus ?? 0) ? status.cookieStatus : null,
    renewalState: code,
    renewalUpdatedAt: timestamp(status.tokenRenewalUpdatedAt),
    renewalNextRetryAt: timestamp(status.tokenRenewalNextRetryAt),
    verificationRequired: requiresVerification(status),
    lastFailure: lastConnectionFailure(status),
    lastOrderLookup: lastOrderLookup(status),
  }
}
