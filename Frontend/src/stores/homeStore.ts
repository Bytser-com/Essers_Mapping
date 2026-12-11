import { create } from "zustand";
import { t } from "../i18n";
import { fetchProposals as fetchProposalsRequest, type ProposalList, type RetryTarget } from "../services/proposalOverviewService";
import { uploadInterface as uploadInterfaceRequest, retryProposalGeneration as retryProposalGenerationRequest } from "../services/uploadService";
import { retryAiReview as retryAiReviewRequest } from "../services/proposalService";

// How long the list keeps checking for the new row after an upload.
const WAIT_FOR_NEW_UPLOAD_MS = 30_000;

type HomeState = {
  proposalList: ProposalList | null;
  loading: boolean;
  error: string | null;
  uploadError: string | null;
  waitUntil: number;
  retryingIds: ReadonlySet<string>;
  retryError: string | null;
  retryProposal: (id: string, target: RetryTarget, version: number, proposalType: string) => Promise<boolean>;
  fetchProposals: (quiet?: boolean) => Promise<void>;
  uploadInterface: (customerName: string, proposalType: string, files: File[]) => Promise<boolean>;
};

export const useHomeStore = create<HomeState>()((set, get) => ({
  proposalList: null,
  loading: false,
  error: null,
  uploadError: null,
  waitUntil: 0,
  retryingIds: new Set<string>(),
  retryError: null,

  // quiet = refresh in the background: the table that is shown stays visible
  fetchProposals: async (quiet = false) => {
    if (!quiet) set({ loading: true, error: null });
    try {
      const proposalList = await fetchProposalsRequest();
      set({ proposalList: proposalList, loading: false, error: null });
    } catch (err) {
      // A failed background refresh keeps the table that is already shown.
      // (A new object, so polling keeps going and tries again later.)
      const current = get().proposalList;
      set({
        proposalList: current ? { ...current } : null,
        loading: false,
        error: current ? null : err instanceof Error ? err.message : t("errors.unknown"),
      });
    }
  },

  uploadInterface: async (customerName, proposalType, files) => {
    set({ uploadError: null });
    try {
      await uploadInterfaceRequest(customerName, proposalType, files);
      set({ waitUntil: Date.now() + WAIT_FOR_NEW_UPLOAD_MS });
      await get().fetchProposals(true);
      return true;
    } catch (err) {
      set({ uploadError: err instanceof Error ? err.message : t("errors.uploadFailed") });
      return false;
    }
  },

  retryProposal: async (id, target, version, proposalType) => {
    set((state) => ({ retryingIds: new Set(state.retryingIds).add(id), retryError: null }));
    try {
      const [company = "", versionFolder = `v${version}`] = id.split("/");
      if (target === "proposal") {
        await retryProposalGenerationRequest(company, version, proposalType);
      } else {
        await retryAiReviewRequest(company, versionFolder, proposalType);
      }
      await get().fetchProposals(true);
      return true;
    } catch (err) {
      set({ retryError: err instanceof Error ? err.message : "Onbekende fout" });
      return false;
    } finally {
      set((state) => {
        const ids = new Set(state.retryingIds);
        ids.delete(id);
        return { retryingIds: ids };
      });
    }
  },
}));