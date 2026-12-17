import { useEffect } from 'react'
import { useNavigate } from 'react-router-dom'
import { useHomeStore } from '../stores/homeStore'
import { authFetch } from '../services/authFetch'
import { useTranslation } from '../i18n'

// /proposals/reset: restarts the AI for proposals that got stuck ("Mislukt"), in Mapping Proposal
// and Mapping Converter, and then goes back to the proposals overview
export default function ProposalResetPage() {
  const { t } = useTranslation()
  const navigate = useNavigate()
  const fetchProposals = useHomeStore((state) => state.fetchProposals)

  useEffect(() => {
    // No navigation after the user already left this page
    let mounted = true

    async function executeReset() {
      try {
        // Both services are asked, also when one of them fails
        await Promise.allSettled([
          authFetch('/api/proposal/ai-retry', { method: 'POST' }),
          authFetch('/api/converter/ai-retry', { method: 'POST' }),
        ])
        await fetchProposals()
      } catch (err) {
        console.error('Error resetting stuck AI proposals:', err)
      } finally {
        if (mounted) {
          void navigate('/', { replace: true })
        }
      }
    }

    void executeReset()

    return () => {
      mounted = false
    }
  }, [navigate, fetchProposals])

  return (
    <div className="flex min-h-[60vh] flex-col items-center justify-center p-8">
      <div className="flex w-full max-w-md flex-col items-center gap-4 rounded-large border border-line-grey bg-surface p-8 text-center shadow-sm">
        <div data-testid="reset-spinner" className="h-8 w-8 animate-spin rounded-full border-4 border-anthracite border-t-transparent" />
        <h2 className="font-title text-[18px] font-bold text-anthracite">
          {t('proposalReset.title')}
        </h2>
        <p className="font-text text-[14px] text-grey">
          {t('proposalReset.body')}
        </p>
      </div>
    </div>
  )
}
