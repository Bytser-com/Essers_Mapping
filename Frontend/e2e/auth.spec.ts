import { expect, test } from '@playwright/test'
import { mockOidcDiscovery, OIDC_AUTHORITY, OIDC_STORAGE_KEY, seedOidcSession } from './authHelpers'

test.describe('E2E - Keycloak OIDC Login, RBAC, Session Expiry & Logout (story 322)', () => {
  test('redirects unauthenticated user on a protected route to Keycloak PKCE login', async ({ page }) => {
    await mockOidcDiscovery(page)

    let capturedAuthUrl = ''
    await page.route(`${OIDC_AUTHORITY}/protocol/openid-connect/auth*`, (route) => {
      capturedAuthUrl = route.request().url()
      return route.fulfill({
        status: 200,
        contentType: 'text/html',
        body: '<html><body><h1>Keycloak Login</h1></body></html>',
      })
    })

    await page.goto('/version-control')
    await expect(page.getByRole('heading', { name: 'Keycloak Login' })).toBeVisible()

    const url = new URL(capturedAuthUrl)
    expect(url.searchParams.get('client_id')).toBe('essers-frontend')
    expect(url.searchParams.get('response_type')).toBe('code')
    expect(url.searchParams.get('code_challenge_method')).toBe('S256')
    expect(url.searchParams.get('code_challenge')).toBeTruthy()
    expect(url.searchParams.get('redirect_uri')).toMatch(/\/auth\/callback$/)
  })

  test('allows authorized analyst, displays real name and role, and sends Bearer token to APIs', async ({ page }) => {
    const token = await seedOidcSession(page, {
      name: 'Sofie Peeters',
      username: 'sofie.peeters',
      email: 'sofie.peeters@essers.com',
      roles: ['analyst'],
    })

    let receivedAuthHeader: string | undefined
    await page.route('**/api/version-control/proposals*', (route) => {
      receivedAuthHeader = route.request().headers()['authorization']
      return route.fulfill({ json: { total: 0, proposals: [] } })
    })

    await page.goto('/')
    await expect(page.getByRole('heading', { level: 1, name: 'Proposals' })).toBeVisible()

    const userButton = page.getByRole('button', { name: /Sofie Peeters/i })
    await expect(userButton).toContainText('Sofie Peeters')
    await expect(userButton).toContainText('Analist')
    expect(receivedAuthHeader).toBe(`Bearer ${token}`)
  })

  test('shows 403 access denied screen for authenticated user without analyst role', async ({ page }) => {
    await seedOidcSession(page, {
      name: 'Bezoeker B',
      username: 'bezoeker.b',
      email: 'bezoeker@essers.com',
      roles: ['viewer'],
    })

    await page.goto('/version-control')

    await expect(page.getByTestId('access-denied-page')).toBeVisible()
    await expect(page.getByRole('heading', { name: 'Geen toegang' })).toBeVisible()
    await expect(page.getByText('Bezoeker B')).toBeVisible()
    await expect(page.getByRole('button', { name: 'Uitloggen' })).toBeVisible()
  })

  test('clears local auth and prompts re-login when session expires (401 + failed silent renew)', async ({ page }) => {
    await mockOidcDiscovery(page)
    await seedOidcSession(page, {
      name: 'Sofie Peeters',
      username: 'sofie.peeters',
      roles: ['analyst'],
    })

    // Simulate expired backend session: API returns 401 and Keycloak silent renew iframe fails
    await page.route('**/api/version-control/proposals*', (route) =>
      route.fulfill({ status: 401, json: { detail: 'Token expired' } }),
    )
    await page.route(`${OIDC_AUTHORITY}/protocol/openid-connect/auth*`, (route) =>
      route.fulfill({
        status: 200,
        contentType: 'text/html',
        body: '<html><body><script>window.parent.postMessage("error=login_required", "*")</script></body></html>',
      }),
    )

    await page.goto('/')

    await expect(page.getByTestId('session-expired-page')).toBeVisible({ timeout: 15000 })
    await expect(page.getByRole('heading', { name: 'Sessie verlopen' })).toBeVisible()
    await expect(page.getByRole('button', { name: 'Opnieuw inloggen' })).toBeVisible()

    const remainingOidc = await page.evaluate((key) => window.sessionStorage.getItem(key), OIDC_STORAGE_KEY)
    expect(remainingOidc).toBeNull()
  })

  test('logout clears local auth storage and terminates Keycloak SSO session', async ({ page }) => {
    await mockOidcDiscovery(page)
    await seedOidcSession(page, {
      name: 'Sofie Peeters',
      username: 'sofie.peeters',
      roles: ['analyst'],
    })

    await page.route('**/api/version-control/proposals*', (route) =>
      route.fulfill({ json: { total: 0, proposals: [] } }),
    )

    let authRedirectTriggered = false
    await page.route(`${OIDC_AUTHORITY}/protocol/openid-connect/auth*`, (route) => {
      authRedirectTriggered = true
      return route.abort()
    })

    let capturedLogoutUrl = ''
    await page.route(`${OIDC_AUTHORITY}/protocol/openid-connect/logout*`, (route) => {
      capturedLogoutUrl = route.request().url()
      return route.fulfill({
        status: 200,
        contentType: 'text/html',
        body: '<html><body><h1>Keycloak Logged Out</h1></body></html>',
      })
    })

    await page.goto('/')
    await page.getByRole('button', { name: /Sofie Peeters/i }).click()

    const dialog = page.getByRole('dialog')
    await expect(dialog).toBeVisible()
    await dialog.getByRole('button', { name: 'Uitloggen' }).click()

    await expect(page.getByRole('heading', { name: 'Keycloak Logged Out' })).toBeVisible()
    expect(authRedirectTriggered).toBe(false)

    const logoutUrl = new URL(capturedLogoutUrl)
    expect(logoutUrl.searchParams.get('id_token_hint')).toBeTruthy()
    expect(logoutUrl.searchParams.get('post_logout_redirect_uri')).toBeTruthy()
  })
})
