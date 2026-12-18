import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import ts from 'typescript'

const source = readFileSync(new URL('../src/views/connection/connection-diagnostics.ts', import.meta.url), 'utf8')
const { outputText } = ts.transpileModule(source, {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ESNext },
})
const { connectionDiagnostic, createConnectionContext, sameAccount } = await import(
  'data:text/javascript;base64,' + Buffer.from(outputText).toString('base64')
)

test('ignores late results after switching account or switching back to the original account', () => {
  let accountId = 7
  const context = createConnectionContext(() => accountId)
  const original = context.request()
  const oldAction = context.capture()
  accountId = 8
  context.reset()
  const second = context.request()
  assert.equal(original.accountId, 7)
  assert.equal(original.current(), false)
  assert.equal(second.current(), true)
  accountId = 7
  context.reset()
  assert.equal(original.current(), false)
  assert.equal(oldAction.current(), false)
  assert.equal(second.current(), false)
})

test('only the newest request for an account can update status; unmount invalidates it', () => {
  const context = createConnectionContext(() => 7)
  const poll = context.request()
  const refresh = context.request()
  assert.equal(poll.current(), false)
  assert.equal(refresh.current(), true)
  context.reset()
  assert.equal(refresh.current(), false)
})

test('the diagnostic exports only typed fields, not messages, credentials, URLs or identifiers from the platform', () => {
  const result = connectionDiagnostic({
    xianyuAccountId: 7,
    connected: false,
    cookieStatus: 2,
    captchaRequired: true,
    tokenRenewalState: 'VERIFICATION_REQUIRED',
    tokenRenewalMessage: 'private message',
    tokenRenewalUpdatedAt: 1000,
    cookieText: 'private cookie',
    websocketToken: 'private token',
    mh5Tk: 'private h5 token',
    captchaUrl: 'private verification URL',
    captchaRemoteUrl: 'private internal host',
    unb: 'private account identifier',
  }, 2000, true)
  assert.deepEqual(result, {
    schemaVersion: 3,
    accountId: '7',
    checkedAt: '1970-01-01T00:00:02.000Z',
    stale: true,
    messageConnection: 'DISCONNECTED',
    cookieStatus: 2,
    renewalState: 'VERIFICATION_REQUIRED',
    renewalUpdatedAt: '1970-01-01T00:00:01.000Z',
    renewalNextRetryAt: null,
    verificationRequired: true,
    lastFailure: null,
    lastOrderLookup: null,
  })
  const unknown = connectionDiagnostic({ tokenRenewalState: '__proto__', cookieStatus: 'secret' }, 2000, false)
  assert.equal(unknown.renewalState, 'UNKNOWN')
  assert.equal(unknown.cookieStatus, null)
})

test('accepts serialized timestamps and only allowlisted failure classifications', () => {
  assert.equal(sameAccount(7, '7'), true)
  assert.equal(sameAccount(7, '8'), false)
  assert.equal(sameAccount(null, null), false)
  const result = connectionDiagnostic({
    xianyuAccountId: '7',
    tokenRenewalNextRetryAt: '4000',
    lastFailureStage: 'COOKIE_CHECK',
    lastFailureReason: 'NETWORK_TIMEOUT',
    lastFailureAt: '3000',
  }, 2000, false)
  assert.equal(result.renewalNextRetryAt, '1970-01-01T00:00:04.000Z')
  assert.deepEqual(result.lastFailure, {
    stage: 'COOKIE_CHECK', reason: 'NETWORK_TIMEOUT', at: '1970-01-01T00:00:03.000Z',
  })
  assert.equal(connectionDiagnostic({
    xianyuAccountId: 'secret', lastFailureStage: 'COOKIE_CHECK', lastFailureReason: 'private response',
    lastFailureAt: '3000',
  }, 2000, false).lastFailure, null)
})

test('keeps order verification independent from the message socket and hides free-text reasons', () => {
  const result = connectionDiagnostic({
    xianyuAccountId: '7', connected: true, orderLookupOutcome: 'BUYER_MISMATCH', orderLookupCheckedAt: '3000',
    orderLookupError: 'private response body',
  }, 4000, false)
  assert.equal(result.messageConnection, 'CONNECTED')
  assert.deepEqual(result.lastOrderLookup, { outcome: 'BUYER_MISMATCH', checkedAt: '1970-01-01T00:00:03.000Z' })
  assert.equal(JSON.stringify(result).includes('private'), false)
})

test('product detail verification is distinguished from a scheduled renewal', () => {
  const result = connectionDiagnostic({
    xianyuAccountId: 1, lastFailureStage: 'ITEM_DETAIL',
    lastFailureReason: 'VERIFICATION_REQUIRED', lastFailureAt: 3000,
  }, 4000, false)
  assert.equal(result.lastFailure?.stage, 'ITEM_DETAIL')
})
