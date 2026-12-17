import { create } from "zustand";
import { t } from "../i18n";
import { useHomeStore } from "./homeStore";
import type { Proposal } from "../types/proposal";
import {
  getProposal,
  getProposalFile,
  uploadProposalFile,
  approveProposal,
  deleteProposal,
  type ProposalFileDetailsDto,
} from "../services/proposalService";

export type ApprovalMessage = {
  type: "success" | "error";
  title: string;
  message: string;
};

// The same proposal (customer, version, type), also after it was reloaded as a new object
function isSameProposal(a: Proposal | null, b: Proposal | null): boolean {
  return (
    a !== null &&
    b !== null &&
    a.klant === b.klant &&
    a.versie === b.versie &&
    (a.proposalType ?? "") === (b.proposalType ?? "")
  );
}

export function buildApprovalKey(company: string, version: string, proposalType = ""): string {
  return `${company.trim().toLowerCase()}::${version.trim().toLowerCase()}::${proposalType.trim().toLowerCase()}`;
}

export function buildApprovalMessage(
  success: boolean,
  override: boolean,
  errorMsg?: string | null,
): ApprovalMessage {
  if (success) {
    return {
      type: "success",
      title: override ? t("approvalMessages.overrideSuccessTitle") : t("approvalMessages.successTitle"),
      message: override ? t("approvalMessages.overrideSuccessMessage") : t("approvalMessages.successMessage"),
    };
  }
  return {
    type: "error",
    title: override ? t("approvalMessages.overrideErrorTitle") : t("approvalMessages.errorTitle"),
    message: errorMsg || t("approvalMessages.defaultError"),
  };
}

type ProposalState = {
  proposal: Proposal | null;
  loading: boolean;
  error: string | null;
  actionError: string | null;
  deleteSuccessMessage: string | null;
  setDeleteSuccessMessage: (message: string | null) => void;
  clearDeleteSuccessMessage: () => void;
  approvalMessage: ApprovalMessage | null;
  setApprovalMessage: (message: ApprovalMessage | null) => void;
  clearApprovalMessage: () => void;
  approvalToast: ApprovalMessage | null;
  clearApprovalToast: () => void;
  clearToastOnly: () => void;
  approvingKeys: string[];
  fetchProposal: (company: string, proposalType?: string) => Promise<void>;
  refreshProposal: (company: string, proposalType?: string) => Promise<void>;
  downloadProposal: (company: string, version: string) => Promise<ProposalFileDetailsDto | null>;
  uploadProposal: (company: string, version: string, file: File) => Promise<boolean>;
  approveProposal: (company: string, version: string, description: string, override?: boolean) => Promise<boolean>;
  deleteProposal: (company: string, version: string, deleteCheck: string) => Promise<boolean>;
};

export const useProposalStore = create<ProposalState>()((set, get) => ({
  proposal: null,
  loading: false,
  error: null,
  actionError: null,
  deleteSuccessMessage: null,
  approvalMessage: null,
  approvalToast: null,
  approvingKeys: [],

  setDeleteSuccessMessage: (message) => set({ deleteSuccessMessage: message }),
  clearDeleteSuccessMessage: () => set({ deleteSuccessMessage: null }),
  setApprovalMessage: (message) => set({ approvalMessage: message }),
  clearApprovalMessage: () => set({ approvalMessage: null }),
  clearApprovalToast: () => set({ approvalToast: null, approvalMessage: null }),
  // Drops only the toast and keeps the banner on the Proposals page
  clearToastOnly: () => set({ approvalToast: null }),

  fetchProposal: async (company, proposalType) => {
    // An error of an earlier action (e.g. a rejected approval) does not belong to the page being opened
    set({ loading: true, error: null, actionError: null });
    try {
      const proposal = proposalType
        ? await getProposal(company, undefined, proposalType)
        : await getProposal(company);
      set({ proposal: proposal, loading: false });
    } catch (err) {
      set({ error: err instanceof Error ? err.message : t("errors.unknown"), loading: false });
    }
  },

  // Reload without the "loading" screen, used while a step is "Bezig". When the proposal
  // is gone (e.g. converted and removed), the page shows the error instead of the old data.
  refreshProposal: async (company, proposalType) => {
    try {
      const proposal = proposalType
        ? await getProposal(company, undefined, proposalType)
        : await getProposal(company);
      set({ proposal });
    } catch (err) {
      set({ proposal: null, error: err instanceof Error ? err.message : t("errors.unknown") });
    }
  },

  downloadProposal: async (company, version) => {
    set({ actionError: null });
    try {
      const proposalType = get().proposal?.proposalType ?? "";
      return await getProposalFile(company, version, proposalType);
    } catch (err) {
      console.error("Failed to download proposal Excel file:", err);
      set({ actionError: err instanceof Error ? err.message : t("errors.unknown") });
      return null;
    }
  },

  uploadProposal: async (company, version, file) => {
    set({ actionError: null });
    try {
      const proposalType = get().proposal?.proposalType ?? "";
      await uploadProposalFile(company, version, proposalType, file);
      if (proposalType) {
        await get().fetchProposal(company, proposalType);
      } else {
        await get().fetchProposal(company);
      }
      return true;
    } catch (err) {
      set({ actionError: err instanceof Error ? err.message : t("errors.unknown") });
      return false;
    }
  },

  approveProposal: async (company, version, description, override = false) => {
    // The approval keeps running after the page navigates away; by the time it finishes the
    // analyst may have opened another proposal, which must not be cleared or get this error
    const approved = get().proposal;
    const proposalType = approved?.proposalType ?? "";
    const key = buildApprovalKey(company, version, proposalType);
    if (get().approvingKeys.includes(key)) {
      return false;
    }
    set((state) => ({
      actionError: null,
      approvalMessage: null,
      approvalToast: null,
      approvingKeys: [...state.approvingKeys, key],
    }));
    try {
      await approveProposal(company, version, proposalType, description, override);
      const result = buildApprovalMessage(true, override);
      set((state) => ({
        ...(isSameProposal(state.proposal, approved) ? { proposal: null } : {}),
        approvalMessage: result,
        approvalToast: result,
        approvingKeys: state.approvingKeys.filter((k) => k !== key),
      }));
      void useHomeStore.getState().fetchProposals(true);
      return true;
    } catch (err) {
      const msg = err instanceof Error ? err.message : t("errors.unknown");
      const result = buildApprovalMessage(false, override, msg);
      set((state) => ({
        ...(isSameProposal(state.proposal, approved) ? { actionError: msg } : {}),
        approvalMessage: result,
        approvalToast: result,
        approvingKeys: state.approvingKeys.filter((k) => k !== key),
      }));
      void useHomeStore.getState().fetchProposals(true);
      return false;
    }
  },

  deleteProposal: async (company, version, deleteCheck) => {
    set({ actionError: null });
    try {
      const proposalType = get().proposal?.proposalType ?? "";
      await deleteProposal(company, version, proposalType, deleteCheck);
      set({
        proposal: null,
        deleteSuccessMessage: t("approvalMessages.deleteSuccess", { company, version }),
      });
      return true;
    } catch (err) {
      set({ actionError: err instanceof Error ? err.message : t("errors.unknown") });
      return false;
    }
  },
}));
