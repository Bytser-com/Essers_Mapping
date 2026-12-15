import { useAuthStore } from '../stores/authStore'

function withBearerToken(init: RequestInit | undefined, token: string | null): RequestInit | undefined {
  if (!token) {
    return init
  }
  const headers = new Headers(init?.headers)
  if (!headers.has('Authorization')) {
    headers.set('Authorization', `Bearer ${token}`)
  }
  return {
    ...init,
    headers,
  }
}

/**
 * Authenticated fetch wrapper for Preparation-zone APIs.
 * - Injects `Authorization: Bearer <accessToken>` when a token is present.
 * - On `401 Unauthorized`, attempts a single silent token refresh and retries once.
 *   If renewal fails or the retry still returns `401`, clears local auth state and
 *   marks the session as expired so the user is prompted to log in again.
 * - On `403 Forbidden`, leaves the user session intact so callers can display an
 *   insufficient-permissions state.
 */
export async function authFetch(input: RequestInfo | URL, init?: RequestInit): Promise<Response> {
  const { accessToken, status, refreshToken, clearLocalAuth } = useAuthStore.getState()
  const requestInit = withBearerToken(init, accessToken)
  const response = requestInit === undefined ? await fetch(input) : await fetch(input, requestInit)

  if (response.status !== 401) {
    return response
  }

  // Only attempt silent refresh when an authenticated session was active
  if (status !== 'authenticated' || !accessToken) {
    return response
  }

  const renewedToken = await refreshToken()
  if (!renewedToken) {
    return response
  }

  const retryHeaders = new Headers(init?.headers)
  retryHeaders.set('Authorization', `Bearer ${renewedToken}`)
  const retriedResponse = await fetch(input, {
    ...init,
    headers: retryHeaders,
  })

  if (retriedResponse.status === 401) {
    await clearLocalAuth('session_expired')
  }

  return retriedResponse
}
