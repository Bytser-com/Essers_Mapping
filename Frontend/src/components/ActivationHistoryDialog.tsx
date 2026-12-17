import { useEffect, useState } from 'react'
import { type ActiveHistoryEntry, fetchActivationHistory } from '../services/mappingPackageOverviewService'
import { formatUploadedAt } from '../services/proposalOverviewService'
import { useTranslation } from '../i18n'
import TruckLoader from './TruckLoader'

type ActivationHistoryDialogProps = {
  company: string
  packageType: string
  onClose: () => void
}

// Which version was active when, for one customer and type, with who activated it
// (active-history.json in Version Control). Opened from the version history page.
export default function ActivationHistoryDialog({ company, packageType, onClose }: ActivationHistoryDialogProps) {
  const { t } = useTranslation()
  const [entries, setEntries] = useState<ActiveHistoryEntry[] | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState<string | null>(null)
  // Raising this number runs the fetch again ("Opnieuw proberen")
  const [reloadCount, setReloadCount] = useState(0)

  useEffect(() => {
    // Cancelled when the dialog closes or reloads, so an old answer never replaces a newer one
    const controller = new AbortController()
    fetchActivationHistory(company, packageType, controller.signal)
      .then((data) => {
        setEntries(data)
        setError(null)
        setLoading(false)
      })
      .catch((err: unknown) => {
        if (controller.signal.aborted) {
          return
        }
        setError(err instanceof Error ? err.message : t('packageVersions.historyLoadError'))
        setLoading(false)
      })
    return () => controller.abort()
  }, [company, packageType, reloadCount, t])

  function handleRetry() {
    setLoading(true)
    setError(null)
    setReloadCount((c) => c + 1)
  }

  // Escape closes the dialog, like the other dialogs of the app
  useEffect(() => {
    function handleKeyDown(event: KeyboardEvent) {
      if (event.key === 'Escape') {
        onClose()
      }
    }
    document.addEventListener('keydown', handleKeyDown)
    return () => document.removeEventListener('keydown', handleKeyDown)
  }, [onClose])

  return (
    <div className="dialog-backdrop-enter fixed inset-0 z-50 flex items-center justify-center bg-black/45 p-4">
      <button
        type="button"
        aria-label={t('packageVersions.historyClose')}
        tabIndex={-1}
        className="absolute inset-0 cursor-default"
        onClick={onClose}
      />
      <dialog
        open
        aria-labelledby="activation-history-title"
        className="dialog-panel-enter relative m-0 flex max-h-[80vh] w-full max-w-2xl flex-col gap-4 rounded-large border border-line-grey bg-surface p-6 text-anthracite shadow-xl"
      >
        <div className="flex items-start justify-between gap-4">
          <h2 id="activation-history-title" className="m-0 font-title text-lg font-bold">
            {t('packageVersions.historyModalTitle', { company, type: packageType })}
          </h2>
          <button type="button" className="btn" onClick={onClose}>
            {t('packageVersions.historyClose')}
          </button>
        </div>

        {loading && (
          <div className="rounded-medium border border-line-grey bg-surface px-4 py-6">
            <TruckLoader size="sm" label={t('packageVersions.historyLoading')} />
          </div>
        )}

        {error && (
          <div
            role="alert"
            className="flex items-center justify-between gap-4 rounded-medium border border-anthracite bg-surface px-4 py-3 text-[13px]"
          >
            <span>{t('packageVersions.historyLoadError')}</span>
            <button type="button" className="btn" onClick={handleRetry}>
              {t('common.retry')}
            </button>
          </div>
        )}

        {!loading && !error && entries && entries.length === 0 && (
          <div className="rounded-medium border border-line-grey bg-surface px-4 py-6 text-[13px] text-grey">
            {t('packageVersions.historyEmpty')}
          </div>
        )}

        {!loading && !error && entries && entries.length > 0 && (
          <div className="overflow-y-auto rounded-medium border border-line-grey bg-surface">
            <table className="w-full border-collapse text-[13px] text-anthracite">
              <thead className="sticky top-0 border-b border-line-grey bg-background">
                <tr>
                  <th className="py-2.5 pl-4 pr-3 text-left text-[11px] font-bold tracking-[0.66px] text-grey">
                    {t('packageVersions.historyColChange')}
                  </th>
                  <th className="py-2.5 pr-3 text-left text-[11px] font-bold tracking-[0.66px] text-grey">
                    {t('packageVersions.historyColBy')}
                  </th>
                  <th className="py-2.5 pr-4 text-left text-[11px] font-bold tracking-[0.66px] text-grey">
                    {t('packageVersions.historyColAt')}
                  </th>
                </tr>
              </thead>
              <tbody>
                {entries.map((entry, idx) => (
                  <tr
                    // A version can be activated more than once, so the time makes the key unique
                    key={`${entry.version}-${entry.activatedAt ?? idx}`}
                    className="border-b border-line-grey last:border-b-0"
                  >
                    <td className="py-3 pl-4 pr-3 font-semibold">
                      {/* "v2 → v3" when another version was active before, otherwise only the version */}
                      {entry.previousVersion ? (
                        <span>
                          <span className="text-grey">{entry.previousVersion}</span>
                          <span className="mx-1.5 text-grey">→</span>
                          <span>{entry.version}</span>
                        </span>
                      ) : (
                        entry.version
                      )}
                    </td>
                    <td className="py-3 pr-3">{entry.activatedBy || '—'}</td>
                    <td className="py-3 pr-4">
                      {entry.activatedAt ? formatUploadedAt(entry.activatedAt) : '—'}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </dialog>
    </div>
  )
}
