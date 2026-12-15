import { useEffect, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { useHomeStore } from '../stores/homeStore'
import { authFetch } from '../services/authFetch'
import { useTranslation } from '../i18n'

export default function ProposalResetPage() {
  const { t } = useTranslation()
  const navigate = useNavigate()
  const fetchProposals = useHomeStore((state) => state.fetchProposals)
  const [, setStatus] = useState<'resetting' | 'done'>('resetting')

  useEffect(() => {
    let mounted = true

    async function executeReset() {
      try {
        await Promise.allSettled([
          authFetch('/api/proposal/ai-retry', { method: 'POST' }),
          authFetch('/api/converter/ai-retry', { method: 'POST' }),
        ])
        await fetchProposals()
      } catch (err) {
        console.error('Error resetting stuck AI proposals:', err)
      } finally {
        if (mounted) {
          setStatus('done')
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
    <div className="flex flex-col items-center justify-center min-h-[60vh] p-8">
      <div className="flex flex-col items-center gap-4 p-8 bg-white border border-[#e3e3e8] rounded-[16px] shadow-sm max-w-md w-full text-center">
        <div data-testid="reset-spinner" className="w-8 h-8 border-4 border-[#1c1c1f] border-t-transparent rounded-full animate-spin" />
        <h2 className="font-['Montserrat',sans-serif] text-[18px] font-bold text-[#1c1c1f]">
          {t('proposalReset.title')}
        </h2>
        <p className="font-['Inter',sans-serif] text-[14px] text-[#6b6b73]">
          {t('proposalReset.body')}
        </p>
      </div>
    </div>
  )
}
