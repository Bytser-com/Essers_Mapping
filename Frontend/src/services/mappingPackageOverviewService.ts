// Mapping packages overview: data retrieved from Version_Control backend (GET /api/version-control/packages).

import { authFetch } from './authFetch'
import { VERSION_CONTROL_API } from './proposalOverviewService'

// One package in the overview, same fields as MappingPackageOverviewDto in the backend.
export type MappingPackageOverview = {
  company: string // customer folder on SFTP, used in links
  latestVersion: string // newest version folder found, e.g. "v2"
  createdAt: string | null // ISO 8601 (meta.date_created of the package)
  createdBy: string | null // meta.user_created
  customerName: string | null // meta.client_name, shown in the list
  packageType: string | null // meta.package_type (or the type folder) in lowercase, e.g. "inbound"
  activeVersion?: string | null // explicitly active version from active.json, e.g. "v1"
  activeUpdatedAt?: string | null // ISO 8601 timestamp when active version was set
  activeUpdatedBy?: string | null // user who set the active version
}

export type PackageVersion = {
  version: string
  isActive: boolean
  createdAt: string | null
  createdBy: string | null
  description: string | null
  activatedAt?: string | null
  activatedBy?: string | null
}

export type ActiveHistoryEntry = {
  version: string
  previousVersion: string | null
  activatedAt: string | null
  activatedBy: string | null
}

export type MappingChange = {
  mapping: string
  oldValue: string | null
  newValue: string | null
}

export type PackageVersionDetail = {
  version: string
  isActive: boolean
  createdAt: string | null
  createdBy: string | null
  description: string | null
  previousVersion: string | null // null for the first version
  changes: MappingChange[]
}

// Loads the latest package(s) of every customer, or only of one customer when `company` is given.
export async function fetchPackages(
  company?: string,
  signal?: AbortSignal,
): Promise<MappingPackageOverview[]> {
  const query = company ? `?${new URLSearchParams({ company }).toString()}` : ''
  const response = await authFetch(`${VERSION_CONTROL_API}/packages${query}`, { signal: signal ?? null })
  if (!response.ok) {
    throw new Error(`Loading mapping packages failed (HTTP ${response.status})`)
  }
  const data = await response.json()
  return Array.isArray(data) ? (data as MappingPackageOverview[]) : []
}

// Loads all versions for a customer and package type.
export async function fetchPackageVersions(
  company: string,
  packageType: string,
  signal?: AbortSignal,
): Promise<PackageVersion[]> {
  const query = new URLSearchParams({ company, packageType }).toString()
  const response = await authFetch(`${VERSION_CONTROL_API}/packages/versions?${query}`, { signal: signal ?? null })
  if (!response.ok) {
    throw new Error(`Loading package versions failed (HTTP ${response.status})`)
  }
  const data = await response.json()
  return Array.isArray(data) ? (data as PackageVersion[]) : []
}

// Sets the active version for a customer and package type.
export async function setActivePackage(
  company: string,
  packageType: string,
  version: string,
  updatedBy?: string,
  signal?: AbortSignal,
): Promise<MappingPackageOverview> {
  const response = await authFetch(`${VERSION_CONTROL_API}/packages/active`, {
    method: 'PUT',
    headers: {
      'Content-Type': 'application/json',
    },
    body: JSON.stringify({
      company,
      packageType,
      version,
      updatedBy: updatedBy || 'analist',
    }),
    signal: signal ?? null,
  })
  if (!response.ok) {
    throw new Error(`Setting active package failed (HTTP ${response.status})`)
  }
  return (await response.json()) as MappingPackageOverview
}

// Loads one version with its changes compared to the previous version.
export async function fetchVersionChanges(
  company: string,
  packageType: string,
  version: string,
  signal?: AbortSignal,
): Promise<PackageVersionDetail> {
  const query = new URLSearchParams({ company, packageType, version }).toString()
  const response = await authFetch(`${VERSION_CONTROL_API}/packages/versions/changes?${query}`, { signal: signal ?? null })
  if (!response.ok) {
    throw new Error(`Loading version changes failed (HTTP ${response.status})`)
  }
  return (await response.json()) as PackageVersionDetail
}

// Loads activation history on demand from active-history.json (newest first).
export async function fetchActivationHistory(
  company: string,
  packageType: string,
  signal?: AbortSignal,
): Promise<ActiveHistoryEntry[]> {
  const query = new URLSearchParams({ company, packageType }).toString()
  const response = await authFetch(`${VERSION_CONTROL_API}/packages/active/history?${query}`, { signal: signal ?? null })
  if (!response.ok) {
    throw new Error(`Loading activation history failed (HTTP ${response.status})`)
  }
  const data = await response.json()
  if (!Array.isArray(data)) {
    return []
  }
  return data.map((item: Record<string, unknown>) => ({
    version: String(item.version ?? ''),
    previousVersion: (item.previous_version ?? item.previousVersion ?? null) as string | null,
    activatedAt: (item.activated_at ?? item.activatedAt ?? null) as string | null,
    activatedBy: (item.activated_by ?? item.activatedBy ?? null) as string | null,
  }))
}
