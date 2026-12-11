import { create } from "zustand";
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

export function buildApprovalMessage(
  success: boolean,
  override: boolean,
  errorMsg?: string | null,
): ApprovalMessage {
  if (success) {
    return {
      type: "success",
      title: override ? "Voorstel goedgekeurd na overschrijving." : "Voorstel goedgekeurd.",
      message: override
        ? "De AI-controle is overschreven en het voorstel is geconverteerd naar een Mapping Package."
        : "Het voorstel is goedgekeurd en geconverteerd naar een Mapping Package.",
    };
  }
  return {
    type: "error",
    title: override ? "Overschrijven mislukt." : "Goedkeuren mislukt.",
    message: errorMsg || "Er is een probleem opgetreden bij het goedkeuren van het voorstel.",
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

  setDeleteSuccessMessage: (message) => set({ deleteSuccessMessage: message }),
  clearDeleteSuccessMessage: () => set({ deleteSuccessMessage: null }),
  setApprovalMessage: (message) => set({ approvalMessage: message }),
  clearApprovalMessage: () => set({ approvalMessage: null }),

  fetchProposal: async (company, proposalType) => {
    set({ loading: true, error: null });
    try {
      const proposal = proposalType
        ? await getProposal(company, undefined, proposalType)
        : await getProposal(company);
      set({ proposal: proposal, loading: false });
    } catch (err) {
      set({ error: err instanceof Error ? err.message : "Onbekende fout", loading: false });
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
      set({ proposal: null, error: err instanceof Error ? err.message : "Onbekende fout" });
    }
  },

  downloadProposal: async (company, version) => {
    set({ actionError: null });
    try {
      const proposalType = get().proposal?.proposalType ?? "";
      return await getProposalFile(company, version, proposalType);
    } catch (err) {
      console.error("Failed to download proposal Excel file:", err);
      set({ actionError: err instanceof Error ? err.message : "Onbekende fout" });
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
      set({ actionError: err instanceof Error ? err.message : "Onbekende fout" });
      return false;
    }
  },

  approveProposal: async (company, version, description, override = false) => {
    set({ actionError: null });
    try {
      const proposalType = get().proposal?.proposalType ?? "";
      await approveProposal(company, version, proposalType, description, override);
      set({
        proposal: null,
        approvalMessage: buildApprovalMessage(true, override),
      });
      return true;
    } catch (err) {
      const msg = err instanceof Error ? err.message : "Onbekende fout";
      set({
        actionError: msg,
        approvalMessage: buildApprovalMessage(false, override, msg),
      });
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
        deleteSuccessMessage: `Voorstel voor ${company} (${version}) is succesvol verwijderd.`,
      });
      return true;
    } catch (err) {
      set({ actionError: err instanceof Error ? err.message : "Onbekende fout" });
      return false;
    }
  },
}));
