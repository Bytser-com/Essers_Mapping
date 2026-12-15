import { WebStorageStateStore, type UserManagerSettings } from 'oidc-client-ts'

export type RuntimeAuthConfig = {
  oidcAuthority: string
  oidcClientId: string
  oidcRequiredRole: string
}

const DEFAULT_AUTHORITY = 'http://localhost:8090/realms/essers-mapping'
const DEFAULT_CLIENT_ID = 'essers-frontend'
const DEFAULT_REQUIRED_ROLE = 'analyst'

let cachedConfigPromise: Promise<RuntimeAuthConfig> | null = null

function readEnvFallback(): RuntimeAuthConfig {
  const env = import.meta.env
  return {
    oidcAuthority: (env.VITE_OIDC_AUTHORITY as string | undefined)?.trim() || DEFAULT_AUTHORITY,
    oidcClientId: (env.VITE_OIDC_CLIENT_ID as string | undefined)?.trim() || DEFAULT_CLIENT_ID,
    oidcRequiredRole: (env.VITE_OIDC_REQUIRED_ROLE as string | undefined)?.trim() || DEFAULT_REQUIRED_ROLE,
  }
}

/**
 * Loads OIDC settings from runtime `/config.json` (Kubernetes Build-Once-Promotion)
 * and falls back to Vite `VITE_OIDC_*` variables for local development.
 */
export async function loadRuntimeAuthConfig(): Promise<RuntimeAuthConfig> {
  if (cachedConfigPromise) {
    return cachedConfigPromise
  }

  cachedConfigPromise = (async () => {
    const fallback = readEnvFallback()
    if (typeof window === 'undefined' || typeof fetch !== 'function') {
      return fallback
    }

    try {
      const response = await fetch('/config.json', { cache: 'no-store' })
      if (!response.ok) {
        return fallback
      }
      const contentType = response.headers.get('content-type') || ''
      if (!contentType.includes('application/json')) {
        return fallback
      }
      const raw = (await response.json()) as Partial<RuntimeAuthConfig>
      return {
        oidcAuthority: raw.oidcAuthority?.trim() || fallback.oidcAuthority,
        oidcClientId: raw.oidcClientId?.trim() || fallback.oidcClientId,
        oidcRequiredRole: raw.oidcRequiredRole?.trim() || fallback.oidcRequiredRole,
      }
    } catch {
      return fallback
    }
  })()

  return cachedConfigPromise
}

export function resetRuntimeAuthConfigCache(): void {
  cachedConfigPromise = null
}

export function buildUserManagerSettings(config: RuntimeAuthConfig): UserManagerSettings {
  const origin = typeof window === 'undefined' ? 'http://localhost:5173' : window.location.origin
  const storage = typeof window === 'undefined' ? undefined : new WebStorageStateStore({ store: window.sessionStorage })

  return {
    authority: config.oidcAuthority,
    client_id: config.oidcClientId,
    redirect_uri: `${origin}/auth/callback`,
    post_logout_redirect_uri: `${origin}/`,
    response_type: 'code',
    scope: 'openid profile email',
    automaticSilentRenew: true,
    loadUserInfo: false,
    ...(storage ? { userStore: storage } : {}),
  }
}
