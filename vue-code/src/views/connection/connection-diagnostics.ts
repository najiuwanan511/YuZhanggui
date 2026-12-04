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
  REFRESH_FAILED: '续期失败',
  RECONNECT_FAILED: '重连失败',
} as const

export function renewalCode(state?: string) {
  return state && Object.prototype.hasOwnProperty.call(renewalLabels, state) ? state as keyof typeof renewalLabels : 'UNKNOWN'
}

export function requiresVerification(status?: WebSocketStatus | null) {
  return status?.captchaRequired === true || status?.tokenRenewalState === 'VERIFICATION_REQUIRED'
}

function timestamp(value?: number) {
  if (typeof value !== 'number' || !Number.isFinite(value)) return null
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? null : date.toISOString()
}

export function connectionDiagnostic(status: WebSocketStatus, checkedAt: number, stale: boolean) {
  const code = renewalCode(status.tokenRenewalState)
  return {
    schemaVersion: 1,
    accountId: status.xianyuAccountId,
    checkedAt: timestamp(checkedAt),
    stale,
    messageConnection: status.connected ? 'CONNECTED' : 'DISCONNECTED',
    cookieStatus: [1, 2, 3].includes(status.cookieStatus ?? 0) ? status.cookieStatus : null,
    renewalState: code,
    renewalUpdatedAt: timestamp(status.tokenRenewalUpdatedAt),
    renewalNextRetryAt: timestamp(status.tokenRenewalNextRetryAt),
    verificationRequired: requiresVerification(status),
  }
}
