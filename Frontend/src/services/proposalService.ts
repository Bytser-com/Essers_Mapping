import { t } from "../i18n";
import type { Proposal } from "../types/proposal";
import { authFetch } from "./authFetch";
import { toStepStatus } from "./stepStatus";

export const VERSION_CONTROL_API = import.meta.env.VITE_VERSION_CONTROL_API || "/api/version-control";
export const CONVERTER_API = import.meta.env.VITE_CONVERTER_API || "/api/converter";

export type CompanyProposalOverviewDto = {
  company: string;
  latestVersion: string;
  filename?: string | null;
  fullPath?: string | null;
  createdDate?: string | null;
  createdBy?: string | null;
  description?: string | null;
  status?: string | null;
  aiStatus?: string | null;
  proposalType?: string | null;
  mappings?: Proposal["mappings"];
};

export type ProposalFileDetailsDto = {
  company: string;
  version: string;
  filename: string;
  fullPath: string;
  contentType: string;
  sizeBytes: number;
  createdDate: string;
  createdBy: string;
  description?: string | null;
  fileContentBase64: string;
};

export type ProposalFileDataDto = {
  version: string;
  companyname: string;
  proposalType?: string | null;
  upload_date?: string | null;
  upload_time?: string | null;
  updated_time?: string | null;
  updated_date?: string | null;
  createdBy?: string | null;
  status?: string | null;
  rows: Array<{
    source_field?: string | null;
    target_field: string;
    score?: string | number | null;
    comment?: string | null;
  }>;
  ai_review?: {
    decision?: string;
    summary?: string;
    findings?: string[];
    checked_mappings?: number;
  } | null;
  review_status?: string | null;
  conversion_status?: string | null;
};

export async function getProposalFileData(company: string, version: string, proposalType: string): Promise<ProposalFileDataDto> {
  const params = new URLSearchParams({ company, version, proposalType });
  const res = await authFetch(`${VERSION_CONTROL_API}/proposals/filedata?${params.toString()}`);
  if (res.status === 502 || res.status === 503) {
    throw new Error(t("errors.filesUnavailable", { status: res.status }));
  }
  if (!res.ok) {
    throw new Error(t("errors.noMappingFound", { status: res.status }));
  }
  return res.json();
}

function parseScore(score: string | number | null | undefined): number | null {
  if (score === null || score === undefined || score === '') return null;
  const num = typeof score === 'number' ? score : Number.parseFloat(String(score).replace(/%/g, '').trim());
  return Number.isFinite(num) ? Math.round(num) : null;
}

/** Raw status code as the backend writes it, normalised (e.g. "In review" -> "IN_REVIEW"). */
function normalizeStatusCode(rawStatus?: string | null): string | undefined {
  if (!rawStatus) return undefined;
  return rawStatus.trim().toUpperCase().replaceAll(/\s+/g, "_");
}

function mapStatusLabel(rawStatus?: string | null): string {
  if (!rawStatus) return "Klaar om na te kijken";
  const s = rawStatus.toUpperCase();
  if (s === "IN_REVIEW" || rawStatus.toLowerCase() === "in review") return "In review";
  if (s === "READY_FOR_REVIEW") return "Klaar om na te kijken";
  if (s === "AI_GENERATING") return "Wordt gegenereerd";
  if (s === "AI_CHECKING_REVIEW") return "AI-controle bezig";
  if (s === "RETURNED") return "Teruggestuurd";
  return "Klaar om na te kijken";
}

export async function getProposal(company: string, version?: string, proposalType?: string): Promise<Proposal> {
  // If version is provided, we can directly fetch filedata
  if (version && proposalType) {
    try {
      const fileData = await getProposalFileData(company, version, proposalType);
      const versionNum = Number.parseInt(String(fileData.version ?? version).replace(/^v/i, ""), 10) || 1;
      const isoUpload = fileData.upload_date
        ? `${fileData.upload_date}T${fileData.upload_time || "00:00:00"}`
        : new Date().toISOString();

      const proposal: Proposal = {
        klant: fileData.companyname || company,
        versie: versionNum,

        status: mapStatusLabel(fileData.status),
        statusCode: normalizeStatusCode(fileData.status),
        geupload: isoUpload,
        mappings: (fileData.rows || []).map((row, index) => ({
          id: `row-${index + 1}`,
          bronveld: row.source_field || null,
          doelveld: row.target_field,
          zekerheid: parseScore(row.score),
          opmerking: row.comment || null,
        })),
      };
      if (fileData.upload_date) proposal.uploadDate = fileData.upload_date;
      if (fileData.upload_time) proposal.uploadTime = fileData.upload_time;
      if (fileData.updated_date) proposal.updatedDate = fileData.updated_date;
      if (fileData.updated_time) proposal.updatedTime = fileData.updated_time;
      if (fileData.createdBy) proposal.createdBy = fileData.createdBy;
      if (fileData.ai_review) proposal.aiReview = fileData.ai_review;
      proposal.reviewStatus = toStepStatus(fileData.review_status);
      proposal.conversionStatus = toStepStatus(fileData.conversion_status);
      proposal.proposalType = proposalType;
      return proposal;
    } catch (err) {
      // Fallback to overview lookup if filedata specifically fails with non-network error
      if (err instanceof Error && (err.message.includes("De bestanden zijn tijdelijk niet bereikbaar") || err.message.includes("The files are temporarily unavailable"))) {
        throw err;
      }
    }
  }

  // Fetch overview to find latest version and proposal metadata
  const overviewUrl = proposalType
    ? `${VERSION_CONTROL_API}/proposals?company=${encodeURIComponent(company)}&proposalType=${encodeURIComponent(proposalType)}`
    : `${VERSION_CONTROL_API}/proposals?company=${encodeURIComponent(company)}`;
  const res = await authFetch(overviewUrl);
  if (res.status === 502 || res.status === 503) {
    throw new Error(t("errors.filesUnavailable", { status: res.status }));
  }
  if (!res.ok) {
    throw new Error(t("errors.noMappingFound", { status: res.status }));
  }
  const data = await res.json();

  if (data && typeof data === "object" && "mappings" in data && "klant" in data) {
    return data as Proposal;
  }

  const items: CompanyProposalOverviewDto[] = Array.isArray(data)
    ? data
    : Array.isArray((data as { proposals?: unknown[] })?.proposals)
      ? (data as { proposals: CompanyProposalOverviewDto[] }).proposals
      : [data as CompanyProposalOverviewDto];

  const item =
    items.find(
      (p) =>
        p.company?.toLowerCase() === company.toLowerCase() &&
        (!proposalType || p.proposalType?.toLowerCase() === proposalType.toLowerCase()),
    ) || items[0];
  if (!item) {
    throw new Error(t("errors.noMappingFound", { status: 404 }));
  }

  // If item already has mappings (e.g. from mock/overview test), return directly
  if (item.mappings && item.mappings.length > 0) {
    const versionNum = Number.parseInt(String(item.latestVersion ?? "1").replace(/^v/i, ""), 10) || 1;
    const proposal: Proposal = {
      klant: item.company || company,
      versie: versionNum,
      status: mapStatusLabel(item.status),
      statusCode: normalizeStatusCode(item.status),
      geupload: item.createdDate || new Date().toISOString(),
      mappings: item.mappings,
    };
    const overviewUser = item.createdBy;
    if (overviewUser) proposal.createdBy = overviewUser;
    if (item.proposalType) proposal.proposalType = item.proposalType;
    return proposal;
  }

  const resolvedVersion = item.latestVersion || "v1";

  // Now attempt to load detailed rows and metadata via getProposalFileData
  try {
    const fileData = await getProposalFileData(item.company || company, resolvedVersion, item.proposalType ?? "");
    if (!fileData || !Array.isArray(fileData.rows)) {
      throw new Error("Invalid file data");
    }
    const versionNum = Number.parseInt(String(fileData.version ?? resolvedVersion).replace(/^v/i, ""), 10) || 1;
    const isoUpload = fileData.upload_date
      ? `${fileData.upload_date}T${fileData.upload_time || "00:00:00"}`
      : item.createdDate || new Date().toISOString();

    const proposal: Proposal = {
      klant: fileData.companyname || item.company || company,
      versie: versionNum,
      status: mapStatusLabel(fileData.status || item.status),
      statusCode: normalizeStatusCode(fileData.status || item.status),
      geupload: isoUpload,
      mappings: (fileData.rows || []).map((row, index) => ({
        id: `row-${index + 1}`,
        bronveld: row.source_field || null,
        doelveld: row.target_field,
        zekerheid: parseScore(row.score),
        opmerking: row.comment || null,
      })),
    };
    if (fileData.upload_date) proposal.uploadDate = fileData.upload_date;
    if (fileData.upload_time) proposal.uploadTime = fileData.upload_time;
    if (fileData.updated_date) proposal.updatedDate = fileData.updated_date;
    if (fileData.updated_time) proposal.updatedTime = fileData.updated_time;
    const user = fileData.createdBy || item.createdBy;
    if (user) proposal.createdBy = user;
    if (fileData.ai_review) proposal.aiReview = fileData.ai_review;
    proposal.reviewStatus = toStepStatus(fileData.review_status);
    proposal.conversionStatus = toStepStatus(fileData.conversion_status);
    if (item.proposalType) proposal.proposalType = item.proposalType
    return proposal;
  } catch (err) {
    // If filedata call fails (e.g. backend error or test mock only mocking /proposals), fall back gracefully
    if (err instanceof Error && (err.message.includes("De bestanden zijn tijdelijk niet bereikbaar") || err.message.includes("The files are temporarily unavailable"))) {
      throw err;
    }
    const versionNum = Number.parseInt(String(item.latestVersion ?? "1").replace(/^v/i, ""), 10) || 1;
    const proposal: Proposal = {
      klant: item.company || company,
      versie: versionNum,
      status: mapStatusLabel(item.status),
      statusCode: normalizeStatusCode(item.status),
      geupload: item.createdDate || new Date().toISOString(),
      mappings: item.mappings || [],
    };
    if (item.createdBy) proposal.createdBy = item.createdBy;
    if (item.proposalType) proposal.proposalType = item.proposalType;
    return proposal;
  }
}

export async function getProposalFile(company: string, version: string, proposalType: string): Promise<ProposalFileDetailsDto> {
  const params = new URLSearchParams({ company, version, proposalType });
  const res = await authFetch(`${VERSION_CONTROL_API}/proposals/file?${params.toString()}`);
  if (!res.ok) {
    throw new Error(t("errors.fileFetchFailed", { status: res.status }));
  }
  return res.json();
}

/** Shown when a file that is not an Excel workbook is chosen, dropped or refused by Version Control. */
export const EXCEL_ONLY_MESSAGE = "Upload mislukt: alleen Excel-bestanden (.xlsx) worden aanvaard";

/** True when the file name has the .xlsx extension (case-insensitive). */
export function isExcelFile(file: File): boolean {
  return file.name.toLowerCase().endsWith(".xlsx");
}

export async function uploadProposalFile(company: string, version: string, proposalType: string, file: File): Promise<void> {
  const params = new URLSearchParams({ company, version, proposalType });

  const res = await authFetch(`${VERSION_CONTROL_API}/proposals/file?${params.toString()}`, {
    method: "PUT",
    headers: { "Content-Type": file.type || "application/octet-stream" },
    body: file,
  });

  if (res.status === 415) {
    throw new Error(t("errors.excelOnly"));
  }
  if (res.status === 502 || res.status === 503) {
    throw new Error(t("errors.filesUnavailable", { status: res.status }));
  }
  if (!res.ok) {
    throw new Error(t("errors.fileUploadFailed", { status: res.status }));
  }
}

export async function approveProposal(
  company: string,
  version: string,
  proposalType: string,
  description: string,
  override = false,
): Promise<void> {
  const params = new URLSearchParams({ company, version, proposalType });

  const res = await authFetch(`${CONVERTER_API}/approve?${params.toString()}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ description, override }),
  });

  if (!res.ok) {
    let errorDetail = "";
    try {
      const data = await res.json();
      // FastAPI returns {"detail": "<message>"}; validation errors (422) have a list instead.
      errorDetail = typeof data?.detail === "string" ? data.detail : data?.title || "";
    } catch {
      // not JSON
    }
    // A 502 can be a failed conversion (story IT2627T06-63): show the converter's message when there is one
    if ((res.status === 502 || res.status === 503) && !errorDetail) {
      throw new Error(t("errors.filesUnavailable", { status: res.status }));
    }
    throw new Error(errorDetail || t("errors.approveFailed", { status: res.status }));
  }
}

export async function deleteProposal(company: string, version: string, proposalType: string, deleteCheck: string): Promise<void> {
  const params = new URLSearchParams({ company, version, proposalType });

  const res = await authFetch(`${VERSION_CONTROL_API}/proposals?${params.toString()}`, {
    method: "DELETE",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deleteCheck }),
  });

  if (res.status === 502 || res.status === 503) {
    throw new Error(t("errors.filesUnavailable", { status: res.status }));
  }

  if (!res.ok) {
    let errorDetail = "";
    try {
      const data = await res.json();
      errorDetail = data.detail || data.title || "";
    } catch {
      // not JSON
    }
    if (errorDetail) {
      throw new Error(errorDetail);
    }
    throw new Error(t("errors.deleteFailed", { status: res.status }));
  }
}

// Starts the AI review of a proposal again after a technical failure (story IT2627T06-155)
export async function retryAiReview(company: string, version: string, proposalType: string): Promise<void> {
  const params = new URLSearchParams({ company, version, proposalType });
  const res = await authFetch(`${CONVERTER_API}/ai-retry?${params.toString()}`, { method: "POST" }).catch(() => {
    throw new Error("Opnieuw proberen mislukt: de server is niet bereikbaar.");
  });
  if (!res.ok) {
    const data = await res.json().catch(() => null);
    throw new Error(data?.detail ?? `Opnieuw proberen mislukt (status ${res.status}).`);
  }
  const data = await res.json().catch(() => null);
  if (data?.retried_count === 0) {
    throw new Error("Opnieuw proberen mislukt: het voorstel werd niet gevonden.");
  }
}
