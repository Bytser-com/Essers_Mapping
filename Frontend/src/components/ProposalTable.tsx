import { useInRouterContext, useNavigate } from 'react-router-dom'
import { useTranslation } from '../i18n'
import {
  formatUploadedAt,
  proposalPath,
  retryTarget,
  normalizeStatus,
  type AiStatus,
  type Proposal,
  type ProposalStatus,
} from '../services/proposalOverviewService'

type ProposalTableProps = {
  proposals: Proposal[]
  onRetry?: (proposal: Proposal) => void
  retryingIds?: ReadonlySet<string>
}

// All sizes and colours below come from the Figma file "IT-Project Essers",
// frame "01 · Home" → "Lijst – proposals" (node 317:72) and its components.

// Label component variants (Figma "Label": Donker / Grijs / Omlijnd / Stippel).
type LabelStyle = 'dark' | 'grey' | 'outlined' | 'dotted'

const LABEL_STYLES: Record<LabelStyle, string> = {
  dark: 'bg-anthracite text-(--color-on-primary)',
  grey: 'bg-mid-grey text-white',
  outlined: 'border border-anthracite bg-surface text-anthracite',
  dotted: 'border border-dashed border-grey bg-surface text-grey',
}

const STATUS_LABEL_STYLE: Record<ProposalStatus, LabelStyle> = {
  AI_GENERATING: 'outlined',
  READY_FOR_REVIEW: 'dark',
  IN_REVIEW: 'outlined',
  AI_CHECKING_REVIEW: 'outlined',
  RETURNED: 'dotted',
}

// Translated label of a known status; an unknown status is shown as it is
function getStatusLabel(
  status: ProposalStatus | string,
  t: ReturnType<typeof useTranslation>['t'],
): string {
  const norm = normalizeStatus(status)
  if (norm in STATUS_LABEL_STYLE) {
    return t(`statuses.${norm}`)
  }
  return typeof status === 'string' && status.trim() ? status : t('statuses.READY_FOR_REVIEW')
}

function getStatusStyle(status: ProposalStatus | string): LabelStyle {
  const norm = normalizeStatus(status)
  return STATUS_LABEL_STYLE[norm] || 'outlined'
}

// AI status column: "Bezig" grey (with the live dot), "Mislukt" dark
const AI_STATUS_LABEL_STYLE: Record<AiStatus, LabelStyle> = {
  RUNNING: 'grey',
  FAILED: 'dark',
}

// Column widths 220 / 80 / 150 / 170 / 213 / 150 px with a 12 px gap; the row has 16 px
// side padding. Each cell's width includes its padding (border-box).
const FIRST_CELL = 'w-[248px] pl-4 pr-3' // 16 + 220 + 12
const VERSION_CELL = 'w-[92px] pr-3' // 80 + 12
const TYPE_CELL = 'w-[162px] pr-3' // 150 + 12
const DATE_CELL = 'w-[182px] pr-3' // 170 + 12
const STATUS_CELL = 'w-[225px] pr-3' // 213 + 12
const AI_CELL = 'w-[162px] pr-3' // 150 + 12
const ACTION_CELL = 'pr-4 text-right' // rest of the width

const HEADER_TEXT =
  "py-[10px] text-left align-middle font-text text-[11px] font-bold tracking-[0.66px] text-grey"
const BODY_CELL = 'py-[13px] align-middle'

// Status pill; inTransit adds the moving dot while the AI is still working (story 321)
function Label({ style, inTransit = false, children }: { style: LabelStyle; inTransit?: boolean; children: string }) {
  return (
    <span
      className={`inline-flex items-center gap-1.5 rounded-full px-[9px] py-[3px] leading-[normal] font-text text-[12px] font-medium whitespace-nowrap ${LABEL_STYLES[style]} ${inTransit ? 'status-in-transit' : ''}`}
    >
      {inTransit && <span aria-hidden="true" className="status-dot-live" />}
      {children}
    </span>
  )
}

// "—" while the AI has not run or finished without problems
function AiStatusCell({ status }: { status: AiStatus | null }) {
  const { t } = useTranslation()
  if (!status) return <span className="text-[13px] text-grey">—</span>
  return (
    <Label style={AI_STATUS_LABEL_STYLE[status]} inTransit={status === 'RUNNING'}>
      {t(`statuses.ai.${status}`)}
    </Label>
  )
}

// Figma "Knop": Secundair when enabled, Uitgeschakeld when disabled.
const OPEN_BUTTON =
  'rounded-[8px] border border-line-grey bg-surface px-4 py-[10px] text-[14px] leading-[normal] font-semibold text-anthracite hover:bg-background disabled:cursor-not-allowed disabled:border-0 disabled:bg-line-grey disabled:text-mid-grey'

// "Openen" goes to /proposals/<customer>. Inside the app this uses the router (no page
// reload); without a router (e.g. a component test of Home) it is a normal page load.
function OpenButton({ proposal }: { proposal: Proposal }) {
  const { t } = useTranslation()
  const inRouter = useInRouterContext()
  if (inRouter) return <RouterOpenButton proposal={proposal} />
  return (
    <button
      type="button"
      onClick={() => window.location.assign(proposalPath(proposal))}
      className={OPEN_BUTTON}
    >
      {t('common.open')}
    </button>
  )
}

function RouterOpenButton({ proposal }: { proposal: Proposal }) {
  const { t } = useTranslation()
  const navigate = useNavigate()
  return (
    <button
      type="button"
      onClick={() => navigate(proposalPath(proposal))}
      className={OPEN_BUTTON}
    >
      {t('common.open')}
    </button>
  )
}

// Table of proposals on the Proposals page. Only shows data; ProposalOverview loads it.
function ProposalTable({ proposals, onRetry, retryingIds }: Readonly<ProposalTableProps>) {
  const { t } = useTranslation()
  return (
    <div className="overflow-hidden rounded-[12px] border border-line-grey bg-surface">
      <table className="w-full table-fixed border-collapse leading-[normal] font-text text-[13px] text-anthracite">
        <thead className="border-b border-line-grey bg-background">
          <tr>
            <th className={`${FIRST_CELL} ${HEADER_TEXT}`}>{t('proposalOverview.colCustomer')}</th>
            <th className={`${VERSION_CELL} ${HEADER_TEXT}`}>{t('proposalOverview.colVersion')}</th>
            <th className={`${TYPE_CELL} ${HEADER_TEXT}`}>{t('proposalOverview.colType')}</th>
            <th className={`${DATE_CELL} ${HEADER_TEXT}`}>{t('proposalOverview.colUploadedAt')}</th>
            <th className={`${STATUS_CELL} ${HEADER_TEXT}`}>{t('proposalOverview.colStatus')}</th>
            <th className={`${AI_CELL} ${HEADER_TEXT}`}>{t('proposalOverview.colAiStatus')}</th>
            <th className={`${ACTION_CELL} ${HEADER_TEXT} text-right`}>{t('proposalOverview.colAction')}</th>
          </tr>
        </thead>
        <tbody>
          {proposals.map((proposal) => {
            // A failed AI run can be started again from the row (story 155)
            const canRetry = Boolean(onRetry && retryTarget(proposal.status, proposal.ai_status))
            // The id contains "/" (customer/v1/type), which is not allowed in a popover id
            const retryMenuId = `retry-menu-${proposal.id.replace(/[^a-zA-Z0-9-]/g, '-')}`
            return (
            <tr key={proposal.id} className="border-b border-line-grey last:border-b-0">
              <td className={`${FIRST_CELL} ${BODY_CELL} truncate font-semibold`}>{proposal.customer}</td>
              <td className={`${VERSION_CELL} ${BODY_CELL}`}>v{proposal.version}</td>
              <td className={`${TYPE_CELL} ${BODY_CELL} truncate`} title={proposal.proposal_type ?? undefined}>
                {proposal.proposal_type || '—'}
              </td>
              <td className={`${DATE_CELL} ${BODY_CELL} whitespace-nowrap`}>
                {formatUploadedAt(proposal.uploaded_at)}
              </td>
              <td className={`${STATUS_CELL} ${BODY_CELL}`}>
                <Label style={getStatusStyle(proposal.status)}>
                  {getStatusLabel(proposal.status, t)}
                </Label>
              </td>
              <td className={`${AI_CELL} ${BODY_CELL}`}>
                <AiStatusCell status={proposal.ai_status} />
              </td>
              <td className={`${ACTION_CELL} ${BODY_CELL}`}>
                {/* "Openen" with an arrow that opens a small menu (native popover) with "Opnieuw proberen" */}
                <div className={`retry-split flex justify-end ${canRetry ? "[&>button:first-child]:rounded-r-none" : ""}`}>
                  <OpenButton proposal={proposal} />
                  {onRetry && canRetry && (
                    <>
                      <button
                        type="button"
                        className="btn btn--primary rounded-l-none border-l border-(--color-on-primary)/30 px-2"
                        popoverTarget={retryMenuId}
                        disabled={retryingIds?.has(proposal.id) ?? false}
                        aria-label={t('proposalOverview.retryMenuAria')}
                      >
                        ▾
                      </button>
                      <div
                        id={retryMenuId}
                        popover="auto"
                        className="m-0 rounded-medium border border-line-grey bg-surface p-1 shadow-lg"
                      >
                        <button
                          type="button"
                          className="w-full rounded-small px-3 py-2 text-left text-sm font-semibold hover:bg-background"
                          popoverTarget={retryMenuId}
                          popoverTargetAction="hide"
                          onClick={() => onRetry(proposal)}
                        >
                          {t('common.retry')}
                        </button>
                      </div>
                    </>
                  )}
                </div>
              </td>
            </tr>
            )
          })}
        </tbody>
      </table>
    </div>
  )
}

export default ProposalTable
