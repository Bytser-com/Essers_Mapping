import type { Page } from '@playwright/test'

export const OIDC_AUTHORITY = 'http://localhost:8090/realms/essers-mapping'
export const OIDC_CLIENT_ID = 'essers-frontend'
export const OIDC_STORAGE_KEY = `oidc.user:${OIDC_AUTHORITY}:${OIDC_CLIENT_ID}`

type SeedUserOptions = {
  sub?: string
  name?: string
  username?: string
  email?: string
  roles?: string[]
  expiresInSeconds?: number
}

function encodeBase64Url(value: unknown): string {
  return Buffer.from(JSON.stringify(value), 'utf-8')
    .toString('base64')
    .replaceAll('+', '-')
    .replaceAll('/', '_')
    .replaceAll('=', '')
}

export function buildFakeJwt(payload: Record<string, unknown>): string {
  const header = encodeBase64Url({ alg: 'RS256', typ: 'JWT', kid: 'e2e-kid' })
  const body = encodeBase64Url(payload)
  return `${header}.${body}.e2e-signature`
}

export async function mockOidcDiscovery(page: Page, authority = OIDC_AUTHORITY): Promise<void> {
  await page.route(`${authority}/.well-known/openid-configuration`, (route) =>
    route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        issuer: authority,
        authorization_endpoint: `${authority}/protocol/openid-connect/auth`,
        token_endpoint: `${authority}/protocol/openid-connect/token`,
        end_session_endpoint: `${authority}/protocol/openid-connect/logout`,
        jwks_uri: `${authority}/protocol/openid-connect/certs`,
      }),
    }),
  )
}

/**
 * Seeds a valid `oidc-client-ts` user entry in `sessionStorage` before page scripts run.
 * Keeps existing E2E specs exercising the real production ProtectedRoute + Sidebar code
 * without requiring a live Keycloak container.
 */
export async function seedOidcSession(page: Page, options: SeedUserOptions = {}): Promise<string> {
  const now = Math.floor(Date.now() / 1000)
  const exp = now + (options.expiresInSeconds ?? 3600)
  const sub = options.sub ?? 'e2e-analyst-1'
  const name = options.name ?? 'Analist A'
  const username = options.username ?? 'analist.a'
  const email = options.email ?? `${username}@essers.com`
  const roles = options.roles ?? ['analyst']

  const claims = {
    sub,
    iss: OIDC_AUTHORITY,
    aud: OIDC_CLIENT_ID,
    azp: OIDC_CLIENT_ID,
    iat: now,
    exp,
    name,
    preferred_username: username,
    email,
    realm_access: { roles },
  }

  const accessToken = buildFakeJwt(claims)
  const idToken = buildFakeJwt({
    sub,
    iss: OIDC_AUTHORITY,
    aud: OIDC_CLIENT_ID,
    iat: now,
    exp,
    name,
    preferred_username: username,
    email,
  })

  const oidcUserPayload = JSON.stringify({
    id_token: idToken,
    session_state: 'e2e-session-state',
    access_token: accessToken,
    refresh_token: 'e2e-refresh-token',
    token_type: 'Bearer',
    scope: 'openid profile email',
    profile: claims,
    expires_at: exp,
  })

  await page.addInitScript(
    ({ storageKey, payload }) => {
      if (!window.sessionStorage.getItem('essers.e2e.seeded')) {
        window.sessionStorage.setItem(storageKey, payload)
        window.sessionStorage.setItem('essers.e2e.seeded', '1')
      }
    },
    { storageKey: OIDC_STORAGE_KEY, payload: oidcUserPayload },
  )

  return accessToken
}
