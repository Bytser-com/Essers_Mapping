import { useEffect, useMemo, useState } from 'react'
import iconSearch from '../assets/version-control/icon-search.svg'
import TruckLoader from '../components/TruckLoader'
import {
  type MappingPackageOverview,
} from '../services/mappingPackageOverviewService'
import { formatUploadedAt } from '../services/proposalOverviewService'
import { filterBySearchQuery } from '../services/searchFilter'
import { useMappingPackageStore } from '../stores/mappingPackageStore'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { useTranslation } from '../i18n'

// Column widths 280 / 150 / 150 / rest / 160 px with a 12 px gap; the row has 16 px side padding
// (Figma "Lijst – mapping packages"). Each cell's width includes its padding.
const CUSTOMER_CELL = 'w-[308px] pl-4 pr-3' // 16 + 280 + 12
const TYPE_CELL = 'w-[162px] pr-3' // 150 + 12, same as the TYPE column of the proposals table
const VERSION_CELL = 'w-[162px] pr-3' // 150 + 12
const CHANGE_CELL = 'pr-3' // rest of the width
const ACTION_CELL = 'w-[176px] pr-4 text-right' // 160 + 16

const HEADER_TEXT = 'py-2.5 text-left align-middle text-[11px] font-bold tracking-[0.66px] text-grey'
const BODY_CELL = 'py-[13px] align-middle'

// Everything the search box looks in: customer, type, version, who and when (raw and as shown)
function getPackageSearchFields(pkg: MappingPackageOverview): string[] {
  return [
    pkg.company || '',
    pkg.customerName || '',
    pkg.packageType || '',
    pkg.activeVersion || pkg.latestVersion || '',
    pkg.createdBy || '',
    pkg.activeUpdatedBy || '',
    pkg.createdAt || '',
    pkg.createdAt ? formatUploadedAt(pkg.createdAt) : '',
    pkg.activeUpdatedAt || '',
    pkg.activeUpdatedAt ? formatUploadedAt(pkg.activeUpdatedAt) : '',
  ]
}

// Version Control overview (Figma "07 · Version Control"): all customers and their mapping packages
export default function VersionControl() {
  const { t } = useTranslation()
  const navigate = useNavigate()
  // ?klant=<name> (customer level in the sidebar) opens the overview filtered on that customer
  const [searchParams, setSearchParams] = useSearchParams()
  const customerFilter = searchParams.get('klant') ?? ''
  const [searchTerm, setSearchTerm] = useState(customerFilter)
  const [appliedFilter, setAppliedFilter] = useState(customerFilter)

  // Clicking a customer in the sidebar while on this page updates the search
  if (customerFilter !== appliedFilter) {
    setAppliedFilter(customerFilter)
    if (customerFilter) {
      setSearchTerm(customerFilter)
    }
  }

  function handleSearchChange(value: string) {
    setSearchTerm(value)
    // Editing or clearing the search box clears ?klant= so the sidebar tree stays in sync
    if (customerFilter) {
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev)
          next.delete('klant')
          return next
        },
        { replace: true },
      )
    }
  }

  const fetchPackages = useMappingPackageStore((state) => state.fetchPackages)

  useEffect(() => {
    void fetchPackages()
  }, [fetchPackages])

  const packages = useMappingPackageStore((state) => state.packages)
  const loading = useMappingPackageStore((state) => state.loading)
  const error = useMappingPackageStore((state) => state.error)

  const filteredPackages = useMemo(
    () => filterBySearchQuery(packages, searchTerm, getPackageSearchFields),
    [packages, searchTerm],
  )

  return (
    <main className="flex flex-col gap-4 px-8 py-7">
      <header className="flex flex-col gap-1.5">
        <h1 className="m-0 font-title text-2xl font-bold">{t('versionControl.title')}</h1>
        <p className="m-0 text-[13px] text-grey">{t('versionControl.subtitle')}</p>
      </header>

      {/* Search on customer name: implemented in user story 159 */}
      <label className="flex w-120 items-center gap-2.5 rounded-small border border-line-grey bg-surface px-3.5 py-2.75">
        <img src={iconSearch} alt="" width={18} height={18} />
        <input
          type="search"
          value={searchTerm}
          onChange={(e) => handleSearchChange(e.target.value)}
          placeholder={t('versionControl.searchPlaceholder')}
          aria-label={t('versionControl.searchAria')}
          className="flex-1 bg-transparent text-[13px] text-anthracite placeholder:text-grey focus:outline-none"
        />
      </label>

      {loading && (
        <div className="rounded-medium border border-line-grey bg-surface px-4 py-6">
          <TruckLoader size="sm" label={t('versionControl.loading')} />
        </div>
      )}

      {error && (
        <div
          role="alert"
          className="flex items-center justify-between gap-4 rounded-medium border border-anthracite bg-surface px-4 py-3.25 text-[13px]"
        >
          <span>{t('versionControl.loadError')}</span>
          <button type="button" className="btn" onClick={() => void fetchPackages()}>
            {t('common.retry')}
          </button>
        </div>
      )}

      {!loading && !error && packages?.length === 0 && (
        <div className="rounded-medium border border-line-grey bg-surface px-4 py-6 text-[13px] text-grey">
          {t('versionControl.empty')}
        </div>
      )}

      {!loading && packages && packages.length > 0 && (
        <div className="overflow-hidden rounded-medium border border-line-grey bg-surface">
          <table className="w-full table-fixed border-collapse text-[13px] text-anthracite">
            <thead className="border-b border-line-grey bg-background">
              <tr>
                <th className={`${CUSTOMER_CELL} ${HEADER_TEXT}`}>{t('versionControl.colCustomer')}</th>
                <th className={`${TYPE_CELL} ${HEADER_TEXT}`}>{t('versionControl.colType')}</th>
                <th className={`${VERSION_CELL} ${HEADER_TEXT}`}>{t('versionControl.colActiveVersion')}</th>
                <th className={`${CHANGE_CELL} ${HEADER_TEXT}`}>{t('versionControl.colLastChange')}</th>
                <th className={`${ACTION_CELL} ${HEADER_TEXT} text-right`}>{t('versionControl.colAction')}</th>
              </tr>
            </thead>
            <tbody>
              {filteredPackages.length === 0 ? (
                <tr>
                  <td colSpan={5} className="py-6 text-center text-[13px] text-grey">
                    {t('versionControl.noMatches')}
                  </td>
                </tr>
              ) : (
                filteredPackages.map((mappingPackage) => {
                  const displayVersion = mappingPackage.activeVersion || mappingPackage.latestVersion
                  const changeDate = mappingPackage.activeUpdatedAt || mappingPackage.createdAt
                  const changeUser = mappingPackage.activeUpdatedBy || mappingPackage.createdBy

                  return (
                    // A company can be listed once per package type (e.g. nouryon inbound + nouryon outbound)
                    <tr
                      key={`${mappingPackage.company}/${mappingPackage.packageType ?? ''}`}
                      className="border-b border-line-grey last:border-b-0"
                    >
                      <td className={`${CUSTOMER_CELL} ${BODY_CELL} truncate font-semibold`}>
                        {mappingPackage.customerName || mappingPackage.company}
                      </td>
                      <td className={`${TYPE_CELL} ${BODY_CELL} truncate`} title={mappingPackage.packageType ?? undefined}>
                        {mappingPackage.packageType || '—'}
                      </td>
                      <td className={`${VERSION_CELL} ${BODY_CELL} font-semibold`}>
                        {displayVersion}
                      </td>
                      <td className={`${CHANGE_CELL} ${BODY_CELL}`}>
                        <div className="flex flex-col gap-0.5">
                          <span>{changeDate ? formatUploadedAt(changeDate) : '—'}</span>
                          {changeUser && (
                            <span className="text-xs text-grey">{t('common.by', { user: changeUser })}</span>
                          )}
                        </div>
                      </td>
                      <td className={`${ACTION_CELL} ${BODY_CELL}`}>
                        {/* Opens the versions of this customer: user story 161 */}
                        <button
                          type="button"
                          className="btn"
                          onClick={() => navigate(`/package-versions/${mappingPackage.company}/${mappingPackage.packageType}`)}
                        >
                          {t('common.view')}
                        </button>
                      </td>
                    </tr>
                  )
                })
              )}
            </tbody>
          </table>
        </div>
      )
      }
    </main >
  )
}