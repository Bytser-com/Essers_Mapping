import { create } from "zustand";
import { t } from "../i18n";
import {
  fetchPackages as fetchPackagesRequest,
  fetchPackageVersions as fetchPackageVersionsRequest,
  setActivePackage as setActivePackageRequest,
  fetchVersionChanges as fetchVersionChangesRequest,
  type PackageVersionDetail,
  type MappingPackageOverview,
  type PackageVersion,
} from "../services/mappingPackageOverviewService";


type MappingPackageState = {
  packages: MappingPackageOverview[] | null;
  loading: boolean;
  error: string | null;
  versions: PackageVersion[] | null;
  versionsLoading: boolean;
  versionsError: string | null;
  versionDetail: PackageVersionDetail | null
  versionDetailLoading: boolean
  versionDetailError: string | null
  activateError: string | null
  fetchVersionDetail: (company: string, packageType: string, version: string) => Promise<void>
  fetchPackages: (company?: string) => Promise<void>;
  fetchVersions: (company: string, packageType: string) => Promise<void>;
  setActivePackage: (
    company: string,
    packageType: string,
    version: string,
    updatedBy?: string
  ) => Promise<boolean>;
};

export const useMappingPackageStore = create<MappingPackageState>()((set, get) => ({
  packages: null,
  loading: false,
  error: null,
  versions: null,
  versionsLoading: false,
  versionsError: null,
  versionDetail: null,
  versionDetailLoading: false,
  versionDetailError: null,
  activateError: null,

  // Loads the latest package(s) of every customer, or of one customer when `company` is given
  fetchPackages: async (company) => {
    set({ loading: true, error: null });
    try {
      const packages = await fetchPackagesRequest(company);
      set({ packages, loading: false, error: null });
    } catch (err) {
      set({
        packages: null,
        loading: false,
        error: err instanceof Error ? err.message : t("errors.unknown"),
      });
    }
  },

  // Loads all package versions of one customer
  fetchVersions: async (company, packageType) => {
    set({ versionsLoading: true, versionsError: null });
    try {
      const versions = await fetchPackageVersionsRequest(company, packageType);
      set({ versions, versionsLoading: false, versionsError: null });
    } catch (err) {
      set({
        versions: null,
        versionsLoading: false,
        versionsError: err instanceof Error ? err.message : t("errors.unknown"),
      });
    }
  },

  // Updates active package on backend and updates the in-memory packages list
  // Updates the active package on the backend, then the packages list and the open version
  setActivePackage: async (company, packageType, version, updatedBy) => {
    set({ activateError: null })
    try {
      const updated = await setActivePackageRequest(company, packageType, version, updatedBy)
      const current = get().packages
      if (current) {
        const updatedList = current.map((pkg) => {
          if (
            pkg.company.toLowerCase() === company.toLowerCase() &&
            (pkg.packageType || '').toLowerCase() === packageType.toLowerCase()
          ) {
            return updated
          }
          return pkg
        })
        set({ packages: updatedList })
      }
      // Reload the open version, so it shows the new active status
      if (get().versionDetail?.version === version) {
        await get().fetchVersionDetail(company, packageType, version)
      }
      return true
    } catch (err) {
      set({ activateError: err instanceof Error ? err.message : t("errors.unknown") })
      return false
    }
  },

  fetchVersionDetail: async (company, packageType, version) => {
    // Clear the previous version, so it is never shown under the title of another one
    set({ versionDetail: null, versionDetailLoading: true, versionDetailError: null, activateError: null })
    try {
      const versionDetail = await fetchVersionChangesRequest(company, packageType, version)
      set({ versionDetail, versionDetailLoading: false, versionDetailError: null })
    } catch (err) {
      set({ versionDetailLoading: false, versionDetailError: err instanceof Error ? err.message : t("errors.unknown") })
    }
  },
}));
