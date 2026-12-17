import { useEffect, useMemo, useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import iconSearch from '../assets/version-control/icon-search.svg'
import ActivationHistoryDialog from '../components/ActivationHistoryDialog'
import TruckLoader from '../components/TruckLoader'
import { type PackageVersion } from '../services/mappingPackageOverviewService'
import { formatUploadedAt } from '../services/proposalOverviewService'
import { filterBySearchQuery } from '../services/searchFilter'
import { useMappingPackageStore } from '../stores/mappingPackageStore'
import { useTranslation } from '../i18n'

// Column widths 150 / rest / 200 / 160 / 140 px with a 12 px gap; the row has 16 px side padding
// (Figma "08 · Versiegeschiedenis" → "Lijst – versies"). Each cell's width includes its padding.
const VERSION_CELL = 'w-[178px] pl-4 pr-3' // 16 + 150 + 12
const DESCRIPTION_CELL = 'pr-3' // rest of the width
const DATE_CELL = 'w-[212px] pr-3' // 200 + 12
const BY_CELL = 'w-[172px] pr-3' // 160 + 12
const ACTION_CELL = 'w-[156px] pr-4 text-right' // 140 + 16

const HEADER_TEXT = 'py-2.5 text-left align-middle text-[11px] font-bold tracking-[0.66px] text-grey'
const BODY_CELL = 'py-[13px] align-middle'

// Everything the search box looks in; "Actief Active" lets both languages find the active version
function getVersionSearchFields(version: PackageVersion): string[] {
  return [
    version.version || '',
    version.isActive ? 'Actief Active' : '',
    version.description || '',
    version.createdAt || '',
    version.createdAt ? formatUploadedAt(version.createdAt) : '',
    version.createdBy || '',
  ]
}

// Page of one version with its changes (user story 62); names are encoded for the URL
function versionDetailPath(company: string, packageType: string, version: string) {
  return `/package-versions/${encodeURIComponent(company)}/${encodeURIComponent(packageType)}/${encodeURIComponent(version)}`
}

// Version history of one mapping package (Figma "08 · Versiegeschiedenis")
export default function PackageVersions() {
  const { t } = useTranslation()
  const { company, packageType } = useParams()
  const [searchTerm, setSearchTerm] = useState('')
  const [historyOpen, setHistoryOpen] = useState(false)
  const versions = useMappingPackageStore((state) => state.versions)
  const loading = useMappingPackageStore((state) => state.versionsLoading)
  const error = useMappingPackageStore((state) => state.versionsError)
  const fetchVersions = useMappingPackageStore((state) => state.fetchVersions)
  const navigate = useNavigate()

  useEffect(() => {
    if (company && packageType) {
      void fetchVersions(company, packageType)
    }
  }, [company, packageType, fetchVersions])

  const activeVersion = versions?.find((version) => version.isActive)

  const filteredVersions = useMemo(
    () => filterBySearchQuery(versions, searchTerm, getVersionSearchFields),
    [versions, searchTerm],
  )

  return (
    <main className="flex flex-col gap-4 px-8 py-7">
      <header className="flex flex-col gap-1.5">
        <nav className="flex gap-2 text-xs text-grey">
          <Link to="/version-control" className="hover:underline">
            Version Control
          </Link>
          <span>/</span>
          <span>{company}</span>
        </nav>

        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="flex items-center gap-3">
            <h1 className="m-0 font-title text-2xl font-bold">{company}</h1>
            {activeVersion && <span className="status status--ready">{t('packageVersions.activeBadge', { version: activeVersion.version })}</span>}
          </div>

          {company && packageType && (
            <button
              type="button"
              className="btn flex flex-col items-start gap-0.5 text-left"
              onClick={() => setHistoryOpen(true)}
            >
              <span className="text-[13px] font-semibold">{t('packageVersions.historyButtonTitle')}</span>
              {activeVersion && (
                <span className="text-[11px] font-normal text-grey">
                  {activeVersion.activatedAt
                    ? t('packageVersions.historyButtonSummary', {
                        version: activeVersion.version,
                        user: activeVersion.activatedBy || '—',
                        date: formatUploadedAt(activeVersion.activatedAt),
                      })
                    : t('packageVersions.historyButtonFallback', { version: activeVersion.version })}
                </span>
              )}
            </button>
          )}
        </div>

        <p className="m-0 text-[13px] text-grey">
          {t('packageVersions.metaSubtitle', { type: packageType ?? '' })}
          {versions && t('packageVersions.metaCount', { count: versions.length })}
        </p>
      </header>

      <h2 className="m-0 font-title text-base font-bold">{t('packageVersions.heading')}</h2>

      <div role="search">
        <label className="flex w-120 items-center gap-2.5 rounded-small border border-line-grey bg-surface px-3.5 py-[11px] focus-within:ring-2 focus-within:ring-anthracite/30">
          <img src={iconSearch} alt="" width={18} height={18} />
          <input
            type="search"
            name="versionSearch"
            value={searchTerm}
            onChange={(e) => setSearchTerm(e.target.value)}
            placeholder={t('packageVersions.searchPlaceholder')}
            aria-label={t('packageVersions.searchAria')}
            autoCorrect="off"
            autoCapitalize="none"
            spellCheck={false}
            className="flex-1 bg-transparent text-[13px] text-anthracite placeholder:text-grey focus:outline-none"
          />
        </label>
      </div>

      {loading && (
        <div className="rounded-medium border border-line-grey bg-surface px-4 py-6">
          <TruckLoader size="sm" label={t('packageVersions.loading')} />
        </div>
      )}

      {error && (
        <div
          role="alert"
          className="flex items-center justify-between gap-4 rounded-medium border border-anthracite bg-surface px-4 py-3.25 text-[13px]"
        >
          <span>{t('packageVersions.loadError')}</span>
          <button
            type="button"
            className="btn"
            onClick={() => company && packageType && void fetchVersions(company, packageType)}
          >
            {t('common.retry')}
          </button>
        </div>
      )}

      {!loading && !error && versions?.length === 0 && (
        <div className="rounded-medium border border-line-grey bg-surface px-4 py-6 text-[13px] text-grey">
          {t('packageVersions.empty')}
        </div>
      )}

      {!loading && versions && versions.length > 0 && (
        <div className="overflow-hidden rounded-medium border border-line-grey bg-surface">
          <table className="w-full table-fixed border-collapse text-[13px] text-anthracite">
            <thead className="border-b border-line-grey bg-background">
              <tr>
                <th className={`${VERSION_CELL} ${HEADER_TEXT}`}>{t('packageVersions.colVersion')}</th>
                <th className={`${DESCRIPTION_CELL} ${HEADER_TEXT}`}>{t('packageVersions.colDescription')}</th>
                <th className={`${DATE_CELL} ${HEADER_TEXT}`}>{t('packageVersions.colApprovedAt')}</th>
                <th className={`${BY_CELL} ${HEADER_TEXT}`}>{t('packageVersions.colBy')}</th>
                <th className={`${ACTION_CELL} ${HEADER_TEXT} text-right`}>{t('packageVersions.colAction')}</th>
              </tr>
            </thead>
            <tbody>
              {filteredVersions.length === 0 ? (
                <tr>
                  <td colSpan={5} className="py-6 text-center text-[13px] text-grey">
                    {t('packageVersions.noMatches')}
                  </td>
                </tr>
              ) : (
                filteredVersions.map((version) => (
                  <tr key={version.version} className="border-b border-line-grey last:border-b-0">
                    <td className={`${VERSION_CELL} ${BODY_CELL}`}>
                      {version.isActive ? (
                        <div className="flex items-center gap-2">
                          <span className="status status--ready">{version.version}</span>
                          <span className="status status--success">{t('common.active')}</span>
                        </div>
                      ) : (
                        <span className="font-semibold">{version.version}</span>
                      )}
                    </td>
                    <td className={`${DESCRIPTION_CELL} ${BODY_CELL} whitespace-normal wrap-break-word`}>
                      {version.description || '—'}
                    </td>
                    <td className={`${DATE_CELL} ${BODY_CELL}`}>
                      {version.createdAt ? formatUploadedAt(version.createdAt) : '—'}
                    </td>
                    <td className={`${BY_CELL} ${BODY_CELL}`}>{version.createdBy || '—'}</td>
                    <td className={`${ACTION_CELL} ${BODY_CELL}`}>
                      {/* Opens this version: user story 62 (Figma "09 · Versie bekijken") */}
                      <button
                      type="button"
                      className="btn"
                      onClick={() => void navigate(versionDetailPath(company ?? '', packageType ?? '', version.version))}
                    >
                        {t('common.open')}
                      </button>
  
                  </td>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>
      )}
      {historyOpen && company && packageType && (
        <ActivationHistoryDialog
          company={company}
          packageType={packageType}
          onClose={() => setHistoryOpen(false)}
        />
      )}
    </main>
  )
}