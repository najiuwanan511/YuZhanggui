<script setup lang="ts">
import { ref, watch, computed, onBeforeUnmount } from 'vue'
import { showConfirm } from '@/utils/confirm'
import { toast } from '@/utils/toast'
import { getConnectionStatus, startConnection, stopConnection, refreshToken } from '@/api/websocket'
import type { WebSocketStatus } from '@/api/websocket'
import { connectionDiagnostic, createConnectionContext, failureReasons, failureStages, lastConnectionFailure, lastOrderLookup, orderLookupLabels, renewalCode, renewalLabels, requiresVerification, sameAccount } from '../connection-diagnostics'
import { updateAccount } from '@/api/account'
import { showSuccess, showError, showInfo } from '@/utils'
import CredentialModal from './CredentialModal.vue'
import ManualUpdateCookieModal from './ManualUpdateCookieModal.vue'
import QRUpdateDialog from './QRUpdateDialog.vue'

import IconKey from '@/components/icons/IconKey.vue'
import IconPlay from '@/components/icons/IconPlay.vue'
import IconStop from '@/components/icons/IconStop.vue'
import IconRefresh from '@/components/icons/IconRefresh.vue'
import IconCheck from '@/components/icons/IconCheck.vue'
import IconAlert from '@/components/icons/IconAlert.vue'
import IconLink from '@/components/icons/IconLink.vue'

interface Props {
  accountId: number | null
  accountName?: string
  accountUnb?: string
  autoConnectOnStartup?: number
}

const props = defineProps<Props>()

interface Emits {
  (e: 'statusChange', accountId: number, connected: boolean): void
}

const emit = defineEmits<Emits>()

const getErrorMessage = (error: unknown) => error instanceof Error ? error.message : String(error || '未知错误')

const connectionStatus = ref<WebSocketStatus | null>(null)
const checkedAt = ref(0)
const statusFailed = ref(false)
const requestPending = ref(false)
const foregroundLoading = ref(false)
const actionPending = ref(false)
const statusLoading = computed(() => foregroundLoading.value || actionPending.value)
const context = createConnectionContext(() => props.accountId)
let statusInterval: number | null = null

const showManualUpdateCookieDialog = ref(false)
const showQRUpdateDialog = ref(false)
const showCredentialDialog = ref(false)
const repairingConnection = ref(false)
const autoConnectOnStartup = ref(props.autoConnectOnStartup !== 0)

watch(() => props.autoConnectOnStartup, (value) => {
  autoConnectOnStartup.value = value !== 0
})

const handleAutoConnectChange = async () => {
  const { accountId, current } = context.capture()
  if (!accountId || actionPending.value) return
  const enabled = autoConnectOnStartup.value
  actionPending.value = true
  try {
    const response = await updateAccount({
      id: accountId,
      autoConnectOnStartup: enabled ? 1 : 0
    })
    if (response.code !== 0 && response.code !== 200) {
      throw new Error(response.msg || '保存失败')
    }
    if (!current()) return
    showSuccess(enabled
      ? '已开启：服务器重启后会自动恢复该账号连接'
      : '已关闭：服务器重启后不会自动连接该账号')
  } catch (error: unknown) {
    if (!current()) return
    autoConnectOnStartup.value = !enabled
    showError(`保存开机连接设置失败：${getErrorMessage(error)}`)
  } finally {
    if (current()) actionPending.value = false
  }
}

const loadConnectionStatus = async (silent = false) => {
  const { accountId, current } = context.request()
  if (!accountId) return
  requestPending.value = true
  foregroundLoading.value = !silent
  try {
    const response = await getConnectionStatus(accountId)
    if (!current()) return
    if (response.code === 0 || response.code === 200) {
      const status = response.data
      if (!status || !sameAccount(status.xianyuAccountId, accountId)) throw new Error('连接状态账号不匹配')
      connectionStatus.value = status
      checkedAt.value = Date.now()
      statusFailed.value = false
      emit('statusChange', accountId, status.connected === true)
      return status
    } else {
      throw new Error(response.msg || '获取连接状态失败')
    }
  } catch {
    if (current()) statusFailed.value = true
  } finally {
    if (current()) {
      requestPending.value = false
      foregroundLoading.value = false
    }
  }
}

const handleStartConnection = async () => {
  const { accountId, current } = context.capture()
  if (!accountId || actionPending.value) return
  actionPending.value = true
  try {
    const response = await startConnection(accountId)
    if (!current()) return
    if (response.code === 0 || response.code === 200) {
      const status = await loadConnectionStatus()
      if (current()) toast.info(status?.connected ? '消息连接已建立' : '已发起连接，尚未确认在线')
    } else if (response.code === 1001 && response.data?.needCaptcha) {
      await loadConnectionStatus(true)
      if (!current()) return
      showCredentialDialog.value = true
      showInfo(response.data?.message || '闲鱼要求网页安全验证，自动刷新与重连已暂停。请在凭证页点击“继续验证并修复”。')
    } else {
      throw new Error(response.msg || '启动连接失败')
    }
  } catch (error: unknown) {
    if (current() && error !== 'cancel' && error !== 'close') {
      showError('启动连接失败: ' + getErrorMessage(error))
    }
  } finally {
    if (current()) actionPending.value = false
  }
}

const handleStopConnection = async () => {
  const { accountId, current } = context.capture()
  if (!accountId || actionPending.value) return
  try {
    await showConfirm(
      '断开连接后将无法接收消息和执行自动化流程，确定要断开连接吗？',
      '确认断开连接'
    )
  } catch { return }

  if (!current() || actionPending.value) return
  actionPending.value = true
  try {
    const response = await stopConnection(accountId)
    if (!current()) return
    if (response.code === 0 || response.code === 200) {
      showSuccess('连接已断开')
      await loadConnectionStatus()
    } else {
      throw new Error(response.msg || '断开连接失败')
    }
  } catch (error: unknown) {
    if (current()) showError('断开连接失败: ' + getErrorMessage(error))
  } finally {
    if (current()) actionPending.value = false
  }
}

let verificationWindow: Window | null = null
let verificationWindowTimer: number | null = null
let verificationOpenedAt = 0

const verificationRequired = computed(() => requiresVerification(connectionStatus.value))

const clearVerificationReturnWatch = () => {
  window.removeEventListener('focus', handleVerificationWindowFocus)
  if (verificationWindowTimer) {
    clearInterval(verificationWindowTimer)
    verificationWindowTimer = null
  }
  verificationWindow = null
  verificationOpenedAt = 0
}

const beginQRUpdateAfterVerification = () => {
  clearVerificationReturnWatch()
  showCredentialDialog.value = false
  showQRUpdateDialog.value = true
  showInfo('平台验证已完成后，请使用同一个闲鱼账号扫码更新；成功后系统会自动恢复连接')
}

const handleVerificationWindowFocus = () => {
  if (!verificationOpenedAt || Date.now() - verificationOpenedAt < 1200) return
  beginQRUpdateAfterVerification()
}

const getVerificationUrl = () => {
  const captchaUrl = connectionStatus.value?.captchaUrl?.trim()
  if (!captchaUrl) return 'https://www.goofish.com/im'

  try {
    const url = new URL(captchaUrl)
    const host = url.hostname.toLowerCase()
    const trustedHost = host === 'goofish.com' || host.endsWith('.goofish.com')
      || host === 'taobao.com' || host.endsWith('.taobao.com')
      || host === 'alibaba.com' || host.endsWith('.alibaba.com')
    return url.protocol === 'https:' && trustedHost ? url.toString() : 'https://www.goofish.com/im'
  } catch {
    return 'https://www.goofish.com/im'
  }
}

const handleOpenSecurityVerification = () => {
  clearVerificationReturnWatch()
  const opened = window.open(getVerificationUrl(), '_blank')
  if (!opened) {
    showError('浏览器拦截了新窗口，请允许本站打开闲鱼页面')
    return false
  }
  verificationWindow = opened
  verificationOpenedAt = Date.now()
  try { opened.opener = null } catch { /* browser isolation */ }
  window.addEventListener('focus', handleVerificationWindowFocus)
  verificationWindowTimer = window.setInterval(() => {
    try {
      if (verificationWindow?.closed) beginQRUpdateAfterVerification()
    } catch { /* cross-origin window state may be unavailable temporarily */ }
  }, 800)
  showInfo(`请确认浏览器登录的是“${props.accountName || props.accountUnb || '当前账号'}”；完成验证后返回本页，系统会自动弹出扫码更新`)
  return true
}

const openQRRecovery = (message: string) => {
  showCredentialDialog.value = false
  showQRUpdateDialog.value = true
  showInfo(message)
}

const handleRepairConnection = async () => {
  const { accountId, current } = context.capture()
  if (!accountId || actionPending.value) return
  if (verificationRequired.value && !statusFailed.value) {
    handleOpenSecurityVerification()
    return
  }
  repairingConnection.value = true
  actionPending.value = true
  try {
    const initial = await loadConnectionStatus(true)
    if (!current()) return
    if (!initial) {
      showError('未取得当前账号的连接状态，请刷新后重试')
      return
    }
    if (requiresVerification(initial)) {
      showInfo('已检测到平台安全验证，请点击“继续验证并修复”打开闲鱼IM')
      return
    }

    const refreshed = await refreshToken(accountId)
    if (!current()) return
    if ((refreshed.code !== 0 && refreshed.code !== 200) || !refreshed.data?.wsTokenRefreshed) {
      throw new Error(refreshed.msg || refreshed.data?.message || 'Token自动刷新未完成')
    }

    if (initial.connected) {
      const stopped = await stopConnection(accountId)
      if (!current()) return
      if (stopped.code !== 0 && stopped.code !== 200) {
        throw new Error(stopped.msg || '旧连接停止失败')
      }
    }

    const started = await startConnection(accountId)
    if (!current()) return
    if (started.code === 1001 && started.data?.needCaptcha) {
      await loadConnectionStatus(true)
      if (!current()) return
      showInfo(started.data?.message || '平台要求安全验证，请点击“继续验证并修复”')
      return
    }
    if (started.code !== 0 && started.code !== 200) {
      throw new Error(started.msg || '重新连接失败')
    }

    const updated = await loadConnectionStatus(true)
    if (!current()) return
    if (updated?.connected && !requiresVerification(updated)) {
      showSuccess('消息连接已恢复')
    } else if (requiresVerification(updated)) {
      showInfo('平台要求安全验证，请点击“继续验证并修复”')
    } else {
      showInfo('已发起重新连接，尚未确认在线，请查看消息连接状态')
    }
  } catch (error: unknown) {
    if (!current()) return
    await loadConnectionStatus(true)
    if (!current()) return
    if (verificationRequired.value) {
      showCredentialDialog.value = true
      showInfo('平台要求安全验证，请点击“继续验证并修复”')
    } else {
      openQRRecovery(`自动修复未完成：${getErrorMessage(error)}。请扫码一次，系统将自动恢复连接`)
    }
  } finally {
    if (current()) {
      repairingConnection.value = false
      actionPending.value = false
    }
  }
}

const handleRefresh = async () => {
  if (await loadConnectionStatus()) showInfo('状态已刷新')
}

const handleManualUpdateCookieSuccess = async () => {
  await loadConnectionStatus(true)
}

const handleQRUpdateSuccess = async () => {
  await loadConnectionStatus(true)
}

const canSyncGoods = computed(() => connectionStatus.value?.cookieStatus === 1)
const canAutoReply = computed(() => connectionStatus.value?.connected === true)
const cookieStatusLabel = computed(() => {
  if (connectionStatus.value?.cookieConfigured === false) return '未配置'
  switch (connectionStatus.value?.cookieStatus) {
    case 1: return '有效'
    case 2: return '已过期'
    case 3: return '已失效'
    default: return '未知'
  }
})
const renewalLabel = computed(() => {
  const code = renewalCode(connectionStatus.value?.tokenRenewalState)
  return code === 'UNKNOWN' ? '未知' : renewalLabels[code]
})
const lastFailure = computed(() => lastConnectionFailure(connectionStatus.value))
const orderLookup = computed(() => lastOrderLookup(connectionStatus.value))
const downloadDiagnostic = () => {
  const status = connectionStatus.value
  if (!status || !sameAccount(status.xianyuAccountId, props.accountId)) return
  const diagnostic = connectionDiagnostic(status, checkedAt.value, statusFailed.value)
  const url = URL.createObjectURL(new Blob([JSON.stringify(diagnostic, null, 2) + '\n'], { type: 'application/json' }))
  const link = document.createElement('a')
  link.href = url
  link.download = `yuzhanggui-connection-${diagnostic.accountId}.json`
  document.body.appendChild(link)
  link.click()
  link.remove()
  window.setTimeout(() => URL.revokeObjectURL(url), 1000)
}

watch(() => props.accountId, (newId) => {
  context.reset()
  clearVerificationReturnWatch()
  if (statusInterval !== null) clearInterval(statusInterval)
  statusInterval = null
  connectionStatus.value = null
  checkedAt.value = 0
  requestPending.value = foregroundLoading.value = actionPending.value = statusFailed.value = false
  showManualUpdateCookieDialog.value = showQRUpdateDialog.value = showCredentialDialog.value = repairingConnection.value = false
  autoConnectOnStartup.value = props.autoConnectOnStartup !== 0
  if (newId) {
    void loadConnectionStatus()
    statusInterval = window.setInterval(() => {
      if (!requestPending.value && !actionPending.value) void loadConnectionStatus(true)
    }, 10000)
  }
}, { immediate: true, flush: 'sync' })

onBeforeUnmount(() => {
  context.reset()
  if (statusInterval !== null) clearInterval(statusInterval)
  clearVerificationReturnWatch()
})
</script>

<template>
  <div class="detail-panel">
    <div v-if="!accountId" class="detail-empty">
      <div class="detail-empty__icon"><IconLink /></div>
      <p class="detail-empty__text">请选择一个账号查看连接状态</p>
    </div>

    <div v-else class="detail-scroll" :class="{ 'detail-scroll--loading': statusLoading }">
      <div v-if="connectionStatus" class="detail-body">
        <div v-if="accountName" class="detail-account-name">{{ accountName }}</div>
        <div class="status-cards">
          <div class="status-card" :class="canSyncGoods ? 'status-card--success' : 'status-card--danger'">
            <div class="status-card__icon">
              <component :is="canSyncGoods ? IconCheck : IconAlert" />
            </div>
            <div class="status-card__content">
              <span class="status-card__title">Cookie 状态</span>
              <span class="status-card__desc">{{ cookieStatusLabel }}</span>
            </div>
            <button class="btn btn--ghost btn--small" @click="showCredentialDialog = true">
              <IconKey /><span>凭证更新</span>
            </button>
          </div>

          <div class="status-card" :class="canAutoReply ? 'status-card--success' : 'status-card--danger'">
            <div class="status-card__icon">
              <component :is="canAutoReply ? IconCheck : IconAlert" />
            </div>
            <div class="status-card__content">
              <span class="status-card__title">消息连接</span>
              <span class="status-card__desc">{{ canAutoReply ? '已连接' : '未连接' }}</span>
            </div>
            <button
              v-if="connectionStatus.connected === true"
              class="btn btn--stop btn--small"
              :disabled="statusLoading"
              @click="handleStopConnection"
            >
              <IconStop /><span>断开</span>
            </button>
            <button
              v-else-if="!verificationRequired"
              class="btn btn--start btn--small"
              :disabled="statusLoading"
              @click="handleStartConnection"
            >
              <IconPlay /><span>连接</span>
            </button>
          </div>

          <div class="status-card" :class="verificationRequired ? 'status-card--danger' : 'status-card--neutral'">
            <div class="status-card__icon"><IconKey /></div>
            <div class="status-card__content">
              <span class="status-card__title">续期与验证</span>
              <span class="status-card__desc">{{ verificationRequired ? '待人工验证' : renewalLabel }}</span>
            </div>
            <button v-if="verificationRequired" class="btn btn--ghost btn--small" @click="showCredentialDialog = true">
              <span>查看验证指引</span>
            </button>
          </div>

          <div class="status-card" :class="autoConnectOnStartup ? 'status-card--success' : 'status-card--neutral'">
            <div class="status-card__icon">
              <component :is="autoConnectOnStartup ? IconCheck : IconAlert" />
            </div>
            <div class="status-card__content">
              <span class="status-card__title">开机自动连接</span>
              <span class="status-card__desc">{{ autoConnectOnStartup ? '启动后自动恢复并重试' : '本账号不自动恢复' }}</span>
            </div>
            <label class="startup-toggle" title="服务器或容器启动后自动恢复实时连接">
              <input v-model="autoConnectOnStartup" type="checkbox" :disabled="statusLoading" @change="handleAutoConnectChange">
              <span></span>
            </label>
          </div>

          <div class="status-card" :class="orderLookup ? orderLookup.outcome === 'AVAILABLE' ? 'status-card--success' : 'status-card--danger' : 'status-card--neutral'">
            <div class="status-card__icon">
              <component :is="orderLookup?.outcome === 'AVAILABLE' ? IconCheck : IconAlert" />
            </div>
            <div class="status-card__content">
              <span class="status-card__title">订单核验（最近一次）</span>
              <span class="status-card__desc">
                {{ orderLookup ? orderLookupLabels[orderLookup.outcome] : '暂无订单核验记录' }}
              </span>
              <small v-if="orderLookup">{{ new Date(orderLookup.checkedAt).toLocaleString() }}</small>
            </div>
          </div>

          <div class="status-card status-card--neutral">
            <div class="status-card__icon">
              <component :is="connectionStatus.autoDeliveryOn ? IconCheck : IconAlert" />
            </div>
            <div class="status-card__content">
              <span class="status-card__title">自动发货</span>
              <span class="status-card__desc">{{ connectionStatus.autoDeliveryOn ? '已开启（实际发货需通过订单核验）' : '未开启' }}</span>
            </div>
          </div>

          <div class="status-card" :class="connectionStatus.autoReplyOn ? 'status-card--success' : 'status-card--danger'">
            <div class="status-card__icon">
              <component :is="connectionStatus.autoReplyOn ? IconCheck : IconAlert" />
            </div>
            <div class="status-card__content">
              <span class="status-card__title">自动回复</span>
              <span class="status-card__desc">{{ connectionStatus.autoReplyOn ? '已开启' : '未开启' }}</span>
            </div>
          </div>
        </div>

      </div>
      <p v-if="lastFailure" role="status">
        最近一次失败：{{ failureStages[lastFailure.stage] }} · {{ failureReasons[lastFailure.reason] }}
        （{{ new Date(lastFailure.at).toLocaleString() }}）
      </p>
      <p v-if="statusFailed" role="status">
        {{ checkedAt ? '状态刷新失败，下方导出的是上次成功读取的状态。' : '暂未取得该账号的连接状态。' }}
      </p>
      <div class="action-bar">
        <button class="btn btn--ghost btn--small" @click="handleRefresh" :disabled="statusLoading">
          <IconRefresh /><span>刷新状态</span>
        </button>
        <button v-if="connectionStatus" class="btn btn--ghost btn--small" @click="downloadDiagnostic">
          下载脱敏诊断
        </button>
      </div>
    </div>

    <CredentialModal
      v-model="showCredentialDialog"
      :connection-status="connectionStatus"
      :account-name="accountName"
      :account-unb="accountUnb"
      :repairing="repairingConnection"
      @repair-connection="handleRepairConnection"
      @qr-update="showCredentialDialog = false; showQRUpdateDialog = true"
      @manual-update="showCredentialDialog = false; showManualUpdateCookieDialog = true"
    />

    <ManualUpdateCookieModal
      v-if="connectionStatus"
      v-model="showManualUpdateCookieDialog"
      :account-id="accountId || 0"
      current-cookie=""
      @success="handleManualUpdateCookieSuccess"
    />
    <QRUpdateDialog
      v-model="showQRUpdateDialog"
      :account-id="accountId || 0"
      @success="handleQRUpdateSuccess"
      @manual-update="showManualUpdateCookieDialog = true"
    />
  </div>
</template>

<style scoped>
.detail-panel {
  --c-bg: transparent;
  --c-surface: #ffffff;
  --c-border: rgba(0, 0, 0, 0.06);
  --c-text-1: #1c1c1e;
  --c-text-2: rgba(28,28,30,.55);
  --c-text-3: rgba(28,28,30,.55);
  --c-accent: #0A84FF;
  --c-danger: #FF453A;
  --c-success: #30D158;
  --c-warning: #FF9F0A;
  --c-r-sm: 8px;
  --c-r-md: 12px;
  --c-shadow: 0 1px 3px rgba(0, 0, 0, 0.04);
}

.status-card--neutral {
  border-color: rgba(142, 142, 147, .25);
  background: rgba(142, 142, 147, .08);
}

.startup-toggle {
  width: 42px;
  height: 24px;
  position: relative;
  flex: 0 0 auto;
  cursor: pointer;
}

.startup-toggle input {
  position: absolute;
  opacity: 0;
}

.startup-toggle span {
  position: absolute;
  inset: 0;
  border-radius: 999px;
  background: #d1d1d6;
  transition: .2s ease;
}

.startup-toggle span::after {
  content: '';
  position: absolute;
  width: 18px;
  height: 18px;
  left: 3px;
  top: 3px;
  border-radius: 50%;
  background: #fff;
  box-shadow: 0 1px 3px rgba(0,0,0,.28);
  transition: .2s ease;
}

.startup-toggle input:checked + span { background: #30D158; }
.startup-toggle input:checked + span::after { transform: translateX(18px); }
.startup-toggle input:disabled + span { opacity: .55; cursor: not-allowed; }

.detail-panel {
  height: 100%;
  display: flex;
  flex-direction: column;
  min-height: 0;
  overflow: hidden;
}

.detail-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  height: 100%;
  gap: 12px;
  color: var(--c-text-3);
}

.detail-empty__icon {
  width: 48px;
  height: 48px;
  opacity: 0.3;
}

.detail-empty__icon svg {
  width: 36px;
  height: 36px;
}

.detail-empty__text {
  font-size: 14px;
  margin: 0;
}

.detail-scroll {
  flex: 1;
  overflow-y: auto;
  min-height: 0;
  scrollbar-width: none;
}

.detail-scroll::-webkit-scrollbar {
  display: none;
}

.detail-scroll--loading {
  opacity: 0.5;
  pointer-events: none;
}

.detail-body {
  display: flex;
  flex-direction: column;
  gap: 20px;
  padding: 20px 16px;
}

.status-cards {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
  width: 100%;
}

.status-card {
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 12px;
  padding: 14px;
  border-radius: 16px;
  border: 1px solid;
  background: rgba(255, 255, 255, 0.5);
  backdrop-filter: blur(28px) saturate(1.8);
  -webkit-backdrop-filter: blur(28px) saturate(1.8);
  transition: all 0.2s cubic-bezier(0.25, 0.1, 0.25, 1);
}

.status-card--success {
  border-color: rgba(52, 199, 89, 0.3);
  background: rgba(52, 199, 89, 0.08);
}

.status-card--success:hover {
  border-color: rgba(52, 199, 89, 0.4);
  background: rgba(52, 199, 89, 0.12);
}

.status-card--danger {
  border-color: rgba(255, 59, 48, 0.3);
  background: rgba(255, 59, 48, 0.08);
}

.status-card--danger:hover {
  border-color: rgba(255, 59, 48, 0.4);
  background: rgba(255, 59, 48, 0.12);
}

.status-card__icon {
  width: 40px;
  height: 40px;
  border-radius: 12px;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.status-card--success .status-card__icon {
  background: rgba(52, 199, 89, 0.2);
  color: var(--c-success);
}

.status-card--danger .status-card__icon {
  background: rgba(255, 59, 48, 0.2);
  color: var(--c-danger);
}

.status-card__icon svg { width: 20px; height: 20px; }

.status-card__content {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 4px;
  width: 100%;
  min-width: 0;
}

.status-card__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--c-text-1);
  letter-spacing: -0.01em;
}

.status-card__desc {
  font-size: 11px;
  color: var(--c-text-3);
  line-height: 1.4;
}

.detail-account-name {
  font-size: 17px;
  font-weight: 600;
  color: var(--c-text-1);
  margin-bottom: -8px;
}

.status-card--success .status-card__title { color: var(--c-success); }
.status-card--danger .status-card__title { color: var(--c-danger); }

.status-card .btn {
  flex-shrink: 0;
}

.action-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
}

.btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 10px 16px;
  font-size: 15px;
  font-weight: 600;
  border-radius: 12px;
  border: none;
  cursor: pointer;
  transition: all 0.2s cubic-bezier(0.25, 0.1, 0.25, 1);
  -webkit-tap-highlight-color: transparent;
  letter-spacing: -0.01em;
}

.btn svg { width: 16px; height: 16px; }

.btn--small {
  padding: 8px 12px;
  font-size: 13px;
  font-weight: 500;
}

.btn--small svg { width: 14px; height: 14px; }

.btn--start {
  background: var(--c-success);
  color: white;
  box-shadow: 0 4px 12px rgba(52, 199, 89, 0.3);
}

.btn--start:hover {
  box-shadow: 0 6px 16px rgba(52, 199, 89, 0.4);
  transform: translateY(-1px);
}

.btn--start:active { transform: scale(0.97); }

.btn--stop {
  background: var(--c-danger);
  color: white;
  box-shadow: 0 4px 12px rgba(255, 59, 48, 0.3);
}

.btn--stop:hover {
  box-shadow: 0 6px 16px rgba(255, 59, 48, 0.4);
  transform: translateY(-1px);
}

.btn--stop:active { transform: scale(0.97); }

.btn--ghost {
  background: rgba(0, 122, 255, 0.08);
  color: var(--c-accent);
  border-color: rgba(0, 122, 255, 0.2);
}

.btn--ghost:hover {
  background: rgba(0, 122, 255, 0.15);
}

.btn--ghost:active { transform: scale(0.97); }

.btn--ghost:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

</style>
