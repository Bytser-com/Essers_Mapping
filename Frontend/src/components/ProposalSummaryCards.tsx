import { useTranslation } from "../i18n";
import type { Proposal, StepStatus } from "../types/proposal";

// One line of the REVIEW card; a failed step is red so it stands out (story IT2627T06-63)
function StepStatusLine({ label, status }: Readonly<{ label: string; status?: StepStatus | undefined }>) {
  const { t } = useTranslation();
  const value = status ?? "NOT_RUN";
  return (
    <span className="text-xs text-anthracite">
      {label}:{" "}
      <span className={`font-semibold ${value === "FAILED" ? "text-red" : "text-anthracite"}`}>
        {t(`statuses.step.${value}`)}
      </span>
    </span>
  );
}

// "2026-12-11" → "11/12/2026"; any other text is shown as it is
function formatDateOnly(dateStr?: string | null): string {
  if (!dateStr) return "—";
  const parts = dateStr.split("-");
  if (parts.length === 3) {
    return `${parts[2]}/${parts[1]}/${parts[0]}`;
  }
  return dateStr;
}

type ProposalSummaryCardsProps = {
  proposal: Proposal;
  totalMappings: number;
  matchedCount: number;
  reviewCount: number;
};

// Row of cards at the top of the proposal page: number of fields, how many the AI matched,
// how many still need a source field, the last change and the REVIEW card (AI review + conversion)
export default function ProposalSummaryCards({ proposal, totalMappings, matchedCount, reviewCount }: Readonly<ProposalSummaryCardsProps>) {
  const { t } = useTranslation();
  return (
    <div className="grid grid-cols-1 sm:grid-cols-2 md:grid-cols-5 gap-3">
      <div className="flex flex-col gap-1 p-3.5 bg-surface border border-line-grey rounded-small">
        <span className="text-[11px] font-bold tracking-[0.06em] uppercase text-grey">{t("proposalPage.cardTotalFields")}</span>
        <span className="font-title text-xl font-bold text-anthracite">{totalMappings}</span>
      </div>

      <div className="flex flex-col gap-1 p-3.5 bg-surface border border-line-grey rounded-small">
        <span className="text-[11px] font-bold tracking-[0.06em] uppercase text-grey">{t("proposalPage.cardAutoMatched")}</span>
        <span className="font-title text-xl font-bold text-anthracite">
          {matchedCount} <span className="text-xs font-normal text-grey">{t("proposalPage.ofTotal", { total: totalMappings })}</span>
        </span>
      </div>

      <div className="flex flex-col gap-1 p-3.5 bg-surface border border-line-grey rounded-small">
        <span className="text-[11px] font-bold tracking-[0.06em] uppercase text-grey">{t("proposalPage.cardReviewRequired")}</span>
        <span className={`font-title text-xl font-bold ${reviewCount > 0 ? "text-red" : "text-anthracite"}`}>
          {reviewCount}
        </span>
      </div>

      <div className="flex flex-col gap-1 p-3.5 bg-surface border border-line-grey rounded-small">
        <span className="text-[11px] font-bold tracking-[0.06em] uppercase text-grey">{t("proposalPage.cardLastUpdated")}</span>
        <span className="text-xs font-medium text-anthracite mt-1 truncate" title={proposal.updatedDate || t("proposalPage.notUpdated")}>
          {proposal.updatedDate ? `${formatDateOnly(proposal.updatedDate)} ${proposal.updatedTime ? proposal.updatedTime.slice(0, 5) : ""}` : "—"}
        </span>
        {proposal.createdBy && (
          <span className="text-[11px] text-grey truncate">{t("common.byLabel", { user: proposal.createdBy })}</span>
        )}
      </div>

      <div className="flex flex-col gap-1 p-3.5 bg-surface border border-line-grey rounded-small" aria-label={t("proposalPage.cardReview")}>
        <span className="text-[11px] font-bold tracking-[0.06em] uppercase text-grey">{t("proposalPage.cardReview")}</span>
        <StepStatusLine label={t("proposalPage.stepAiReview")} status={proposal.reviewStatus} />
        <StepStatusLine label={t("proposalPage.stepConversion")} status={proposal.conversionStatus} />
      </div>
    </div>
  );
}
