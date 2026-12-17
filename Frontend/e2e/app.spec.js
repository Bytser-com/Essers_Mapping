import { expect, test } from '@playwright/test'
import { seedOidcSession } from './authHelpers'

test.beforeEach(async ({ page }) => {
  await seedOidcSession(page)
  await page.route('**/api/version-control/**', (route) => route.fulfill({ json: [] }))
})

test.describe('End-to-End (E2E) - Essers Mapping Frontend & Nginx', () => {
  test('loads the root application, verifies title, and renders Home page', async ({ page }) => {
    const response = await page.goto('/')
    expect(response?.status()).toBe(200)

    await expect(page.getByRole('heading', { level: 1, name: 'Proposals' })).toBeVisible()
    await expect(page.getByTestId('home-page')).toBeVisible()
  })

  test('supports SPA deep-link fallback routing without 404 errors', async ({ page }) => {
    const response = await page.goto('/mappings/deep-link-e2e-check')
    expect(response?.status()).toBe(200)
    await expect(page.locator('#root')).toBeAttached()
  })
})
