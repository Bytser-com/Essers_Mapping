import { useEffect } from 'react'
import { useInRouterContext, useLocation } from 'react-router-dom'
import iconError from '../assets/home/icon-error.svg'
import iconSuccess from '../assets/home/icon-success.svg'
import { useTranslation } from '../i18n'
import { useProposalStore } from '../stores/proposalStore'

const SUCCESS_AUTO_DISMISS_MS = 10_000

function ApprovalToastContent() {
  const { t } = useTranslation()
  const toast = useProposalStore((state) => state.approvalToast)
  const approvingKeys = useProposalStore((state) => state.approvingKeys)
  const clearApprovalToast = useProposalStore((state) => state.clearApprovalToast)

  useEffect(() => {
    if (!toast || toast.type === 'error') {
      return
    }
    const timer = window.setTimeout(() => {
      clearApprovalToast()
    }, SUCCESS_AUTO_DISMISS_MS)
    return () => window.clearTimeout(timer)
  }, [toast, clearApprovalToast])

  if (!toast) {
    if (approvingKeys.length === 0) {
      return null
    }
    return (
      <div
        role="status"
        aria-live="polite"
        data-testid="approval-in-progress-toast"
        className="banner-enter fixed top-5 left-1/2 z-50 flex w-[calc(100vw-2rem)] max-w-lg -translate-x-1/2 items-center gap-3 rounded-medium border border-line-grey bg-surface px-4 py-3.5 shadow-xl"
      >
        <span aria-hidden="true" className="status-dot-live text-anthracite" />
        <div className="flex flex-col gap-0.5">
          <p className="m-0 text-[13px] font-semibold text-anthracite">{t('approvalMessages.inProgressTitle')}</p>
          <p className="m-0 text-[12px] text-grey">{t('approvalMessages.inProgressMessage')}</p>
        </div>
      </div>
    )
  }

  const isError = toast.type === 'error'

  return (
    <div
      role={isError ? 'alert' : 'status'}
      aria-live={isError ? 'assertive' : 'polite'}
      data-testid="approval-toast"
      className={`banner-enter fixed top-5 left-1/2 z-50 flex w-[calc(100vw-2rem)] max-w-lg -translate-x-1/2 items-start justify-between gap-3 rounded-medium border bg-surface px-4 py-3.5 shadow-xl ${
        isError ? 'border-red bg-red-light' : 'border-anthracite'
      }`}
    >
      <div className="flex items-start gap-3">
        <img
          src={isError ? iconError : iconSuccess}
          alt=""
          width={20}
          height={20}
          className="mt-0.5 shrink-0"
        />
        <div className="flex flex-col gap-0.5">
          <p className="m-0 text-[13px] font-semibold text-anthracite">{toast.title}</p>
          <p className="m-0 text-[12px] text-grey">{toast.message}</p>
        </div>
      </div>
      <button
        type="button"
        onClick={clearApprovalToast}
        aria-label={t('common.dismissNotice')}
        className="cursor-pointer rounded-small px-1.5 py-0.5 text-xs font-semibold text-grey transition-colors hover:bg-background hover:text-anthracite"
      >
        ✕
      </button>
    </div>
  )
}

function RouterAwareApprovalToast() {
  const location = useLocation()
  const onProposalsPage = location.pathname === '/'
  const hasResult = useProposalStore((state) => state.approvalToast !== null)
  const clearToastOnly = useProposalStore((state) => state.clearToastOnly)

  // On the Proposals page (`/`) the top banner already shows the result. The toast is dropped
  // there, so the same result does not pop up again later on another page.
  useEffect(() => {
    if (onProposalsPage && hasResult) {
      clearToastOnly()
    }
  }, [onProposalsPage, hasResult, clearToastOnly])

  if (onProposalsPage) {
    return null
  }
  return <ApprovalToastContent />
}

/**
 * Top-center floating toast shown when a background AI approval finishes while
 * the analyst is on another page (e.g. Version Control). Never duplicates the
 * top banner on the Proposals page.
 */
export default function ApprovalToast() {
  const inRouter = useInRouterContext()
  return inRouter ? <RouterAwareApprovalToast /> : <ApprovalToastContent />
}
