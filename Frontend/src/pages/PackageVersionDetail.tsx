import { Fragment, useEffect, useState } from 'react'
import { Link, useParams } from 'react-router-dom'
import { useMappingPackageStore } from '../stores/mappingPackageStore'
import TruckLoader from '../components/TruckLoader'
import { formatUploadedAt } from '../services/proposalOverviewService'
import { useTranslation } from '../i18n'

// Column widths 240 / 423 / 423 px with a 12 px gap; the row has 16 px side padding
// (Figma "09 · Versie bekijken" → "Lijst – wijzigingen"). Each cell's width includes its padding.
const MAPPING_CELL = 'w-[268px] pl-4 pr-3' // 16 + 240 + 12
const OLD_VALUE_CELL = 'w-[435px] pr-3' // 423 + 12
const NEW_VALUE_CELL = 'pr-4' // rest of the width 

const HEADER_TEXT = 'py-2.5 text-left align-middle text-[11px] font-bold tracking-[0.66px] text-grey'
const BODY_CELL = 'py-[13px] align-middle break-words'
const MESSAGE_BOX = 'rounded-medium border border-line-grey bg-surface px-4 py-6 text-[13px] text-grey'
const EMPTY = '—'

// Highlight colours as on GitHub: removed red, added green
const REMOVED_HIGHLIGHT = 'rounded-small bg-[#ffcecb] px-0.5 text-anthracite box-decoration-clone'
const ADDED_HIGHLIGHT = 'rounded-small bg-[#abf2bc] px-0.5 text-anthracite box-decoration-clone'

// Lets a long path wrap after a "/" using HTML <wbr> without invisible Unicode characters
function wrappablePath(path: string) {
    const parts = path.split('/')
    return parts.map((part, index) => (
        <Fragment key={`${index}-${part}`}>
            {index > 0 && (
                <>
                    /<wbr />
                </>
            )}
            {part}
        </Fragment>
    ))
}

// "v4" → "4"
function versionNumber(version: string) {
    return version.replace(/^v/i, '')
}

// Version history of the package, names encoded for the URL
function versionsPath(company: string, packageType: string) {
    return `/package-versions/${encodeURIComponent(company)}/${encodeURIComponent(packageType)}`
}

// "Goedgekeurd door Analist B op 11/10/2026 om 14:32"; parts without data are left out
function approvedText(
    createdBy: string | null,
    createdAt: string | null,
    t: ReturnType<typeof useTranslation>['t'],
    language: 'nl' | 'en',
) {
    const by = createdBy ? t('packageVersionDetail.approvedBy', { user: createdBy }) : ''
    const formattedDate = createdAt
        ? formatUploadedAt(createdAt).replace(' ', language === 'nl' ? ' om ' : ' at ')
        : ''
    const on = formattedDate ? t('packageVersionDetail.approvedOn', { date: formattedDate }) : ''
    return by || on ? `${t('packageVersionDetail.approvedPrefix')}${by}${on}` : null
}

// Number of characters two values share at the start and at the end; what is in between differs
function sharedCharacters(text: string, other: string) {
    let start = 0
    while (start < text.length && start < other.length && text[start] === other[start]) {
        start++
    }
    let end = 0
    const maxEnd = Math.min(text.length, other.length) - start
    while (end < maxEnd && text.at(-1 - end) === other.at(-1 - end)) {
        end++
    }
    return { start, end }
}

// A path with the characters that differ from the other version highlighted; wraps after a "/"
function HighlightedPath({ path, otherPath, highlight }: Readonly<{ path: string; otherPath: string | null; highlight: string }>) {
    // Without a value in the other version the whole path is new or removed
    const { start, end } = otherPath ? sharedCharacters(path, otherPath) : { start: 0, end: 0 }
    const changed = path.slice(start, path.length - end)

    return (
        <>
            {wrappablePath(path.slice(0, start))}
            {changed && <mark className={highlight}>{wrappablePath(changed)}</mark>}
            {wrappablePath(path.slice(path.length - end))}
        </>
    )
}

// One version of a mapping package with its changes compared to the previous version (Figma "09 · Versie bekijken")
export default function PackageVersionDetail() {
    const { t, language } = useTranslation()
    const { company = '', packageType = '', version = '' } = useParams()
    const detail = useMappingPackageStore((state) => state.versionDetail)
    const loading = useMappingPackageStore((state) => state.versionDetailLoading)
    const error = useMappingPackageStore((state) => state.versionDetailError)
    const fetchVersionDetail = useMappingPackageStore((state) => state.fetchVersionDetail)
    const [showActivateDialog, setShowActivateDialog] = useState(false);
    const [isActivating, setIsActivating] = useState(false);
    const activatePackage = useMappingPackageStore((state) => state.setActivePackage);
    const activateError = useMappingPackageStore((state) => state.activateError)
    const [activatedVersion, setActivatedVersion] = useState<string | null>(null)

    useEffect(() => {
        if (company && packageType && version) {
            void fetchVersionDetail(company, packageType, version)
        }
    }, [company, packageType, version, fetchVersionDetail])

    const approved = detail ? approvedText(detail.createdBy, detail.createdAt, t, language) : null
    const previousVersion = detail?.previousVersion ?? null
    const isFirstVersion = detail !== null && previousVersion === null
    const hasChanges = (detail?.changes.length ?? 0) > 0

    function openActivateDialog() {
        setActivatedVersion(null)
        setShowActivateDialog(true)
    }

    async function handleConfirmActivate() {
        if (!company || !version || !packageType) return;
        setIsActivating(true);
        const success = await activatePackage(company, packageType, version);
        setIsActivating(false);
        setShowActivateDialog(false)
        setActivatedVersion(success ? version : null)
    }

    return (
        <main className="flex flex-col gap-4 px-8 py-7">
            <header className="flex flex-col gap-1.5">
                <nav className="flex gap-2 text-xs text-grey">
                    <Link to="/version-control" className="hover:underline">
                        Version Control
                    </Link>
                    <span>/</span>
                    <Link to={versionsPath(company, packageType)} className="hover:underline">
                        {company}
                    </Link>
                    <span>/</span>
                    <span>{t('packageVersionDetail.versionTitle', { num: versionNumber(version) })}</span>
                </nav>

                <div className="flex items-center gap-3">
                    <h1 className="m-0 font-title text-2xl font-bold">{t('packageVersionDetail.versionTitle', { num: versionNumber(version) })}</h1>
                    {detail?.isActive && <span className="status status--success">{t('common.active')}</span>}
                    <button
                        type="button"
                        className="btn btn--primary ml-auto"
                        disabled={!detail || detail.isActive || isActivating}
                        onClick={openActivateDialog}
                    >
                        {t('packageVersionDetail.activate')}
                    </button>
                </div>

                {approved && <p className="m-0 text-[13px] text-grey">{approved}</p>}
            </header>

            {activatedVersion === version && (
                <output className="rounded-medium border border-line-grey bg-surface px-4 py-3.25 text-[13px]">
                    {t('packageVersionDetail.activatedNotice', { num: versionNumber(version) })}
                </output>
            )}

            {activateError && (
                <div role="alert" className="rounded-medium border border-red bg-surface px-4 py-3.25 text-[13px] text-red">
                    {t('packageVersionDetail.activateError')}
                </div>
            )}

            {loading && (
                <div className={MESSAGE_BOX}>
                    <TruckLoader size="sm" label={t('packageVersionDetail.loading')} />
                </div>
            )}

            {error && (
                <div
                    role="alert"
                    className="flex items-center justify-between gap-4 rounded-medium border border-anthracite bg-surface px-4 py-3.25 text-[13px]"
                >
                    <span>{t('packageVersionDetail.loadError')}</span>
                    <button
                        type="button"
                        className="btn"
                        onClick={() => company && packageType && version && void fetchVersionDetail(company, packageType, version)}
                    >
                        {t('common.retry')}
                    </button>
                </div>
            )}

            {!loading && !error && detail && (
                <>
                    <section className="rounded-medium border border-line-grey bg-surface px-4 py-3.5">
                        <p className="m-0 text-xs text-grey">{t('packageVersionDetail.descriptionHeading')}</p>
                        <p className="m-0 mt-1.5 whitespace-normal wrap-break-word text-[13px] text-anthracite">
                            {detail.description || EMPTY}
                        </p>
                    </section>

                    {isFirstVersion && (
                        <div className={MESSAGE_BOX}>{t('packageVersionDetail.firstVersionEmpty')}</div>
                    )}

                    {!isFirstVersion && !hasChanges && (
                        <div className={MESSAGE_BOX}>{t('packageVersionDetail.noChanges', { num: versionNumber(previousVersion ?? '') })}</div>
                    )}

                    {!isFirstVersion && hasChanges && (
                        <h2 className="m-0 font-title text-base font-bold">
                            {t('packageVersionDetail.changesHeading', { num: versionNumber(previousVersion ?? '') })}
                        </h2>
                    )}

                    {hasChanges && (
                        <div className="overflow-hidden rounded-medium border border-line-grey bg-surface">
                            <table className="w-full table-fixed border-collapse text-[13px] text-anthracite">
                                <thead className="border-b border-line-grey bg-background">
                                    <tr>
                                        <th className={`${MAPPING_CELL} ${HEADER_TEXT}`}>{t('packageVersionDetail.colMapping')}</th>
                                        <th className={`${OLD_VALUE_CELL} ${HEADER_TEXT}`}>{t('packageVersionDetail.colOldValue')}</th>
                                        <th className={`${NEW_VALUE_CELL} ${HEADER_TEXT}`}>{t('packageVersionDetail.colNewValue')}</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    {detail.changes.map((change) => (
                                        <tr key={change.mapping} className="border-b border-line-grey last:border-b-0">
                                            <td className={`${MAPPING_CELL} ${BODY_CELL} font-semibold`}>{wrappablePath(change.mapping)}</td>
                                            <td className={`${OLD_VALUE_CELL} ${BODY_CELL}`}>
                                                {change.oldValue ? (
                                                    <HighlightedPath path={change.oldValue} otherPath={change.newValue} highlight={REMOVED_HIGHLIGHT} />
                                                ) : (
                                                    EMPTY
                                                )}
                                            </td>
                                            <td className={`${NEW_VALUE_CELL} ${BODY_CELL}`}>
                                                {change.newValue ? (
                                                    <HighlightedPath path={change.newValue} otherPath={change.oldValue} highlight={ADDED_HIGHLIGHT} />
                                                ) : (
                                                    EMPTY
                                                )}
                                            </td>
                                        </tr>
                                    ))}
                                </tbody>
                            </table>
                        </div>
                    )}
                </>
            )}

            {showActivateDialog && (
                <div className="dialog-backdrop-enter fixed inset-0 z-50 flex items-center justify-center bg-anthracite/45">
                    <dialog
                        open
                        aria-labelledby="activate-dialog-title"
                        className="dialog-panel-enter static flex flex-col gap-4 w-120 max-w-[calc(100vw-32px)] m-0 p-7 rounded-large bg-surface border border-line-grey shadow-lg"
                    >
                        <h2 id="activate-dialog-title" className="m-0 font-title text-xl font-bold text-anthracite">
                            {t('packageVersionDetail.activateDialogTitle', { num: versionNumber(version) })}
                        </h2>

                        <p className="m-0 text-sm text-grey">
                            {t('packageVersionDetail.activateDialogBody', { num: versionNumber(version) })}
                        </p>

                        <div className="flex justify-end gap-2.5">
                            <button
                                type="button"
                                className="btn"
                                onClick={() => setShowActivateDialog(false)}
                                disabled={isActivating}
                            >
                                {t('common.cancel')}
                            </button>
                            <button
                                type="button"
                                className="btn btn--primary"
                                onClick={() => void handleConfirmActivate()}
                                disabled={isActivating}
                            >
                                {isActivating ? t('packageVersionDetail.activating') : t('packageVersionDetail.activate')}
                            </button>
                        </div>
                    </dialog>
                </div>
            )}
        </main>
    )
}