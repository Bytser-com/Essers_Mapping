import type { User } from 'oidc-client-ts'

export type AuthUser = {
  id: string
  name: string
  username: string
  email: string | null
  roles: string[]
  primaryRole: string | null
  hasRequiredRole: boolean
}

type JwtPayload = {
  sub?: string
  name?: string
  preferred_username?: string
  email?: string
  realm_access?: {
    roles?: unknown
  }
  resource_access?: Record<string, { roles?: unknown }>
}

function decodeBase64Url(segment: string): string {
  const normalized = segment.replaceAll('-', '+').replaceAll('_', '/')
  const padding = (4 - (normalized.length % 4)) % 4
  const padded = normalized + '='.repeat(padding)
  const binary = atob(padded)
  const bytes = Uint8Array.from(binary, (char) => char.charCodeAt(0))
  return new TextDecoder().decode(bytes)
}

export function parseJwtPayload(token: string | undefined | null): JwtPayload | null {
  if (!token) {
    return null
  }
  const parts = token.split('.')
  if (parts.length < 2) {
    return null
  }
  const payloadSegment = parts[1]
  if (!payloadSegment) {
    return null
  }
  try {
    const decoded = decodeBase64Url(payloadSegment)
    const parsed = JSON.parse(decoded)
    return parsed && typeof parsed === 'object' ? (parsed as JwtPayload) : null
  } catch {
    return null
  }
}

function collectStringRoles(raw: unknown): string[] {
  if (!Array.isArray(raw)) {
    return []
  }
  return raw.filter((item): item is string => typeof item === 'string' && item.trim().length > 0)
}

export function extractRolesFromPayload(payload: JwtPayload | null, clientId?: string): string[] {
  if (!payload) {
    return []
  }
  const roles = new Set<string>(collectStringRoles(payload.realm_access?.roles))
  if (clientId && payload.resource_access?.[clientId]) {
    for (const role of collectStringRoles(payload.resource_access[clientId].roles)) {
      roles.add(role)
    }
  }
  return Array.from(roles)
}

function firstNonEmpty(...values: Array<string | undefined | null>): string {
  for (const value of values) {
    if (typeof value === 'string' && value.trim().length > 0) {
      return value.trim()
    }
  }
  return ''
}

export function extractAuthUser(
  oidcUser: Pick<User, 'access_token' | 'profile'>,
  requiredRole: string,
  clientId?: string,
): AuthUser {
  const accessPayload = parseJwtPayload(oidcUser.access_token)
  const profile = (oidcUser.profile ?? {}) as JwtPayload

  const roleSet = new Set<string>([
    ...extractRolesFromPayload(accessPayload, clientId),
    ...extractRolesFromPayload(profile, clientId),
  ])
  const roles = Array.from(roleSet)
  const normalizedRequired = requiredRole.trim().toLowerCase()
  const hasRequiredRole =
    normalizedRequired.length === 0 ||
    roles.some((role) => role.toLowerCase() === normalizedRequired)

  const id = firstNonEmpty(profile.sub, accessPayload?.sub)
  const username = firstNonEmpty(
    profile.preferred_username,
    accessPayload?.preferred_username,
    profile.email,
    accessPayload?.email,
    id,
  )
  const name = firstNonEmpty(profile.name, accessPayload?.name, username)
  const email = firstNonEmpty(profile.email, accessPayload?.email) || null

  const primaryRole =
    roles.find((role) => role.toLowerCase() === normalizedRequired) ??
    roles.find((role) => !role.startsWith('default-roles-') && role !== 'offline_access' && role !== 'uma_authorization') ??
    null

  return {
    id,
    name,
    username,
    email,
    roles,
    primaryRole,
    hasRequiredRole,
  }
}
