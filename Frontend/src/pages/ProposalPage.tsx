import { useEffect, useRef, useState } from "react";
import { Link, useNavigate, useParams, useSearchParams } from "react-router-dom";
import { buildApprovalKey, useProposalStore } from "../stores/proposalStore";
import iconError from "../assets/home/icon-error.svg";
import iconSuccess from "../assets/home/icon-success.svg";
import ApproveProposalDialog from "../components/ApproveProposalDialog";
import DeleteProposalDialog from "../components/DeleteProposalDialog";
import ProposalMappingTable from "../components/ProposalMappingTable";
import ProposalSummaryCards from "../components/ProposalSummaryCards";
import UploadExcelDialog from "../components/UploadExcelDialog";
import TruckLoader from "../components/TruckLoader";
import { useTranslation } from "../i18n";
import AiRejectionNotice from "../components/AiRejectionNotice";
import { POLL_INTERVAL_MS } from "../services/proposalOverviewService";
import type { Proposal } from "../types/proposal";

type ProposalPageProps = {
  onDownload?: () => void;
  onUpload?: () => void;
  onApprove?: () => void;
  onDelete?: () => void;
};

// Status codes and their older Dutch labels; both are checked because older proposals only have the label
const IN_REVIEW = "In review";
const AI_CHECKING_REVIEW = "AI_CHECKING_REVIEW";
const RETURNED = "RETURNED";
const RETURNED_LABEL = "Teruggestuurd";
const READY_LABEL = "Klaar om na te kijken";
// Status codes with a translated label (statuses.* in the i18n files); others show the label as it is
const TRANSLATED_STATUS_CODES = ["AI_GENERATING", "READY_FOR_REVIEW", "IN_REVIEW", "AI_CHECKING_REVIEW", "RETURNED"] as const;
type TranslatedStatusCode = (typeof TRANSLATED_STATUS_CODES)[number];

function isTranslatedStatusCode(code: string | undefined): code is TranslatedStatusCode {
  return TRANSLATED_STATUS_CODES.some((known) => known === code);
}

// Used when the API does not say which type the downloaded file is
const EXCEL_CONTENT_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

// Style of the status badge next to the title
function statusBadgeClass(proposal: Proposal): string {
  if (proposal.statusCode === "IN_REVIEW" || proposal.status === IN_REVIEW) return "status--review";
  if (proposal.statusCode === "READY_FOR_REVIEW" || proposal.status === READY_LABEL) return "status--ready";
  return "status--success";
}

function statusLabel(proposal: Proposal, t: ReturnType<typeof useTranslation>["t"]): string {
  const code = proposal.statusCode;
  return isTranslatedStatusCode(code) ? t(`statuses.${code}`) : proposal.status;
}

// The API sends the Excel as base64; turn it into a file and let the browser save it
function saveBase64File(base64: string, contentType: string, filename: string) {
  const bytes = Uint8Array.from(atob(base64), (char) => char.codePointAt(0) ?? 0);
  const url = URL.createObjectURL(new Blob([bytes], { type: contentType }));
  const link = document.createElement("a");
  link.href = url;
  link.download = filename;
  document.body.appendChild(link);
  link.click();
  link.remove();
  URL.revokeObjectURL(url);
}

function formatUploadDate(isoDate: string, language: "nl" | "en"): string {
  const date = new Date(isoDate);
  if (Number.isNaN(date.getTime())) {
    return "—";
  }
  const day = String(date.getDate()).padStart(2, "0");
  const month = String(date.getMonth() + 1).padStart(2, "0");
  const hours = String(date.getHours()).padStart(2, "0");
  const minutes = String(date.getMinutes()).padStart(2, "0");

  const connector = language === "nl" ? "om" : "at";
  return `${day}/${month}/${date.getFullYear()} ${connector} ${hours}:${minutes}`;
}

/** Why "Goedkeuren" is disabled, or undefined when the proposal can be approved. */
function getApproveDisabledReason(
  t: ReturnType<typeof useTranslation>["t"],
  status?: string,
  statusCode?: string,
): string | undefined {
  const isAiChecking = statusCode === AI_CHECKING_REVIEW || status === "AI-controle bezig";
  if (isAiChecking) {
    return t("proposalPage.approveDisabledAiChecking");
  }
  const isInReview = status === IN_REVIEW || status?.toLowerCase() === "in review" || statusCode === "IN_REVIEW";
  if (!isInReview) {
    return t("proposalPage.approveDisabledNotInReview");
  }
  return undefined;
}

/**
 * State of the "Proposal goedkeuren?" dialog (story IT2627T06-185), kept out of the page
 * component so the page stays readable.
 */
function useApproveDialog(
  company: string | undefined,
  version: number | undefined,
  proposalType: string | null | undefined,
  onApprove?: () => void,
  onSubmitted?: () => void,
) {
  const approveProposal = useProposalStore((state) => state.approveProposal);
  const approvingKeys = useProposalStore((state) => state.approvingKeys);
  const [isOpen, setIsOpen] = useState(false);
  // True when the analyst approves despite the AI rejection (story IT2627T06-318)
  const [isOverride, setIsOverride] = useState(false);

  const isApproving = Boolean(
    company &&
      version !== undefined &&
      approvingKeys.includes(buildApprovalKey(company, `v${version}`, proposalType ?? "")),
  );

  function open(override = false) {
    if (isApproving) return;
    if (onApprove) {
      onApprove();
      return;
    }
    setIsOverride(override);
    setIsOpen(true);
  }

  function confirm(description: string) {
    if (!company || version === undefined || isApproving) return;
    setIsOpen(false);
    // Run the AI review/conversion in the background and redirect immediately;
    // ApprovalToast notifies the analyst when the AI accepts or rejects.
    void approveProposal(company, `v${version}`, description, isOverride);
    if (onSubmitted) {
      onSubmitted();
    }
  }

  return { isOpen, isApproving, isOverride, open, close: () => setIsOpen(false), confirm };
}

export default function ProposalPage({ onDownload, onUpload, onApprove, onDelete }: Readonly<ProposalPageProps>) {
  const { t, language } = useTranslation();
  const navigate = useNavigate();
  const { company } = useParams();
  const [searchParams] = useSearchParams();
  const proposalTypeParam = searchParams.get("proposalType") || undefined;
  const proposal = useProposalStore((state) => state.proposal);
  const loading = useProposalStore((state) => state.loading);
  const error = useProposalStore((state) => state.error);
  const fetchProposal = useProposalStore((state) => state.fetchProposal);
  const refreshProposal = useProposalStore((state) => state.refreshProposal);
  const downloadProposal = useProposalStore((state) => state.downloadProposal);
  const uploadProposal = useProposalStore((state) => state.uploadProposal);
  const deleteProposal = useProposalStore((state) => state.deleteProposal);
  const approveMenuRef = useRef<HTMLDivElement>(null);
  const [isApproveMenuOpen, setIsApproveMenuOpen] = useState(false);
  const [showUploadDialog, setShowUploadDialog] = useState(false);
  const [showDeleteDialog, setShowDeleteDialog] = useState(false);
  const [isDeleting, setIsDeleting] = useState(false);
  const approveDialog = useApproveDialog(
    company,
    proposal?.versie,
    proposal?.proposalType,
    onApprove,
    () => {
      void navigate("/");
    }
  );
  const actionError = useProposalStore((state) => state.actionError);

  const [uploadSucceeded, setUploadSucceeded] = useState(false);

  useEffect(() => {
    if (!isApproveMenuOpen) return;
    function handleKeyDown(e: KeyboardEvent) {
      if (e.key === "Escape") {
        setIsApproveMenuOpen(false);
      }
    }
    function handlePointerDown(e: MouseEvent) {
      if (approveMenuRef.current && !approveMenuRef.current.contains(e.target as Node)) {
        setIsApproveMenuOpen(false);
      }
    }
    document.addEventListener("keydown", handleKeyDown);
    document.addEventListener("mousedown", handlePointerDown);
    return () => {
      document.removeEventListener("keydown", handleKeyDown);
      document.removeEventListener("mousedown", handlePointerDown);
    };
  }, [isApproveMenuOpen]);

  useEffect(() => {
    if (company) {
      if (proposalTypeParam) {
        void fetchProposal(company, proposalTypeParam);
      } else {
        void fetchProposal(company);
      }
    }
  }, [company, proposalTypeParam, fetchProposal]);

  // While the AI review or the conversion is "Bezig", refresh quietly so the REVIEW card updates by itself
  const stepRunning = proposal?.reviewStatus === "RUNNING" || proposal?.conversionStatus === "RUNNING";
  useEffect(() => {
    if (!company || !stepRunning) return;
    const timer = setTimeout(() => {
      if (proposalTypeParam) {
        void refreshProposal(company, proposalTypeParam);
      } else {
        void refreshProposal(company);
      }
    }, POLL_INTERVAL_MS);
    return () => clearTimeout(timer);
  }, [company, proposalTypeParam, stepRunning, proposal, refreshProposal]);

  async function handleDownload() {
    if (onDownload) {
      onDownload();
      return;
    }
    if (!proposal || !company) return;

    const file = await downloadProposal(company, `v${proposal.versie}`);
    if (!file?.fileContentBase64) return;
    saveBase64File(
      file.fileContentBase64,
      file.contentType || EXCEL_CONTENT_TYPE,
      file.filename || `MProposal-${proposal.klant}_v${proposal.versie}.xlsx`,
    );
  }

  function openDeleteDialog() {
    if (onDelete) {
      onDelete();
      return;
    }
    setShowDeleteDialog(true);
  }

  async function handleConfirmDelete(typedName: string) {
    if (!proposal || !company) return;
    setIsDeleting(true);
    const versionStr = `v${proposal.versie}`;
    const success = await deleteProposal(company, versionStr, typedName);
    setIsDeleting(false);
    if (success) {
      setShowDeleteDialog(false);
      void navigate("/", {
        state: {
          deleteSuccessMessage: t("approvalMessages.deleteSuccess", { company, version: versionStr }),
        },
      });
    } else {
      setShowDeleteDialog(false);
    }
  }

  async function handleUpload(file: File) {
    if (!proposal || !company) return;
    setUploadSucceeded(false);
    const succeeded = await uploadProposal(company, `v${proposal.versie}`, file);
    setUploadSucceeded(succeeded);
    setShowUploadDialog(false);
  }

  if (loading) {
    return (
      <div className="flex min-h-[60vh] items-center justify-center px-8 py-7">
        <TruckLoader size="sm" label={t("proposalPage.loading")} />
      </div>
    );
  }
  if (error) {
    return (
      <main className="flex flex-1 flex-col gap-5 min-h-screen px-8 py-7 bg-background">
        <div role="alert" className="flex items-center gap-3 rounded-small border border-anthracite bg-red-light px-4 py-3">
          <img src={iconError} alt="" width={18} height={18} />
          <p className="m-0 text-[13px] font-semibold text-anthracite">{error}</p>
        </div>
      </main>
    );
  }
  if (!proposal) return null;

  const totalMappings = proposal.mappings.length;
  const reviewCount = proposal.mappings.filter((m) => !m.bronveld).length;
  const matchedCount = totalMappings - reviewCount;
  const hasReviewFields = reviewCount > 0;
  const approveDisabledReason = getApproveDisabledReason(t, proposal.status, proposal.statusCode);
  // Rejected by the AI on content (not a technical failure): the analyst may override (story 318)
  const isReturned = proposal.statusCode === RETURNED || proposal.status === RETURNED_LABEL;
  const isContentRejected = proposal.statusCode === RETURNED && proposal.aiReview?.decision === "REJECTED";

  return (
    <main className="flex flex-1 flex-col gap-5 min-h-screen px-8 py-7 bg-background">
      {/* Breadcrumb, title with status, upload info and the actions */}
      <header className="flex flex-wrap items-end justify-between gap-4">
        <div className="flex flex-1 min-w-[280px] flex-col gap-1.5">
          <nav className="flex items-center gap-2 text-xs text-grey" aria-label={t("proposalPage.breadcrumbAria")}>
            <Link to="/" className="text-grey hover:underline">
              {t("common.home")}
            </Link>
            <span>/</span>
            <span>{proposal.klant}</span>
          </nav>

          <div className="flex flex-wrap items-center gap-3">
            <h1 className="m-0 font-title text-2xl font-bold">
              {proposal.klant} · v{proposal.versie} · {proposal.proposalType}
            </h1>
            <span className={`status ${statusBadgeClass(proposal)}`}>{statusLabel(proposal, t)}</span>
          </div>

          <p className="m-0 text-[13px] text-grey">
            {proposal.createdBy
              ? t("proposalPage.uploadedOnBy", {
                  date: formatUploadDate(proposal.geupload, language),
                  user: proposal.createdBy,
                })
              : t("proposalPage.uploadedOn", {
                  date: formatUploadDate(proposal.geupload, language),
                })}
          </p>
        </div>

        <div className="flex items-center gap-2.5">
          <button type="button" className="btn" onClick={handleDownload} title={t("proposalPage.downloadTitle")}>
            {t("proposalPage.downloadExcel")}
          </button>
          <button type="button" className="btn" onClick={() => { onUpload?.(); setShowUploadDialog(true); }}>
            {t("proposalPage.uploadUpdatedExcel")}
          </button>
          <div ref={approveMenuRef} className="relative flex">
            <button
              type="button"
              className={`btn btn--primary ${isContentRejected ? "rounded-r-none" : ""}`}
              onClick={() => approveDialog.open()}
              disabled={approveDisabledReason !== undefined || approveDialog.isApproving}
              title={
                approveDisabledReason ??
                (approveDialog.isApproving ? t("approvalMessages.inProgressTitle") : undefined)
              }
            >
              {t("proposalPage.approve")}
            </button>
            {isContentRejected && (
              <>
                <button
                  type="button"
                  className="btn rounded-l-none border-l-0 px-2.5 text-anthracite"
                  aria-label={t("proposalPage.moreApproveOptions")}
                  aria-expanded={isApproveMenuOpen}
                  aria-haspopup="menu"
                  aria-controls="approve-menu"
                  disabled={approveDialog.isApproving}
                  onClick={() => setIsApproveMenuOpen((prev) => !prev)}
                >
                  ▾
                </button>
                {isApproveMenuOpen && (
                  <div
                    id="approve-menu"
                    className="absolute right-0 top-full z-30 mt-1 min-w-40 rounded-medium border border-line-grey bg-surface p-1 shadow-lg"
                  >
                    <button
                      type="button"
                      className="w-full cursor-pointer rounded-small px-3 py-2 text-left text-sm font-medium text-red hover:bg-red-light/60"
                      onClick={() => {
                        setIsApproveMenuOpen(false);
                        approveDialog.open(true);
                      }}
                    >
                      {t("proposalPage.override")}
                    </button>
                  </div>
                )}
              </>
            )}
          </div>
          <button
            type="button"
            className="btn btn--danger"
            onClick={openDeleteDialog}
            title={t("proposalPage.deleteTitle")}
          >
            {t("common.delete")}
          </button>
        </div>
      </header>

      <ProposalSummaryCards proposal={proposal} totalMappings={totalMappings} matchedCount={matchedCount} reviewCount={reviewCount} />

      {/* Error banner when downloading or uploading failed */}
      {actionError && (
        <div role="alert" className="flex items-center gap-3 rounded-small border border-anthracite bg-red-light px-4 py-3">
          <img src={iconError} alt="" width={18} height={18} />
          <p className="m-0 text-[13px] font-semibold text-anthracite">{actionError}</p>
        </div>
      )}

      {uploadSucceeded && (
        <output className="flex items-center gap-3 rounded-small border border-anthracite bg-surface px-4 py-3">
          <img src={iconSuccess} alt="" width={18} height={18} />
          <p className="m-0 text-[13px] font-semibold">{t("proposalPage.uploadSuccess")}</p>
        </output>
      )}

      {/* Action banner if review is required */}
      {hasReviewFields && (
        <div className="flex items-center gap-2.5 px-3.5 py-2.5 border border-red/40 rounded-small bg-red-light text-[13px] text-anthracite">
          <span className="inline-flex justify-center items-center size-4.5 shrink-0 rounded-full bg-red text-white text-[11px] font-bold" aria-hidden="true">
            !
          </span>
          <span>{t("proposalPage.reviewNotice")}</span>
        </div>
      )}

      {/* Rejection notice and findings if proposal was returned / rejected by AI */}
      {isReturned && (
        <AiRejectionNotice aiReview={proposal.aiReview} />
      )}

      <ProposalMappingTable mappings={proposal.mappings} reviewCount={reviewCount} />
      {approveDialog.isOpen && (
        <ApproveProposalDialog
          customer={proposal.klant}
          version={proposal.versie}
          override={approveDialog.isOverride}
          isSubmitting={approveDialog.isApproving}
          onCancel={approveDialog.close}
          onConfirm={(description) => void approveDialog.confirm(description)}
        />
      )}
      {showUploadDialog && (
        <UploadExcelDialog onCancel={() => setShowUploadDialog(false)} onUpload={(file) => void handleUpload(file)} />
      )}
      {showDeleteDialog && (
        <DeleteProposalDialog
          confirmName={company || proposal.klant}
          isDeleting={isDeleting}
          onCancel={() => setShowDeleteDialog(false)}
          onConfirm={(typedName) => void handleConfirmDelete(typedName)}
        />
      )}
    </main>
  );
}

