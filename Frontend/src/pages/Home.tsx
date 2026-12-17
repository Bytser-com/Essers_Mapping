import { useState, useEffect } from 'react'
import { useLocation, useInRouterContext } from 'react-router-dom'
import InterfaceUpload from '../components/InterfaceUpload'
import ProposalOverview from '../components/ProposalOverview'
import { useProposalStore, type ApprovalMessage } from '../stores/proposalStore'
import iconSuccess from '../assets/home/icon-success.svg'
import iconError from '../assets/home/icon-error.svg'
import { useTranslation } from '../i18n'

// Reads a delete or approval result that another page passed along when it navigated here.
// Only rendered inside a router, because some tests render the page without one.
function RouterLocationListener({
  onLocationDeleteMessage,
  onLocationApprovalMessage,
}: {
  onLocationDeleteMessage: (msg: string) => void
  onLocationApprovalMessage: (msg: ApprovalMessage) => void
}) {
  const location = useLocation()
  useEffect(() => {
    const stateObj = location?.state as {
      deleteSuccessMessage?: string
      approvalMessage?: ApprovalMessage
    } | null
    if (stateObj?.deleteSuccessMessage) {
      onLocationDeleteMessage(stateObj.deleteSuccessMessage)
    }
    if (stateObj?.approvalMessage) {
      onLocationApprovalMessage(stateObj.approvalMessage)
    }
  }, [location, onLocationDeleteMessage, onLocationApprovalMessage])
  return null
}

// Proposals page (route "/"): upload card, proposals table and the result of the last
// delete or approval as a banner on top
function Home() {
  const { t } = useTranslation()
  const storeDeleteMessage = useProposalStore((state) => state.deleteSuccessMessage)
  const clearDeleteSuccessMessage = useProposalStore((state) => state.clearDeleteSuccessMessage)

  const storeApprovalMessage = useProposalStore((state) => state.approvalMessage)
  const clearApprovalMessage = useProposalStore((state) => state.clearApprovalMessage)
  const clearApprovalToast = useProposalStore((state) => state.clearApprovalToast)
  const approvingKeys = useProposalStore((state) => state.approvingKeys)

  const [routerDeleteMessage, setRouterDeleteMessage] = useState<string | null>(null)
  const [routerApprovalMessage, setRouterApprovalMessage] = useState<ApprovalMessage | null>(null)

  const inRouter = useInRouterContext()

  // The result comes from the store (set by the proposal page) or from the navigation state
  const deleteMessage = storeDeleteMessage || routerDeleteMessage
  const approvalBanner = storeApprovalMessage || routerApprovalMessage

  function handleDismissDelete() {
    clearDeleteSuccessMessage()
    setRouterDeleteMessage(null)
    // Remove the message from the browser history, so going back does not show it again
    if (typeof window !== 'undefined' && window.history?.replaceState) {
      window.history.replaceState({}, '')
    }
  }

  function handleDismissApproval() {
    clearApprovalMessage()
    // Also clear the toast, so the same result does not pop up again on another page
    clearApprovalToast()
    setRouterApprovalMessage(null)
    if (typeof window !== 'undefined' && window.history?.replaceState) {
      window.history.replaceState({}, '')
    }
  }

  return (
    <div data-testid="home-page" className="flex flex-col gap-4 px-8 py-7">
      {inRouter && (
        <RouterLocationListener
          onLocationDeleteMessage={setRouterDeleteMessage}
          onLocationApprovalMessage={setRouterApprovalMessage}
        />
      )}
      <div className="flex flex-col gap-[6px]">
        <h1 className="font-title text-[24px] font-bold">{t('home.title')}</h1>
        <p className="text-[13px] text-grey">
          {t('home.subtitle')}
        </p>
      </div>

      {deleteMessage && (
        <div
          role="status"
          data-testid="delete-success-banner"
          className="banner-enter flex items-center justify-between gap-3 rounded-lg border border-anthracite bg-surface px-4 py-3"
        >
          <div className="flex items-center gap-3">
            <img src={iconSuccess} alt="" width={18} height={18} />
            <div className="flex flex-col gap-[2px]">
              <p className="text-[13px] font-semibold">{t('home.deleteSuccessTitle')}</p>
              <p className="text-[12px] text-grey">{deleteMessage}</p>
            </div>
          </div>
          <button
            type="button"
            onClick={handleDismissDelete}
            className="cursor-pointer text-xs font-semibold text-grey hover:text-anthracite px-2 py-1"
            aria-label={t('common.dismissNotice')}
          >
            ✕
          </button>
        </div>
      )}

      {/* While an approval runs in the background; the result banner above replaces it */}
      {approvingKeys.length > 0 && !approvalBanner && (
        <div
          role="status"
          aria-live="polite"
          data-testid="approval-in-progress-banner"
          className="banner-enter flex items-center gap-3 rounded-lg border border-line-grey bg-surface px-4 py-3"
        >
          <span aria-hidden="true" className="status-dot-live text-anthracite" />
          <div className="flex flex-col gap-[2px]">
            <p className="text-[13px] font-semibold">{t('approvalMessages.inProgressTitle')}</p>
            <p className="text-[12px] text-grey">{t('approvalMessages.inProgressMessage')}</p>
          </div>
        </div>
      )}

      {approvalBanner && (
        <div
          role={approvalBanner.type === 'error' ? 'alert' : 'status'}
          data-testid={approvalBanner.type === 'error' ? 'approval-error-banner' : 'approval-success-banner'}
          className={`banner-enter flex items-center justify-between gap-3 rounded-lg border bg-surface px-4 py-3 ${
            approvalBanner.type === 'error' ? 'border-red bg-red-light/40' : 'border-anthracite'
          }`}
        >
          <div className="flex items-center gap-3">
            <img
              src={approvalBanner.type === 'error' ? iconError : iconSuccess}
              alt=""
              width={18}
              height={18}
            />
            <div className="flex flex-col gap-[2px]">
              <p className="text-[13px] font-semibold text-anthracite">{approvalBanner.title}</p>
              <p className="text-[12px] text-grey">{approvalBanner.message}</p>
            </div>
          </div>
          <button
            type="button"
            onClick={handleDismissApproval}
            className="cursor-pointer text-xs font-semibold text-grey hover:text-anthracite px-2 py-1"
            aria-label={t('common.dismissNotice')}
          >
            ✕
          </button>
        </div>
      )}

      <InterfaceUpload />
      <ProposalOverview />
    </div>
  )
}

export default Home