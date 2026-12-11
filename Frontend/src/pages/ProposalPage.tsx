import { useEffect, useRef, useState, type ChangeEvent, type DragEvent } from "react";
import { Link, useNavigate, useParams, useSearchParams } from "react-router-dom";
import { buildApprovalMessage, useProposalStore } from "../stores/proposalStore";
import iconUpload from "../assets/home/icon-upload.svg";
import iconError from "../assets/home/icon-error.svg";
import iconSuccess from "../assets/home/icon-success.svg";
import ApproveProposalDialog from "../components/ApproveProposalDialog";
import { useTranslation } from "../i18n";
import { POLL_INTERVAL_MS } from "../services/proposalOverviewService";
import { EXCEL_ONLY_MESSAGE, isExcelFile } from "../services/proposalService";
import type { StepStatus } from "../types/proposal";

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


type ProposalPageProps = {
  onDownload?: () => void;
  onUpload?: () => void;
  onApprove?: () => void;
  onDelete?: () => void;
};

type ConfidenceProps = {
  value: number | null;
};

const REVIEW_REQUIRED = "REVIEW_REQUIRED";
const IN_REVIEW = "In review";
const AI_CHECKING_REVIEW = "AI_CHECKING_REVIEW";

const thClass =
  "px-3 py-2.5 first:pl-4 last:pr-4 text-left font-bold text-[11px] tracking-[0.06em] uppercase text-grey select-none";
const tdClass = "px-3 py-[13px] first:pl-4 last:pr-4 align-middle text-[13px]";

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

function formatDateOnly(dateStr?: string | null): string {
  if (!dateStr) return "—";
  const parts = dateStr.split("-");
  if (parts.length === 3) {
    return `${parts[2]}/${parts[1]}/${parts[0]}`;
  }
  return dateStr;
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
  onApprove?: () => void,
  onComplete?: (success: boolean, override: boolean) => void,
) {
  const approveProposal = useProposalStore((state) => state.approveProposal);
  const [isOpen, setIsOpen] = useState(false);
  const [isApproving, setIsApproving] = useState(false);
  // True when the analyst approves despite the AI rejection (story IT2627T06-318)
  const [isOverride, setIsOverride] = useState(false);

  function open(override = false) {
    if (onApprove) {
      onApprove();
      return;
    }
    setIsOverride(override);
    setIsOpen(true);
  }

  async function confirm(description: string) {
    if (!company || version === undefined) return;
    setIsApproving(true);
    const success = await approveProposal(company, `v${version}`, description, isOverride);
    setIsApproving(false);
    setIsOpen(false);
    if (onComplete) {
      onComplete(success, isOverride);
    }
  }

  return { isOpen, isApproving, isOverride, open, close: () => setIsOpen(false), confirm };
}

function Confidence({ value }: Readonly<ConfidenceProps>) {
  const { t } = useTranslation();
  if (value === null || value === undefined) {
    return <span className="text-grey text-xs">—</span>;
  }

  // Color-coded certainty: >= 80% anthracite/bold, 50-79% mid-grey, < 50% red accent
  let barColor = "bg-anthracite";
  if (value < 50) {
    barColor = "bg-red";
  } else if (value < 80) {
    barColor = "bg-mid-grey";
  }

  return (
    <div className="flex items-center gap-2" title={t("proposalPage.confidenceTitle", { value })}>
      <span className="font-semibold text-xs tabular-nums w-8">{value}%</span>
      <span className="relative w-16 h-1.5 overflow-hidden rounded-[3px] bg-line-grey">
        <span className={`absolute inset-y-0 left-0 rounded-[3px] ${barColor}`} style={{ width: `${Math.min(100, Math.max(0, value))}%` }} />
      </span>
    </div>
  );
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
  const fileInputRef = useRef<HTMLInputElement>(null);
  const approveMenuRef = useRef<HTMLDivElement>(null);
  const [isApproveMenuOpen, setIsApproveMenuOpen] = useState(false);
  const [showUploadDialog, setShowUploadDialog] = useState(false);
  const [selectedFile, setSelectedFile] = useState<File | null>(null);
  const [fileError, setFileError] = useState<string | null>(null);
  const [showDeleteDialog, setShowDeleteDialog] = useState(false);
  const [deleteConfirmText, setDeleteConfirmText] = useState("");
  const [isDeleting, setIsDeleting] = useState(false);
  const approveDialog = useApproveDialog(
    company,
    proposal?.versie,
    onApprove,
    (success, override) => {
      const approvalMessage = buildApprovalMessage(
        success,
        override,
        success ? null : useProposalStore.getState().actionError,
      );
      void navigate("/", { state: { approvalMessage } });
    }
  );
  const actionError = useProposalStore((state) => state.actionError);

  const [searchTerm, setSearchTerm] = useState("");
  const [filterMissingOnly, setFilterMissingOnly] = useState(false);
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
    const byteCharacters = atob(file.fileContentBase64);
    const byteNumbers = new Array(byteCharacters.length);
    for (let i = 0; i < byteCharacters.length; i++) {
      byteNumbers[i] = byteCharacters.codePointAt(i);
    }
    const byteArray = new Uint8Array(byteNumbers);
    const blob = new Blob([byteArray], {
      type: file.contentType || "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = file.filename || `MProposal-${proposal.klant}_v${proposal.versie}.xlsx`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
  }

  function openDeleteDialog() {
    if (onDelete) {
      onDelete();
      return;
    }
    setDeleteConfirmText("");
    setShowDeleteDialog(true);
  }

  async function handleConfirmDelete() {
    if (!proposal || !company) return;
    setIsDeleting(true);
    const versionStr = `v${proposal.versie}`;
    const success = await deleteProposal(company, versionStr, deleteConfirmText);
    setIsDeleting(false);
    if (success) {
      setShowDeleteDialog(false);
      setDeleteConfirmText("");
      void navigate("/", {
        state: {
          deleteSuccessMessage: `Voorstel voor ${company} (${versionStr}) is succesvol verwijderd.`,
        },
      });
    } else {
      setShowDeleteDialog(false);
    }
  }

  function closeUploadDialog() {
    setShowUploadDialog(false);
    setSelectedFile(null);
    setFileError(null);
  }

  // Only .xlsx files can be selected; anything else is refused before it is sent.
  function chooseFile(file: File | null) {
    if (file && !isExcelFile(file)) {
      setSelectedFile(null);
      setFileError(EXCEL_ONLY_MESSAGE);
      return;
    }
    setFileError(null);
    setSelectedFile(file);
  }

  function handleFileChange(e: ChangeEvent<HTMLInputElement>) {
    chooseFile(e.target.files?.[0] ?? null);
    e.target.value = "";
  }

  function handleDrop(e: DragEvent<HTMLDivElement>) {
    e.preventDefault();
    chooseFile(e.dataTransfer.files[0] ?? null);
  }

  async function handleUpload() {
    if (!selectedFile || !proposal || !company) return;
    setUploadSucceeded(false);
    const succeeded = await uploadProposal(company, `v${proposal.versie}`, selectedFile);
    setUploadSucceeded(succeeded);
    closeUploadDialog();
  }

  if (loading) return <p className="px-8 py-7 text-grey">{t("proposalPage.loading")}</p>;
  if (error) {
    return (
      <main className="flex flex-1 flex-col gap-5 min-h-screen px-8 py-7 bg-background">
        <div role="alert" className="flex items-center gap-3 rounded-small border border-anthracite bg-[#fee2e2] px-4 py-3">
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
  const isContentRejected = proposal.statusCode === "RETURNED" && proposal.aiReview?.decision === "REJECTED";

  const filteredMappings = proposal.mappings.filter((mapping) => {
    if (filterMissingOnly && mapping.bronveld) {
      return false;
    }
    if (!searchTerm.trim()) {
      return true;
    }
    const q = searchTerm.toLowerCase();
    const sourceMatch = (mapping.bronveld || "").toLowerCase().includes(q);
    const targetMatch = (mapping.doelveld || "").toLowerCase().includes(q);
    const commentMatch = (mapping.opmerking || "").toLowerCase().includes(q);
    return sourceMatch || targetMatch || commentMatch;
  });

  return (
    <main className="flex flex-1 flex-col gap-5 min-h-screen px-8 py-7 bg-background">
      {/* Top Header */}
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
            <span
              className={`status ${proposal.status === IN_REVIEW
                ? "status--review"
                : proposal.status === "Klaar om na te kijken"
                  ? "status--ready"
                  : "status--success"
                }`}
            >
              {proposal.statusCode &&
              (proposal.statusCode === "AI_GENERATING" ||
                proposal.statusCode === "READY_FOR_REVIEW" ||
                proposal.statusCode === "IN_REVIEW" ||
                proposal.statusCode === "AI_CHECKING_REVIEW" ||
                proposal.statusCode === "RETURNED")
                ? t(`statuses.${proposal.statusCode}`)
                : proposal.status}
            </span>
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
              disabled={approveDisabledReason !== undefined}
              title={approveDisabledReason}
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
                  onClick={() => setIsApproveMenuOpen((prev) => !prev)}
                >
                  ▾
                </button>
                {isApproveMenuOpen && (
                  <div
                    id="approve-menu"
                    className="absolute right-0 top-full z-30 mt-1 min-w-40 rounded-medium border border-line-grey bg-white p-1 shadow-lg"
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

      {/* Info / Metadata Card Strip */}
      <div className="grid grid-cols-1 sm:grid-cols-2 md:grid-cols-5 gap-3">
        <div className="flex flex-col gap-1 p-3.5 bg-white border border-line-grey rounded-small">
          <span className="text-[11px] font-bold tracking-[0.06em] uppercase text-grey">{t("proposalPage.cardTotalFields")}</span>
          <span className="font-title text-xl font-bold text-anthracite">{totalMappings}</span>
        </div>

        <div className="flex flex-col gap-1 p-3.5 bg-white border border-line-grey rounded-small">
          <span className="text-[11px] font-bold tracking-[0.06em] uppercase text-grey">{t("proposalPage.cardAutoMatched")}</span>
          <span className="font-title text-xl font-bold text-anthracite">
            {matchedCount} <span className="text-xs font-normal text-grey">{t("proposalPage.ofTotal", { total: totalMappings })}</span>
          </span>
        </div>

        <div className="flex flex-col gap-1 p-3.5 bg-white border border-line-grey rounded-small">
          <span className="text-[11px] font-bold tracking-[0.06em] uppercase text-grey">{t("proposalPage.cardReviewRequired")}</span>
          <span className={`font-title text-xl font-bold ${reviewCount > 0 ? "text-red" : "text-anthracite"}`}>
            {reviewCount}
          </span>
        </div>

        <div className="flex flex-col gap-1 p-3.5 bg-white border border-line-grey rounded-small">
          <span className="text-[11px] font-bold tracking-[0.06em] uppercase text-grey">{t("proposalPage.cardLastUpdated")}</span>
          <span className="text-xs font-medium text-anthracite mt-1 truncate" title={proposal.updatedDate || t("proposalPage.notUpdated")}>
            {proposal.updatedDate ? `${formatDateOnly(proposal.updatedDate)} ${proposal.updatedTime ? proposal.updatedTime.slice(0, 5) : ""}` : "—"}
          </span>
          {proposal.createdBy && (
            <span className="text-[11px] text-grey truncate">{t("common.byLabel", { user: proposal.createdBy })}</span>
          )}
        </div>

        <div className="flex flex-col gap-1 p-3.5 bg-white border border-line-grey rounded-small" aria-label={t("proposalPage.cardReview")}>
          <span className="text-[11px] font-bold tracking-[0.06em] uppercase text-grey">{t("proposalPage.cardReview")}</span>
          <StepStatusLine label={t("proposalPage.stepAiReview")} status={proposal.reviewStatus} />
          <StepStatusLine label={t("proposalPage.stepConversion")} status={proposal.conversionStatus} />
        </div>
      </div>

      {/* Error banner when downloading or uploading failed */}
      {actionError && (
        <div role="alert" className="flex items-center gap-3 rounded-small border border-anthracite bg-[#fee2e2] px-4 py-3">
          <img src={iconError} alt="" width={18} height={18} />
          <p className="m-0 text-[13px] font-semibold text-anthracite">{actionError}</p>
        </div>
      )}

      {uploadSucceeded && (
        <output className="flex items-center gap-3 rounded-small border border-anthracite bg-white px-4 py-3">
          <img src={iconSuccess} alt="" width={18} height={18} />
          <p className="m-0 text-[13px] font-semibold">{t("proposalPage.uploadSuccess")}</p>
        </output>
      )}

      {/* Action banner if review is required */}
      {hasReviewFields && (
        <div className="flex items-center gap-2.5 px-3.5 py-2.5 border border-red/40 rounded-small bg-[#fee2e2] text-[13px] text-anthracite">
          <span className="inline-flex justify-center items-center size-4.5 shrink-0 rounded-full bg-red text-white text-[11px] font-bold" aria-hidden="true">
            !
          </span>
          <span>{t("proposalPage.reviewNotice")}</span>
        </div>
      )}

      {/* Rejection notice and findings if proposal was returned / rejected by AI */}
      {(proposal.statusCode === "RETURNED" || proposal.status === "Teruggestuurd") && (
        <div
          role="alert"
          className="flex flex-col gap-3 p-4.5 rounded-small border border-red/40 bg-[#fee2e2] text-anthracite shadow-xs"
        >
          <div className="flex items-start gap-3">
            <img src={iconError} alt="" width={22} height={22} className="mt-0.5 shrink-0" />
            <div className="flex flex-col gap-1 flex-1">
              <h3 className="m-0 text-sm font-bold text-red">
                {t("proposalPage.aiRejectedTitle")}
              </h3>
              <p className="m-0 text-[13px] text-anthracite leading-relaxed">
                {proposal.aiReview?.summary || t("proposalPage.aiRejectedDefaultSummary")}
              </p>
            </div>
          </div>

          {proposal.aiReview?.findings && proposal.aiReview.findings.length > 0 && (
            <div className="flex flex-col gap-2 pt-1 pl-8.5">
              <span className="text-xs font-bold uppercase tracking-wider text-red">
                {t("proposalPage.aiFindingsHeading")}
              </span>
              <ul className="flex flex-col gap-2 m-0 p-0 list-none">
                {proposal.aiReview.findings.map((finding, idx) => (
                  <li
                    key={idx}
                    className="flex items-start gap-2.5 p-2.5 rounded bg-white/80 border border-red/25 text-xs text-anthracite leading-relaxed"
                  >
                    <span className="inline-flex items-center justify-center size-4 rounded-full bg-red text-white text-[10px] font-bold shrink-0 mt-0.5">
                      {idx + 1}
                    </span>
                    <span className="font-medium">{finding}</span>
                  </li>
                ))}
              </ul>
            </div>
          )}
        </div>
      )}

      {/* Table section header & search filter toolbar */}
      <div className="flex flex-wrap items-center justify-between gap-3 pt-2">
        <h2 className="m-0 font-title text-base font-bold">{t("proposalPage.contentHeading")}</h2>

        <div className="flex flex-wrap items-center gap-2">
          {reviewCount > 0 && (
            <button
              type="button"
              className={`text-xs px-2.5 py-1.5 rounded-small font-medium border cursor-pointer transition-colors ${filterMissingOnly
                ? "bg-anthracite text-white border-anthracite"
                : "bg-white text-anthracite border-line-grey hover:bg-background"
                }`}
              onClick={() => setFilterMissingOnly(!filterMissingOnly)}
              aria-pressed={filterMissingOnly}
            >
              {filterMissingOnly ? t("proposalPage.filterShowAll") : t("proposalPage.filterMissingOnly", { count: reviewCount })}
            </button>
          )}

          <input
            type="search"
            placeholder={t("proposalPage.searchPlaceholder")}
            value={searchTerm}
            onChange={(e) => setSearchTerm(e.target.value)}
            className="px-3 py-1.5 text-xs bg-white border border-line-grey rounded-small text-anthracite placeholder:text-mid-grey focus:outline-none focus:border-anthracite w-56 sm:w-64"
            aria-label={t("proposalPage.searchAria")}
          />
        </div>
      </div>

      {/* Data Table */}
      <div className="overflow-x-auto border border-line-grey rounded-medium bg-white">
        <table className="w-full table-fixed border-collapse">
          <colgroup>
            <col className="w-1/4 min-w-[200px]" />
            <col className="w-1/4 min-w-[200px]" />
            <col className="w-40" />
            <col className="w-auto min-w-[220px]" />
          </colgroup>
          <thead className="bg-background border-b border-line-grey">
            <tr>
              <th scope="col" className={thClass}>{t("proposalPage.colSourceField")}</th>
              <th scope="col" className={thClass}>{t("proposalPage.colTargetField")}</th>
              <th scope="col" className={thClass}>{t("proposalPage.colConfidence")}</th>
              <th scope="col" className={thClass}>{t("proposalPage.colComment")}</th>
            </tr>
          </thead>
          <tbody>
            {filteredMappings.length === 0 ? (
              <tr>
                <td colSpan={4} className="px-4 py-8 text-center text-xs text-grey">
                  {t("proposalPage.noMatchingFields")}
                </td>
              </tr>
            ) : (
              filteredMappings.map((mapping) => (
                <tr key={mapping.id} className="border-b border-line-grey last:border-b-0 hover:bg-background/40 transition-colors">
                  <td className={tdClass}>
                    {!mapping.bronveld ? (
                      <span className="status status--required">{REVIEW_REQUIRED}</span>
                    ) : (
                      <code className="font-mono text-xs px-1.5 py-0.5 rounded bg-background border border-line-grey text-anthracite break-all">
                        {mapping.bronveld}
                      </code>
                    )}
                  </td>
                  <td className={tdClass}>
                    <code className="font-mono text-xs text-anthracite font-medium break-all">
                      {mapping.doelveld}
                    </code>
                  </td>
                  <td className={tdClass}>
                    <Confidence value={mapping.zekerheid} />
                  </td>
                  <td className={`${tdClass} text-grey text-xs break-words`}>
                    {mapping.opmerking || "—"}
                  </td>
                </tr>
              ))
            )}
          </tbody>
        </table>
      </div>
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
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-anthracite/45">
          <dialog
            open
            aria-labelledby="upload-dialog-title"
            className="static flex flex-col gap-4 w-140 max-w-[calc(100vw-32px)] m-0 p-7 rounded-large bg-white"
          >
            <h2 id="upload-dialog-title" className="m-0 font-title text-xl font-bold">
              {t("proposalPage.uploadDialogTitle")}
            </h2>

            <div
              className="flex flex-col items-center gap-2 px-5 py-4.5 border border-dashed border-mid-grey rounded-[10px] bg-background"
              onDragOver={(e) => e.preventDefault()}
              onDrop={handleDrop}
            >
              <img src={iconUpload} alt="" width={26} height={26} />
              <span className="text-[13px] font-semibold">{t("proposalPage.uploadDialogDrop")}</span>
              <button type="button" className="btn" onClick={() => fileInputRef.current?.click()}>
                {t("proposalPage.uploadDialogChooseFile")}
              </button>
              {fileError ? (
                <span role="alert" className="text-xs font-semibold text-red">
                  {fileError}
                </span>
              ) : (
                <span className="text-xs text-grey">
                  {selectedFile ? selectedFile.name : t("proposalPage.uploadDialogExcelOnly")}
                </span>
              )}
              <input
                ref={fileInputRef}
                type="file"
                accept=".xlsx"
                className="hidden"
                onChange={handleFileChange}
              />
            </div>

            <div className="flex justify-end gap-2.5">
              <button type="button" className="btn" onClick={closeUploadDialog}>
                {t("common.cancel")}
              </button>
              <button
                type="button"
                className="btn btn--primary"
                onClick={() => void handleUpload()}
                disabled={!selectedFile}
              >
                {t("common.upload")}
              </button>
            </div>
          </dialog>
        </div>
      )}

      {showDeleteDialog && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-anthracite/45">
          <dialog
            open
            aria-labelledby="delete-dialog-title"
            className="static flex flex-col gap-4 w-120 max-w-[calc(100vw-32px)] m-0 p-7 rounded-large bg-[#fef2f2] border border-red/30 shadow-lg"
          >
            <h2 id="delete-dialog-title" className="m-0 font-title text-xl font-bold text-red">
              {t("proposalPage.deleteDialogTitle")}
            </h2>

            <p className="m-0 text-sm text-grey">
              {t("proposalPage.deleteDialogBody")}
            </p>

            <div className="flex flex-col gap-1.5">
              <label htmlFor="delete-check-input" className="text-xs font-semibold text-anthracite">
                {t("proposalPage.deleteDialogPrompt")} <strong>{company || proposal.klant}</strong> {t("proposalPage.deleteDialogConfirmSuffix")}
              </label>
              <input
                id="delete-check-input"
                type="text"
                value={deleteConfirmText}
                onChange={(e) => setDeleteConfirmText(e.target.value)}
                placeholder={company || proposal.klant}
                className="px-3.5 py-2.5 border border-line-grey rounded-small text-sm outline-none focus:border-anthracite"
                disabled={isDeleting}
                autoFocus
              />
            </div>

            <div className="flex justify-end gap-2.5">
              <button
                type="button"
                className="btn"
                onClick={() => {
                  setShowDeleteDialog(false);
                  setDeleteConfirmText("");
                }}
                disabled={isDeleting}
              >
                {t("common.cancel")}
              </button>
              <button
                type="button"
                className="btn btn--danger"
                onClick={() => void handleConfirmDelete()}
                disabled={isDeleting || !deleteConfirmText}
              >
                {isDeleting ? t("proposalPage.deleteDialogDeleting") : t("proposalPage.deleteDialogProceed")}
              </button>
            </div>
          </dialog>
        </div>
      )}
    </main >
  );
}

