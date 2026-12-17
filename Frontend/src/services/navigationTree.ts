import { matchPath } from 'react-router-dom'

// Where the user is in the application (user story 319): the sidebar section and the clickable
// levels below it, and the page one level higher for Backspace.

export type NavigationLevel = {
  label: string
  to: string
}

export type NavigationSection = 'home' | 'version-control'

export type CurrentLocation = {
  section: NavigationSection | null
  levels: NavigationLevel[]
}

export const HOME_PATH = '/'
export const VERSION_CONTROL_PATH = '/version-control'

const PACKAGE_VERSIONS_PATTERN = '/package-versions/:company/:packageType'
const PACKAGE_VERSION_DETAIL_PATTERN = '/package-versions/:company/:packageType/:version'
const PROPOSAL_RESET_PATH = '/proposals/reset'
const PROPOSAL_PATTERN = '/proposals/:company'

// The pathname keeps URL encoding ("Van%20Roey"); a malformed segment is shown as is
function decodeSegment(segment: string) {
  try {
    return decodeURIComponent(segment)
  } catch {
    return segment
  }
}

// "v4" → "Versie 4"
function versionLabel(version: string) {
  return `Versie ${version.replace(/^v/i, '')}`
}

// Version Control overview filtered on one customer
export function customerPath(company: string) {
  return `${VERSION_CONTROL_PATH}?klant=${encodeURIComponent(company)}`
}

function versionsPath(company: string, packageType: string) {
  return `/package-versions/${encodeURIComponent(company)}/${encodeURIComponent(packageType)}`
}

function versionControlLevels(pathname: string, customerFilter: string | null): NavigationLevel[] | null {
  const match =
    matchPath(PACKAGE_VERSION_DETAIL_PATTERN, pathname) ?? matchPath(PACKAGE_VERSIONS_PATTERN, pathname)

  if (!match) {
    if (pathname !== VERSION_CONTROL_PATH) return null
    return customerFilter ? [{ label: customerFilter, to: customerPath(customerFilter) }] : []
  }

  const params = match.params as { company?: string; packageType?: string; version?: string }
  const company = decodeSegment(params.company ?? '')
  const packageType = decodeSegment(params.packageType ?? '')
  const typePath = versionsPath(company, packageType)
  const levels: NavigationLevel[] = [
    { label: company, to: customerPath(company) },
    { label: packageType, to: typePath },
  ]
  if (params.version) {
    const version = decodeSegment(params.version)
    levels.push({ label: versionLabel(version), to: `${typePath}/${encodeURIComponent(version)}` })
  }
  return levels
}

// A proposal page hangs below Home: Home → customer (· type)
function homeLevels(pathname: string, proposalType: string | null): NavigationLevel[] | null {
  if (pathname === HOME_PATH || pathname === PROPOSAL_RESET_PATH) return []

  const match = matchPath(PROPOSAL_PATTERN, pathname)
  if (!match) return null

  const company = decodeSegment(match.params.company ?? '')
  const query = proposalType ? `?proposalType=${encodeURIComponent(proposalType)}` : ''
  const label = proposalType ? `${company} · ${proposalType}` : company
  return [{ label, to: `/proposals/${encodeURIComponent(company)}${query}` }]
}

export function currentLocation(pathname: string, search: string): CurrentLocation {
  const params = new URLSearchParams(search)

  const versionControl = versionControlLevels(pathname, params.get('klant'))
  if (versionControl) return { section: 'version-control', levels: versionControl }

  const home = homeLevels(pathname, params.get('proposalType'))
  if (home) return { section: 'home', levels: home }

  return { section: null, levels: [] }
}

// The page one level higher in the hierarchy, or null on Home (nothing above it)
export function parentPath(pathname: string, search: string): string | null {
  const { section, levels } = currentLocation(pathname, search)
  if (!section) return null

  const levelAbove = levels.at(-2)
  if (levelAbove) return levelAbove.to

  if (section === 'version-control') {
    return levels.length === 1 ? VERSION_CONTROL_PATH : HOME_PATH
  }
  return pathname === HOME_PATH ? null : HOME_PATH
}
